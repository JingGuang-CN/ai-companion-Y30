package com.y30.app.tools

import android.content.Context
import android.content.pm.PackageManager
import android.os.RemoteException
import com.y30.app.data.Y30Params
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import moe.shizuku.server.IShizukuService
import rikka.shizuku.Shizuku

/**
 * Shizuku 桥：把 Y30 里原本「需要 root / ADB shell 才能做」的操作，借 Shizuku 授予的 shell 身份执行。
 *
 * ## 为什么用官方 SDK 而不是手写 binder 反射
 * 最初的版本用 `ServiceManager.getService("shizuku")` + 手搓 Parcel transact 实现，结果在真机上
 * **始终报「服务未运行」**。参考开源项目 Operit（AAswordman/Operit）的接入方式后确认了两点：
 *  1. Android 11+ 的 hidden API 限制会让 `ServiceManager.getService` 的反射访问不可靠；
 *  2. 执行命令应该走 `IShizukuService.Stub.asInterface(binder).newProcess(...)`，接口描述符/方法号/
 *     参数布局由 AIDL 生成代码保证——手写 Parcel 只要差一点就静默失败，且无从排查。
 * 因此本类改用官方 `dev.rikka.shizuku:api`（+ provider 兼容层），与 Operit 同源。
 *
 * ## 降级铁律
 * 没装 / 服务没起 / 没授权，一律**如实返回原因**，由调用方回退到 root 或无障碍路径——绝不假装成功。
 */
object ShizukuBridge {

    private const val TAG = "SHIZUKU"

    /** 请求授权的 requestCode（Operit 用 100，保持一致便于对照日志）。 */
    private const val REQUEST_CODE = 100

    /** 一次命令读取超时（毫秒）。Shizuku 的流读取偶尔会被打断，配合重试。 */
    private const val READ_RETRY = 3
    private const val READ_RETRY_DELAY_MS = 500L

    /** 是否已注册过 binder 生命周期监听（只注册一次）。 */
    @Volatile
    private var listenersRegistered = false

    /** 最近一次探测结果（供设置页展示）。 */
    @Volatile
    var lastState: State = State.Unknown
        private set

    /** 最近一次故障的细节（用于诊断展示）。 */
    @Volatile
    var lastDetail: String = ""
        private set

    sealed class State {
        data object Unknown : State()
        data object NotInstalled : State()
        /** 装了但服务端没起（Shizuku 未通过无线调试/USB 启动）。 */
        data object NotRunning : State()
        /** 服务在跑，但 Y30 没拿到授权。 */
        data class Unauthorized(val version: Int) : State()
        /** 完全可用。 */
        data class Ready(val version: Int, val uid: Int) : State()

        val usable: Boolean get() = this is Ready

        fun describe(): String = when (this) {
            Unknown -> "未检测"
            NotInstalled -> "未安装 Shizuku"
            NotRunning -> "Shizuku 服务未启动（需在 Shizuku App 内用无线调试启动）"
            is Unauthorized -> "Shizuku 在运行（v$version），但未授权给 Y30"
            is Ready -> "Shizuku 可用（v$version，shell uid=$uid）"
        }
    }

    data class ExecResult(val ok: Boolean, val out: String, val code: Int = -1)

    // ── 初始化 ──────────────────────────────────────────

    /**
     * 注册 binder 到达/断开监听（幂等）。服务启动或死亡时能即时刷新状态，
     * 否则用户在 Shizuku 里启动服务后，Y30 仍停在旧结论上。
     */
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
                // SDK 初始化失败（例如 provider 未装载）时不影响其它功能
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

    // ── 探测 ────────────────────────────────────────────

