package com.yoruprism.app.tools

import android.content.Context
import android.content.pm.PackageManager
import android.os.RemoteException
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

object ShizukuBridge {

    private const val TAG = "SHIZUKU"

    private const val REQUEST_CODE = 100

    private const val READ_RETRY = 3
    private const val READ_RETRY_DELAY_MS = 500L

    @Volatile
    private var listenersRegistered = false

    @Volatile
    var lastState: State = State.Unknown
        private set

    @Volatile
    var lastDetail: String = ""
        private set

    sealed class State {
        data object Unknown : State()
        data object NotInstalled : State()
        data object NotRunning : State()
        data class Unauthorized(val version: Int) : State()
        data class Ready(val version: Int, val uid: Int) : State()

        val usable: Boolean get() = this is Ready

        fun describe(): String = when (this) {
            Unknown -> "未检测"
            NotInstalled -> "未安装 Shizuku"
            NotRunning -> "Shizuku 服务未启动（需在 Shizuku App 内用无线调试启动）"
            is Unauthorized -> "Shizuku 在运行（v$version），但未授权给 YoruPrism"
            is Ready -> "Shizuku 可用（v$version，shell uid=$uid）"
        }
    }

    data class ExecResult(val ok: Boolean, val out: String, val code: Int = -1)


    fun init(context: Context) {
        if (listenersRegistered) return
        synchronized(this) {
            if (listenersRegistered) return
            try {
                Shizuku.addBinderReceivedListenerSticky {
                    DebugLogger.log(DebugLevel.CALC, TAG, "binder 到达")
                    lastState = State.Unknown
                }
                Shizuku.addBinderDeadListener {
                    DebugLogger.log(DebugLevel.CALC, TAG, "binder 断开")
                    lastState = State.NotRunning
                }
                listenersRegistered = true
            } catch (e: Throwable) {
                lastDetail = "监听注册失败：${e.message ?: e.javaClass.simpleName}"
                DebugLogger.log(DebugLevel.ERROR, TAG, lastDetail)
            }
        }
    }

    private fun isInstalled(context: Context): Boolean = try {
        context.packageManager.getPackageInfo("moe.shizuku.privileged.api", 0)
        true
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }


    fun probe(context: Context): State {
        init(context)

        val st: State = try {
            if (!Shizuku.pingBinder()) {
                if (isInstalled(context)) State.NotRunning else State.NotInstalled
            } else {
                val uid = Shizuku.getUid()
                if (uid != 0 && uid != 2000) {
                    lastDetail = "Shizuku uid=$uid，不是 root/shell，视为不可用"
                    State.NotRunning
                } else {
                    val version = try {
                        Shizuku.getVersion()
                    } catch (_: Throwable) {
                        -1
                    }
                    val permission = try {
                        Shizuku.checkSelfPermission()
                    } catch (_: Throwable) {
                        -1
                    }
                    if (permission == PackageManager.PERMISSION_GRANTED) State.Ready(version, uid)
                    else State.Unauthorized(version)
                }
            }
        } catch (e: Throwable) {
            lastDetail = "${e.javaClass.simpleName}: ${e.message}"
            if (isInstalled(context)) State.NotRunning else State.NotInstalled
        }

        lastState = st
        DebugLogger.log(DebugLevel.CALC, TAG, "探测：${st.describe()}${if (lastDetail.isBlank()) "" else " | $lastDetail"}")
        return st
    }

