package com.y30.app.domain.script

import android.content.Context
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.Message
import com.y30.app.data.ProfileOverrides
import com.y30.app.data.ScriptEntity
import com.y30.app.data.ScriptLogEntity
import com.y30.app.data.ScriptStateEntity
import com.y30.app.data.Y30Database
import com.y30.app.net.LlmChatMessage
import com.y30.app.notify.Notifier
import com.y30.app.service.UiBridge
import com.y30.app.service.Y30AccessibilityService
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.mozilla.javascript.BaseFunction
import org.mozilla.javascript.ClassShutter
import org.mozilla.javascript.Context as RhinoContext
import org.mozilla.javascript.ContextFactory
import org.mozilla.javascript.Function
import org.mozilla.javascript.NativeObject
import org.mozilla.javascript.Scriptable
import org.mozilla.javascript.ScriptableObject
import org.mozilla.javascript.Undefined
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * AI 自写脚本的 Rhino 运行时。
 *
 * 这里**只负责执行**，不预设任何业务逻辑：脚本内容完全由模型通过 write_script 写入。
 * 给脚本的能力面见 [injectApi]，是一份白名单字典，不含 shell / 文件 / 网络 / Java 反射。
 *
 * 沙箱四道：
 * 1. 每个脚本独立 [SandboxFactory]，optimizationLevel=-1（Android 不能生成 JVM bytecode）；
 * 2. ClassShutter 全部拒绝 + 删掉 Packages 等 Java 桥，脚本碰不到任何 Java 类；
 * 3. 指令观察器：单次回调 3 秒、每 1 万条指令检查一次，死循环会被中断；
 * 4. ui.* 每次调用前校验前台包名在脚本声明的白名单里，且脚本级锁保证不重入。
 */
object ScriptRuntime {

    private const val CALLBACK_MS = 3_000L
    private const val INSTRUCTION_THRESHOLD = 10_000
    private const val ASK_TIMEOUT_MS = 20_000L
    private const val MIN_TIMER_SEC = 1L
    private const val MAX_TIMER_SEC = 24L * 3600
    private const val WARN_THROTTLE_MS = 10_000L
    private const val MAX_TEXT = 500

    private val JAVA_BRIDGES = listOf(
        "Packages", "getClass", "JavaAdapter", "java", "javax",
        "org", "com", "edu", "net", "sun"
    )
    private val EVENT_KINDS = setOf(
        ScriptEvent.NOTIFICATION, ScriptEvent.SCREEN, ScriptEvent.TICK
    )

    /** 运行中的脚本数，供常驻通知与设置页显示（不猜、不缓存假值）。 */
    @Volatile
    var activeCount: Int = 0
        private set

    private var app: Context? = null
    private val loaded = LinkedHashMap<Long, LoadedScript>()
    private val stateLock = Any()

    @Volatile
    private var dirty = true

    fun init(context: Context) {
        app = context.applicationContext
        markDirty()
    }

    /** 任何脚本变更（增删改启停）只打标记，由常驻循环统一重载，避免并发编译。 */
    fun markDirty() {
        dirty = true
    }

    fun hasSubscribers(kind: String): Boolean = synchronized(stateLock) {
        loaded.values.any { it.handlers.containsKey(kind) }
    }

    /** 常驻循环每拍调一次：标记变了就按数据库重新加载。 */
    fun reloadIfDirty() {
        if (!dirty) return
        dirty = false
        val a = app ?: return
        val dao = Y30Database.get(a).scriptDao()
        runCatching {
            val enabled = runBlocking { dao.enabled() }
            synchronized(stateLock) {
                val ids = enabled.map { it.id }.toSet()
                loaded.keys.filterNot { it in ids }.forEach { loaded.remove(it) }
                // 任何脚本变更（启停 / 改码 / 重置）都让内存里的「已跑满」标记复位，
                // 真正的上限仍以数据库 runCount/maxRuns/fired 为准（见 invoke）。
                loaded.values.forEach { it.exhausted = false }
            }
            enabled.forEach { e ->
                val cur = synchronized(stateLock) { loaded[e.id] }
                if (cur != null && cur.code == e.code && cur.allow == parseAllow(e.allowPackages)) return@forEach
                runCatching {
                    val fresh = compile(a, e)
                    synchronized(stateLock) { loaded[e.id] = fresh }
                    runBlocking {
                        dao.insertLog(
                            ScriptLogEntity(scriptId = e.id, level = "INFO", message = "已加载脚本：${e.name}")
                        )
                    }
                }.onFailure { t ->
                    // 新源码编译失败时，旧实例必须一起摘掉，否则会继续跑老逻辑（DB 里已停用）
                    synchronized(stateLock) { loaded.remove(e.id) }
                    val why = readable(t).take(MAX_TEXT)
                    runBlocking {
                        dao.insertLog(
                            ScriptLogEntity(scriptId = e.id, level = "ERROR", message = "加载失败：$why")
                        )
                        dao.fail(e.id, "加载失败：$why".take(MAX_TEXT), System.currentTimeMillis())
                    }
                }
            }
            activeCount = synchronized(stateLock) { loaded.size }
            runBlocking { dao.pruneLogs(500) }
        }.onFailure { t ->
            DebugLogger.log(DebugLevel.ERROR, "SCRIPT", "重载脚本失败：${readable(t)}")
            dirty = true
        }
    }

