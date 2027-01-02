package com.yoruprism.app.memory

import android.content.Context
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object MemoryMaintainer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var started = false

    private const val INTERVAL_MS = 30L * 60 * 1000

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            delay(60_000)
            runCatching { MemoryStore(app).ensureReady() }
            while (true) {
                runCatching {
                    val r = MemoryStore(app).maintain()
                    if (r != null && (r.decayed > 0 || r.recycled > 0)) {
                        DebugLogger.log(
                            DebugLevel.INFO, "MEM",
                            "记忆维护：共 ${r.total} 条，冷却衰减 ${r.decayed} 条，回收过期 ${r.recycled} 条"
                        )
                    }
                }.onFailure {
                    DebugLogger.log(DebugLevel.WARN, "MEM", "记忆维护异常（已忽略）：${it.message}")
                }
                delay(INTERVAL_MS)
            }
        }
        DebugLogger.log(DebugLevel.INFO, "MEM", "记忆周期维护已启动（每 ${INTERVAL_MS / 60000} 分钟一次）")
    }
}
