package com.yoruprism.app.domain.script

import android.content.Context
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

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

    fun shutdown() {
        scope?.cancel()
        scope = null
        started = false
        KeepAwake.releaseAll()
    }
}