    /** 事件分发：每个脚本的回调在独立协程里跑，彼此不阻塞、一个崩了不影响其它。 */
    fun dispatch(scope: CoroutineScope, event: ScriptEvent) {
        val targets = synchronized(stateLock) {
            loaded.values.filterNot { it.exhausted }.mapNotNull { L ->
                val fs = synchronized(L.lock) { L.handlers[event.kind]?.toList() }
                if (fs.isNullOrEmpty()) null else L to fs
            }
        }
        targets.forEach { (L, fs) ->
            fs.forEach { f ->
                scope.launch(Dispatchers.IO) { invoke(L, f, event, null) }
            }
        }
    }

    /** every(sec, fn) 定时器：由常驻循环驱动，脚本自己不用起线程。 */
    fun onTick(scope: CoroutineScope, now: Long) {
        val due = synchronized(stateLock) {
            loaded.values.filterNot { it.exhausted }.flatMap { L ->
                synchronized(L.lock) {
                    L.timers.filter { now - it.lastRun >= it.intervalMs }
                        .onEach { it.lastRun = now }
                        .map { L to it.fn }
                }
            }
        }
        due.forEach { (L, f) ->
            scope.launch(Dispatchers.IO) { invoke(L, f, ScriptEvent(ScriptEvent.TICK), null) }
        }
    }

    /** 一键全停：停数据库里的所有脚本、清空已加载实例、释放唤醒锁。 */
    fun stopAll() {
        val a = app ?: return
        runBlocking {
            runCatching {
                val dao = Y30Database.get(a).scriptDao()
                dao.stopAll()
                // 旧版只停用不清计数/私有状态，重新启用后脚本会带着旧状态继续跑。
                dao.resetAllTriggers(System.currentTimeMillis())
                dao.clearAllState()
            }
        }
        synchronized(stateLock) { loaded.clear() }
        activeCount = 0
        KeepAwake.releaseAll()
        DebugLogger.log(DebugLevel.WARN, "SCRIPT", "已一键停止全部脚本（触发计数与私有状态一并重置）")
        markDirty()
    }

    private fun invoke(L: LoadedScript, fn: Function, event: ScriptEvent, @Suppress("UNUSED_PARAMETER") unused: Any?) {
        // 按对话的脚本启用名单 + 应用内权限白名单，未设置时都默认放行。
        // 判定放在 invoke 而不是 reloadIfDirty：切换对话不会触发脚本重载，
        // 必须在「真正要执行」的这一刻按当前 cid 决定，否则切了对话旧脚本还在跑。
        val a0 = app
        if (a0 != null) {
            if (!ProfileOverrides.scriptEnabled(a0, L.entity.id)) return
            if (!ProfileOverrides.permAllowed(a0, "script:" + L.entity.name)) return
        }
        L.lock.withLock {
            val a = app ?: return@withLock
            val dao = Y30Database.get(a).scriptDao()
            // 触发上限检查放在脚本锁内：同一脚本的多个并发回调不会一起越过上限。
            // 旧实现只有 markRun() 累加、没有任何 fired/maxRuns 判断，
            // 于是 1 秒一拍的 TICK 会把同一个脚本无限次派发出去。
            val fresh = runBlocking { dao.getById(L.entity.id) } ?: return@withLock
            if (fresh.maxRuns > 0 && (fresh.fired || fresh.runCount >= fresh.maxRuns)) {
                L.exhausted = true
                return@withLock
            }
            val cx = L.factory.enterContext()
            try {
                L.factory.arm()
                val evt = cx.newObject(L.scope)
                ScriptableObject.putProperty(evt, "kind", event.kind)
                ScriptableObject.putProperty(evt, "pkg", event.pkg)
                ScriptableObject.putProperty(evt, "title", event.title)
                ScriptableObject.putProperty(evt, "text", event.text)
                ScriptableObject.putProperty(evt, "at", event.at.toDouble())
                fn.call(cx, L.scope, L.scope, arrayOf<Any>(evt))
                runBlocking {
                    val now = System.currentTimeMillis()
                    dao.markRun(L.entity.id, now)
                    if (fresh.maxRuns > 0 && fresh.runCount + 1 >= fresh.maxRuns) {
                        dao.markFired(L.entity.id, now)
                        dao.insertLog(
                            ScriptLogEntity(
                                scriptId = L.entity.id, level = "INFO",
                                message = "已达到触发上限 ${fresh.maxRuns} 次，停止派发；如需再跑请点「重置触发状态」"
                            )
                        )
                        L.exhausted = true
                        DebugLogger.log(
                            DebugLevel.INFO, "SCRIPT",
                            "脚本「${L.entity.name}」已跑满 ${fresh.maxRuns} 次，停止派发"
                        )
                    }
                }
            } catch (t: Throwable) {
                fail(L, t)
            } finally {
                RhinoContext.exit()
            }
        }
    }

