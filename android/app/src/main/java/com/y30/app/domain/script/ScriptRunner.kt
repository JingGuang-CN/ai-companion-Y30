package com.y30.app.domain.script

import android.content.Context
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 常驻脚本调度器：挂在 [com.y30.app.service.Y30ForegroundService] 里。
 *
 * 一拍一秒，做四件事：按 dirty 标记重载脚本、发 tick、每 2 秒发一次 screen 事件、
 * 驱动 every(...) 定时器。通知事件不走这里，由 ScriptBus 直接推给运行时。
 *
 * 不预置任何业务脚本：这里只有节拍，脚本逻辑全在 AI 写进数据库的源码里。
 */
object ScriptRunner {
    private const val TICK_MS = 1_000L
    private const val SCREEN_MS = 2_000L

    @Volatile
    private var started = false
    private var scope: CoroutineScope? = null

    fun start(context: Context) {
        if (started) return
        started = true
        ScriptRuntime.init(context)
        val s = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        scope = s

        // 通知等外部事件：收到就分发，不在收集处做任何耗时操作
        s.launch {
            ScriptBus.events.collect { ev -> runCatching { ScriptRuntime.dispatch(s, ev) } }
        }

        s.launch {
            var lastScreen = 0L
            var lastErrorLog = 0L
            while (isActive) {
                delay(TICK_MS)
                val now = System.currentTimeMillis()
                runCatching {
                    ScriptRuntime.reloadIfDirty()
                    KeepAwake.expireIfNeeded()
                    if (now - lastScreen >= SCREEN_MS) {
                        lastScreen = now
                        ScriptRuntime.dispatch(s, ScriptEvent(ScriptEvent.SCREEN))
                    }
                    ScriptRuntime.dispatch(s, ScriptEvent(ScriptEvent.TICK))
                    ScriptRuntime.onTick(s, now)
                }.onFailure { t ->
                    if (now - lastErrorLog > 30_000L) {
                        lastErrorLog = now
                        DebugLogger.log(DebugLevel.ERROR, "SCRIPT", "调度循环异常：${t.message}")
                    }
                }
            }
        }
        DebugLogger.log(DebugLevel.INFO, "SCRIPT", "脚本调度器已随常驻服务启动（1 秒一拍）")
    }

    /** 服务销毁时释放资源；START_STICKY 重建会重新 start。 */
    fun shutdown() {
        scope?.cancel()
        scope = null
        started = false
        KeepAwake.releaseAll()
    }
}