    fun requestPermission(context: Context, onResult: ((Boolean) -> Unit)? = null): String {
        init(context)
        if (!Shizuku.pingBinder()) {
            return probe(context).describe()
        }
        if (probe(context).usable) {
            lastState = probe(context)
            return "已授权"
        }

        val opened = try {
            context.startActivity(
                android.content.Intent().apply {
                    setClassName(
                        "moe.shizuku.privileged.api",
                        "moe.shizuku.manager.authorization.RequestPermissionActivity"
                    )
                    addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            )
            true
        } catch (e: Throwable) {
            DebugLogger.log(DebugLevel.ERROR, TAG, "拉起授权页失败：${e.message}")
            false
        }

        return try {
            Shizuku.addRequestPermissionResultListener(object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    DebugLogger.log(DebugLevel.CALC, TAG, "授权结果 code=$requestCode granted=$granted")
                    if (requestCode == REQUEST_CODE) {
                        lastState = State.Unknown
                        onResult?.invoke(granted)
                        runCatching { Shizuku.removeRequestPermissionResultListener(this) }
                    }
                }
            })
            Shizuku.requestPermission(REQUEST_CODE)
            if (opened) "已打开 Shizuku 授权页，请点「允许」（同时已发出授权请求）"
            else "已发出授权请求，请留意通知栏"
        } catch (e: Throwable) {
            DebugLogger.log(DebugLevel.ERROR, TAG, "请求授权失败：${e.message}")
            if (opened) "已打开 Shizuku 授权页，请点「允许」"
            else "请求授权失败：${e.message ?: e.javaClass.simpleName}"
        }
    }


    private fun defaultTimeoutMs(context: Context): Long =
        YoruPrismParams.int(context, YoruPrismParams.CMD_TIMEOUT_SEC).coerceIn(1, 300) * 1000L

    private fun outCap(context: Context): Int =
        YoruPrismParams.int(context, YoruPrismParams.TOOL_OUTPUT_CHARS).coerceIn(200, 50_000)

    fun exec(context: Context, args: List<String>, timeoutMs: Long = 0L): ExecResult {
        val st = probe(context)
        if (st !is State.Ready) return ExecResult(false, st.describe())

        val budget = if (timeoutMs > 0) timeoutMs else defaultTimeoutMs(context)
        val cap = outCap(context)
        val outSink = Sink(cap)
        val errSink = Sink(cap)
        var process: moe.shizuku.server.IRemoteProcess? = null
        var outPump: Thread? = null
        var errPump: Thread? = null

        return try {
            val service = IShizukuService.Stub.asInterface(Shizuku.getBinder())
                ?: return ExecResult(false, "拿不到 IShizukuService 接口")
            val proc = service.newProcess(args.toTypedArray(), null, null)
                ?: return ExecResult(false, "Shizuku 未能创建进程")
            process = proc

            outPump = pump("shizuku-out", proc.inputStream, outSink)
            errPump = pump("shizuku-err", proc.errorStream, errSink)

            val exitRef = java.util.concurrent.atomic.AtomicInteger(-1)
            val exited = java.util.concurrent.CountDownLatch(1)
            Thread {
                try {
                    exitRef.set(proc.waitFor())
                } catch (_: Throwable) {
                } finally {
                    exited.countDown()
                }
            }.apply { name = "shizuku-wait"; isDaemon = true }.start()

            val finished = exited.await(budget, java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                DebugLogger.log(DebugLevel.ERROR, TAG, "命令超过 ${budget / 1000}s，终止：${args.joinToString(" ")}")
                runCatching { proc.destroy() }
                exited.await(2000, java.util.concurrent.TimeUnit.MILLISECONDS)
            }
            outPump?.join(1500)
            errPump?.join(1500)
            if (outPump?.isAlive == true || errPump?.isAlive == true) runCatching { proc.destroy() }

            val code = if (finished) exitRef.get() else -1
            val note = buildString {
                if (!finished) {
                    append("\n（命令超过 ${budget / 1000} 秒未结束，已终止；可在 设置 → 参数调整 → 「单条命令执行超时」调大）")
                }
                if (outSink.truncated || errSink.truncated) append("\n（输出超过 $cap 字，已截断）")
            }
            val combined = (outSink.text() + errSink.text()).trim() + note
            DebugLogger.log(
                DebugLevel.CALC, TAG,
                "exec ${args.joinToString(" ")} → code=$code out=${combined.take(120)}"
            )
            ExecResult(finished && code == 0, combined, code)
        } catch (e: RemoteException) {
            DebugLogger.log(DebugLevel.ERROR, TAG, "RemoteException：${e.message}")
            ExecResult(false, "Shizuku 远程调用失败：${e.message ?: e.javaClass.simpleName}")
        } catch (e: Throwable) {
            DebugLogger.log(DebugLevel.ERROR, TAG, "exec 失败：${e.message ?: e.javaClass.simpleName}")
            ExecResult(false, "执行失败：${e.message ?: e.javaClass.simpleName}")
        } finally {
            runCatching { outPump?.interrupt() }
            runCatching { errPump?.interrupt() }
            runCatching { process?.destroy() }
        }
    }

    private class Sink(private val cap: Int) {
        private val sb = StringBuilder()

        @Volatile
        var truncated = false
            private set

        @Synchronized
        fun append(s: String) {
            if (s.isEmpty()) return
            val room = cap - sb.length
            if (room <= 0) {
                truncated = true
                return
            }
            if (s.length <= room) {
                sb.append(s)
            } else {
                sb.append(s, 0, room)
                truncated = true
            }
        }

        @Synchronized
        fun text(): String = sb.toString()
    }

    private fun pump(
        name: String,
        pfd: android.os.ParcelFileDescriptor?,
        sink: Sink
    ): Thread = Thread {
        val stream = pfd?.let {
            runCatching { android.os.ParcelFileDescriptor.AutoCloseInputStream(it) }.getOrNull()
        } ?: return@Thread
        val buf = ByteArray(8192)
        var failures = 0
        try {
            stream.use { input ->
                while (!Thread.currentThread().isInterrupted) {
                    val n = try {
                        input.read(buf)
                    } catch (e: java.io.IOException) {
                        if (++failures > READ_RETRY) throw e
                        DebugLogger.log(
                            DebugLevel.CALC, TAG,
                            "$name 读取中断，第 $failures/$READ_RETRY 次重试：${e.message}"
                        )
                        Thread.sleep(READ_RETRY_DELAY_MS)
                        continue
                    }
                    if (n < 0) break
                    if (n > 0) sink.append(String(buf, 0, n, Charsets.UTF_8))
                }
            }
        } catch (_: Throwable) {
        }
    }.apply { this.name = name; isDaemon = true; start() }

    fun forceStop(context: Context, pkg: String): ExecResult =
        exec(context, listOf("am", "force-stop", pkg))
}

private const val ShizukuBridgeTag = "SHIZUKU"