    /** 运行异常：记日志 + 自动停用，坏脚本不会每拍刷屏或反复卡死循环。 */
    private fun fail(L: LoadedScript, t: Throwable) {
        val why = readable(t).take(MAX_TEXT)
        val a = app ?: return
        runBlocking {
            runCatching {
                val dao = Y30Database.get(a).scriptDao()
                dao.insertLog(ScriptLogEntity(scriptId = L.entity.id, level = "ERROR", message = "运行异常：$why"))
                dao.fail(L.entity.id, "运行异常：$why".take(MAX_TEXT), System.currentTimeMillis())
            }
        }
        DebugLogger.log(DebugLevel.ERROR, "SCRIPT", "脚本「${L.entity.name}」异常已停用：$why")
        markDirty()
    }

    private fun readable(t: Throwable): String {
        val cause = t.cause
        return (cause?.message?.takeIf { it.isNotBlank() } ?: t.message ?: t.javaClass.simpleName)
            .lineSequence().first().take(MAX_TEXT)
    }

    private fun compile(a: Context, e: ScriptEntity): LoadedScript {
        val factory = SandboxFactory()
        val cx = factory.enterContext()
        try {
            factory.arm()
            val scope = cx.initStandardObjects(null, true)
            JAVA_BRIDGES.forEach { runCatching { scope.delete(it) } }
            val L = LoadedScript(e, factory, scope, parseAllow(e.allowPackages))
            injectApi(a, scope, L)
            cx.evaluateString(scope, e.code, "script_${e.id}.js", 1, null)
            if (L.handlers.isEmpty() && L.timers.isEmpty()) {
                throw IllegalArgumentException("脚本没有用 on(...) 或 every(...) 注册任何触发器")
            }
            return L
        } finally {
            RhinoContext.exit()
        }
    }

    /** 白名单：空串 = 完全不允许任何界面操作。 */
    private fun parseAllow(raw: String): Set<String> =
        raw.split(',', ';', '\n').map { it.trim() }.filter { it.isNotBlank() }.toSet()

    private class ScriptTimeoutError : RuntimeException("脚本单次回调超过 3 秒，已中断")

    private class SandboxFactory : ContextFactory() {
        @Volatile
        var deadline: Long = 0L

        fun arm() {
            deadline = System.currentTimeMillis() + CALLBACK_MS
        }

        override fun makeContext(): RhinoContext {
            val cx = super.makeContext()
            cx.setOptimizationLevel(-1)
            cx.setLanguageVersion(RhinoContext.VERSION_ES6)
            cx.setClassShutter(ClassShutter { _ -> false })
            cx.setGenerateObserverCount(true)
            cx.setInstructionObserverThreshold(INSTRUCTION_THRESHOLD)
            return cx
        }

        override fun observeInstructionCount(cx: RhinoContext, instructionCount: Int) {
            if (System.currentTimeMillis() > deadline) throw ScriptTimeoutError()
        }
    }

    private class JsTimer(val intervalMs: Long, val fn: Function, var lastRun: Long = 0L)

    private class LoadedScript(
        val entity: ScriptEntity,
        val factory: SandboxFactory,
        val scope: ScriptableObject,
        val allow: Set<String>,
        val handlers: MutableMap<String, MutableList<Function>> = LinkedHashMap(),
        val timers: MutableList<JsTimer> = mutableListOf(),
        val lock: ReentrantLock = ReentrantLock(),
        /** 已达触发上限：内存短路，避免每拍还起一个协程去查库。重置触发状态后由 reloadIfDirty 清掉。 */
        @Volatile var exhausted: Boolean = false
    ) {
        val code: String get() = entity.code
        var lastWarnAt = 0L
    }