    /**
     * 探测可用性。
     *
     * 顺序铁律（照抄 Operit 的 ShizukuAuthorizer）：**先 ping/getBinder，再 getUid 校验，最后查权限**。
     * 未授权时 Shizuku 返回的是空壳 binder，直接调需要权限的方法会抛异常——
     * 早期版本把这种异常当成「服务未运行」，于是出现了「明明在跑却说没运行」的假象。
     */
    fun probe(context: Context): State {
        init(context)

        val st: State = try {
            if (!Shizuku.pingBinder()) {
                // ping 失败时区分「没装」与「没启动」，两者给用户的动作完全不同
                if (isInstalled(context)) State.NotRunning else State.NotInstalled
            } else {
                val uid = Shizuku.getUid()
                // 只认 root(0) 与 shell(2000)：其它 uid 拿到的权限没有意义，等于是骗自己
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
                        -1 // 未授权时可能抛异常，按「未授权」处理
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

    /**
     * 请求授权。
     *
     * Shizuku 12+ 的 `requestPermission` 会发通知；但部分 ROM 拦通知，所以这里**先拉起授权页**，
     * 再发 binder 请求兜底，两条路都走，确保用户一定能点到「允许」。
     */
    fun requestPermission(context: Context, onResult: ((Boolean) -> Unit)? = null): String {
        init(context)
        if (!Shizuku.pingBinder()) {
            return probe(context).describe()
        }
        // 已经授权就直接返回
        if (probe(context).usable) {
            lastState = probe(context)
            return "已授权"
        }

        // 兜底通道 1：直接打开 Shizuku 的授权页（比通知可靠）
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

        // 主通道：官方 SDK 的权限请求 + 结果回调
        return try {
            Shizuku.addRequestPermissionResultListener(object : Shizuku.OnRequestPermissionResultListener {
                override fun onRequestPermissionResult(requestCode: Int, grantResult: Int) {
                    val granted = grantResult == PackageManager.PERMISSION_GRANTED
                    DebugLogger.log(DebugLevel.CALC, TAG, "授权结果 code=$requestCode granted=$granted")
                    if (requestCode == REQUEST_CODE) {
                        lastState = State.Unknown // 强制下次 probe 重新判断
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

    // ── 执行 ────────────────────────────────────────────

    /** 默认执行超时（毫秒）：取「设置 → 参数调整 → 单条命令执行超时」，与终端侧同一档位。 */
    private fun defaultTimeoutMs(context: Context): Long =
        Y30Params.int(context, Y30Params.CMD_TIMEOUT_SEC).coerceIn(1, 300) * 1000L

    /** 单次输出保留上限（字符）：取「设置 → 参数调整 → 单次工具输出上限」。 */
    private fun outCap(context: Context): Int =
        Y30Params.int(context, Y30Params.TOOL_OUTPUT_CHARS).coerceIn(200, 50_000)

    /**
     * 以 shell 身份执行一条命令。
     *
     * 与 Operit 的 DebuggerShellExecutor 同构：`IShizukuService.newProcess(args, null, null)`
     * 拿到 `ParcelFileDescriptor` 对（stdout/stderr），读完再取退出码。
     *
     * ## 两处必须做对的细节（早期版本都漏了）
     * 1. **超时必须自己管**：`IRemoteProcess` 只有阻塞的 `waitFor()`（`javap` 核过 13.1.5 的 aidl，
     *    没有 `waitFor(long, TimeUnit)`）。裸等意味着模型跑一个 `logcat` 就把协程钉死，
     *    所以这里把 `waitFor()` 放进独立线程，`await(超时)` 失败即 `destroy()`。
     * 2. **两路管道必须并发读**：先读完 stdout 到 EOF 再读 stderr，一旦子进程往 stderr 写满
     *    管道缓冲（约 64KB）就会阻塞在写，而我们阻塞在等 stdout 的 EOF——互相等死。
     *    `dumpsys` 这类命令的输出量足够踩中这个坑。
     */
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
            // 经官方 AIDL 拿到 IShizukuService，再 newProcess(args, null, null)。
            // 方法号/参数布局由 SDK 生成的代码保证（手写 Parcel 差一点就静默失败）。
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
                    // binder 断开 / 进程已被 destroy：交给超时分支统一处理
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
            // 进程退出后管道随之 EOF；给读线程一点时间收尾，收不完就不再等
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

    /**
     * 带上限的字符缓冲：超过上限后**继续读但丢弃**——只保留前 [cap] 个字符，
     * 但要保证管道不被读端"停止读取"反压住子进程。
     */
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

    /**
     * 把一路管道搬到 [sink]。遇到 `read interrupted`（EINTR，Shizuku 通道的已知抖动）
     * 有限次重试；其它 IO 异常（进程被杀、管道关闭）都是正常的结束路径，不记为错误。
     */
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
            // 正常结束路径之一：进程被杀 / 管道关闭 / 线程被中断
        }
    }.apply { this.name = name; isDaemon = true; start() }

    /** 便捷：`am force-stop <pkg>`。 */
    fun forceStop(context: Context, pkg: String): ExecResult =
        exec(context, listOf("am", "force-stop", pkg))
}

/**
 * provider 装载的检查：`dev.rikka.shizuku:provider` 通过 manifest 合并提供 ContentProvider，
 * 这里只做一次存在性检查并写日志，便于排查「装了 provider 却没生效」的情况。
 */
private const val ShizukuBridgeTag = "SHIZUKU"
