package com.y30.app.memory

import android.content.Context
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 记忆的周期维护器：把「本该随时间发生的事」从「用户提问时顺带做」里解耦出来。
 *
 * ## 修的问题（2026-10）
 *
 * 旧实现里，记忆的衰减与三态流转**只在 `search()` 里**发生：
 * 也就是说用户不问问题，记忆就永远停在写入那一刻的状态——该休眠的不休眠、
 * 该过期的不过期。这跟"记忆会随时间淡去"的直觉完全相反。
 *
 * 现在由常驻前台服务启动这个循环，即使没人聊天，记忆也在按真实时间演化：
 * - 推进 active → dormant → over；
 * - 冷却衰减 `imp`（长期没被采用的记忆逐渐变轻）；
 * - 回收过期 `OVER`（超过保留期物理删除，不再永久占库）。
 *
 * 频率：默认每 30 分钟一次（省电优先；记忆是慢变量，不需要秒级精度）。
 */
object MemoryMaintainer {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile
    private var started = false

    private const val INTERVAL_MS = 30L * 60 * 1000

    /** 幂等启动（常驻服务 onCreate 调用）。重复调用不会起第二个循环。 */
    fun start(ctx: Context) {
        val app = ctx.applicationContext
        synchronized(this) {
            if (started) return
            started = true
        }
        scope.launch {
            // 启动后先等 1 分钟，避开启动高峰期（模型加载、心跳启动等）
            delay(60_000)
            // 先确保库已打开（含 schema 迁移），再做维护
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