    // ==================== 注入给脚本的白名单 API ====================
    // 这里只放「能力字典」：函数签名与约束。任何业务示例脚本都由模型自己写，不在代码里预置。

    private fun fn(body: (Array<Any>) -> Any?): BaseFunction =
        object : BaseFunction() {
            override fun call(cx: RhinoContext, scope: Scriptable, thisObj: Scriptable, args: Array<Any>): Any =
                body(args) ?: Undefined.instance
        }

    private fun argStr(args: Array<Any>, i: Int): String =
        if (i < args.size) RhinoContext.toString(args[i]) else ""

    private fun argLong(args: Array<Any>, i: Int): Long =
        if (i < args.size) (args[i] as? Number)?.toLong() ?: 0L else 0L

    private fun argBool(args: Array<Any>, i: Int): Boolean =
        if (i < args.size) RhinoContext.toBoolean(args[i]) else false

    private fun jsObj(vararg props: Pair<String, Any>): NativeObject {
        val o = NativeObject()
        props.forEach { ScriptableObject.putProperty(o, it.first, it.second) }
        return o
    }

    private fun put(scope: Scriptable, name: String, value: Any) =
        ScriptableObject.putProperty(scope, name, value)

    private fun logLine(L: LoadedScript, level: String, message: String) {
        val a = app ?: return
        val text = message.take(MAX_TEXT)
        runBlocking {
            runCatching {
                Y30Database.get(a).scriptDao()
                    .insertLog(ScriptLogEntity(scriptId = L.entity.id, level = level, message = text))
            }
        }
        DebugLogger.log(
            if (level == "ERROR") DebugLevel.ERROR else DebugLevel.INFO,
            "SCRIPT", "[${L.entity.name}] $text"
        )
    }

    /** ui.* 的软拒绝：只返回原因，不抛异常，避免用户切到别的应用就把脚本停掉。 */
    private fun uiAllowed(L: LoadedScript): Boolean {
        val pkg = UiBridge.foregroundPackage() ?: ""
        if (L.allow.isEmpty() || pkg !in L.allow) return false
        return Y30AccessibilityService.isRunning()
    }

    private fun uiDenied(L: LoadedScript): String {
        val pkg = UiBridge.foregroundPackage() ?: "(未知)"
        val now = System.currentTimeMillis()
        if (now - L.lastWarnAt > WARN_THROTTLE_MS) {
            L.lastWarnAt = now
            logLine(L, "WARN", "ui 操作被拒绝：前台 $pkg 不在白名单 ${L.allow} 内，或无障碍未开启")
        }
        return "（ui 操作被拒绝：前台 $pkg 不在白名单内或无障碍未开启）"
    }

    private fun injectApi(a: Context, scope: ScriptableObject, L: LoadedScript) {
        // —— 触发器 ——
        put(scope, "on", fn { args ->
            val kind = argStr(args, 0)
            val f = args.getOrNull(1) as? Function
            if (kind !in EVENT_KINDS) throw IllegalArgumentException("on(kind, fn)：kind 只能是 notification / screen / tick")
            if (f == null) throw IllegalArgumentException("on(kind, fn)：第二个参数必须是函数")
            synchronized(L.lock) { L.handlers.getOrPut(kind) { mutableListOf() }.add(f) }
            Undefined.instance
        })
        put(scope, "every", fn { args ->
            val sec = argLong(args, 0).coerceIn(MIN_TIMER_SEC, MAX_TIMER_SEC)
            val f = args.getOrNull(1) as? Function
            if (f == null) throw IllegalArgumentException("every(sec, fn)：第二个参数必须是函数")
            synchronized(L.lock) { L.timers.add(JsTimer(sec * 1000L, f)) }
            Undefined.instance
        })

        // —— 感知 ——
        put(scope, "screen", jsObj(
            "text" to fn { UiBridge.snapshot() },
            "detail" to fn { UiBridge.snapshotDetailed() },
            "pkg" to fn { UiBridge.foregroundPackage() ?: "" }
        ))

        // —— 界面操作（白名单 + 前台校验）——
        val ui = jsObj(
            "tap" to fn { args ->
                if (!uiAllowed(L)) return@fn uiDenied(L)
                Y30AccessibilityService.instance?.tap(argLong(args, 0).toInt(), argLong(args, 1).toInt())
                    ?: "（无障碍未开启）"
            },
            "tapText" to fn { args ->
                if (!uiAllowed(L)) return@fn uiDenied(L)
                Y30AccessibilityService.instance?.tapByText(argStr(args, 0)) ?: "（无障碍未开启）"
            },
            "swipe" to fn { args ->
                if (!uiAllowed(L)) return@fn uiDenied(L)
                Y30AccessibilityService.instance?.swipe(
                    argLong(args, 0).toInt(), argLong(args, 1).toInt(),
                    argLong(args, 2).toInt(), argLong(args, 3).toInt()
                ) ?: "（无障碍未开启）"
            },
            "input" to fn { args ->
                if (!uiAllowed(L)) return@fn uiDenied(L)
                Y30AccessibilityService.instance?.inputText(argStr(args, 0)) ?: "（无障碍未开启）"
            },
            "back" to fn {
                if (!uiAllowed(L)) return@fn uiDenied(L)
                Y30AccessibilityService.instance?.back() ?: "（无障碍未开启）"
            },
            "home" to fn {
                if (!uiAllowed(L)) return@fn uiDenied(L)
                Y30AccessibilityService.instance?.home() ?: "（无障碍未开启）"
            }
        )
        put(scope, "ui", ui)

        // —— 脚本私有 KV ——
        put(scope, "state", jsObj(
            "get" to fn { args ->
                val key = "${L.entity.id}:${argStr(args, 0)}"
                runBlocking { runCatching { Y30Database.get(a).scriptDao().stateGet(key) }.getOrNull() ?: "" }
            },
            "set" to fn { args ->
                val key = "${L.entity.id}:${argStr(args, 0)}"
                val value = argStr(args, 1)
                runBlocking {
                    runCatching { Y30Database.get(a).scriptDao().stateSet(ScriptStateEntity(key, value)) }
                }
                Undefined.instance
            },
            // 脚本自己也能重置：清掉本脚本的全部私有 KV + 触发计数，从干净状态重跑。
            "reset" to fn {
                runBlocking {
                    runCatching {
                        val dao = Y30Database.get(a).scriptDao()
                        dao.stateClear("${L.entity.id}:%")
                        dao.resetTrigger(L.entity.id, System.currentTimeMillis())
                    }
                }
                markDirty()
                Undefined.instance
            }
        ))

        // —— 与 AI 双向联动 ——
        put(scope, "ai", jsObj(
            "say" to fn { args ->
                val text = argStr(args, 0).trim()
                if (text.isBlank()) return@fn "（空消息未发送）"
                runBlocking {
                    val db = Y30Database.get(a)
                    val cid = ConversationPrefs.currentId(a)
                    db.messageDao().insert(
                        Message(role = "assistant", text = text.take(2000), conversationId = cid)
                    )
                    db.conversationDao().touch(cid, System.currentTimeMillis())
                }
                Notifier.notifyMessage(a, text)
                logLine(L, "INFO", "ai.say：${text.take(80)}")
                "已发送"
            },
            "ask" to fn { args ->
                val prompt = argStr(args, 0)
                if (prompt.isBlank()) return@fn ""
                runCatching {
                    runBlocking {
                        withTimeout(ASK_TIMEOUT_MS) {
                            // 轻量通道：脚本的 ai.ask 是短问答，不该带 30 个工具 schema / 聊天 system
                            com.y30.app.net.PlainLlm.chat(
                                a,
                                listOf(LlmChatMessage("user", prompt.take(4000))),
                                maxTokens = 400,
                                temperature = 0.2,
                                tag = "SCRIPT",
                                usage = com.y30.app.net.AuxModelConfig.SCRIPT_ASK
                            ) ?: throw IllegalStateException("轻量通道无响应")
                        }
                    }
                }.getOrDefault("（模型调用失败或超时）")
            }
        ))

        // —— 输出 / 设备 ——
        put(scope, "notify", fn { args ->
            val title = argStr(args, 0).ifBlank { "Y30 脚本提醒" }
            val text = argStr(args, 1)
            val strong = args.size <= 2 || argBool(args, 2)
            Notifier.alert(a, title, text, strong)
            "已提醒"
        })
        put(scope, "log", fn { args ->
            logLine(L, "INFO", argStr(args, 0))
            Undefined.instance
        })
        put(scope, "keepAwake", fn { args ->
            if (argBool(args, 0)) KeepAwake.acquire(a) else KeepAwake.release()
            Undefined.instance
        })
    }
}
