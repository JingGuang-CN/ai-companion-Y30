package com.y30.app.memory

import android.content.Context
import com.y30.vmem.MemoryHit
import com.y30.vmem.data.MemoryDatabase
import com.y30.vmem.data.MemorySource
import com.y30.vmem.nlp.Embedder
import com.y30.vmem.service.MemoryEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 主包侧的记忆门面（进程内直连，不再跨包 AIDL）。
 *
 * 向量记忆已内联进主包：Room(vmem.db) + bge-small-zh embedding + MemoryEngine 全在本进程。
 * 所有方法在 IO 线程执行，异常一律捕获降级返回，绝不抛给 UI。
 */
class MemoryStore(private val ctx: Context) {

    private val engine by lazy {
        val db = MemoryDatabase.get(ctx)
        MemoryEngine(db.memoryDao(), Embedder(ctx.applicationContext))
    }

    /**
     * 触发数据库打开（含 v1→v2 迁移）。
     *
     * 为什么要显式做：Room 的迁移**只在第一次真正读写时**执行。用户升级后如果一直不聊天、
     * 记忆库就一直停在旧版本，任何依赖新列（source/hitCount）的功能都会晚一步才生效。
     * 启动时先碰一下，让迁移和 schema 校验在可控时机完成，出问题也能立刻在日志里看到。
     */
    suspend fun ensureReady(): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { engine.countBySource(com.y30.vmem.data.MemorySource.CHAT); true }
                .onFailure {
                    com.y30.app.ui.components.DebugLogger.log(
                        com.y30.app.ui.components.DebugLevel.ERROR, "MEM",
                        "记忆库打开/迁移失败：${it.message}"
                    )
                }
                .getOrDefault(false)
        }

    suspend fun search(query: String, topK: Int): List<MemoryHit> =
        withContext(Dispatchers.IO) {
            if (!MemoryPrefs.enabled(ctx)) return@withContext emptyList()
            runCatching { engine.search(query, topK).map { it.toHit() } }
                .getOrElse { emptyList() }
        }

    /**
     * 确认这些记忆真的被采用（进了提示词）。调用方应在**拼完提示词之后**调用。
     * 这是"权重会随使用变化"的入口——不调用它，imp 就永远不会涨。
     */
    suspend fun confirmHits(ids: List<Long>) =
        withContext(Dispatchers.IO) {
            runCatching { engine.confirmHit(ids) }
        }

    suspend fun write(
        content: String,
        type: Int,
        importance: Float,
        source: Int = MemorySource.CHAT
    ): Long =
        withContext(Dispatchers.IO) {
            runCatching { engine.write(content, type, importance, source) }.getOrDefault(-1L)
        }

    suspend fun listAll(): List<MemoryHit> =
        withContext(Dispatchers.IO) {
            runCatching { engine.listAll().map { it.toHit() } }.getOrElse { emptyList() }
        }

    suspend fun delete(id: Long): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { engine.delete(id) }.getOrDefault(false)
        }

    /** 手动改权重（记忆页滑块）。 */
    suspend fun setImportance(id: Long, imp: Float): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { engine.setImportance(id, imp) }.getOrDefault(false)
        }

    /** 清掉某个来源的全部记忆（如"通知来源"）。返回删除条数。 */
    suspend fun clearBySource(source: Int): Int =
        withContext(Dispatchers.IO) {
            runCatching { engine.clearBySource(source) }.getOrDefault(0)
        }

    suspend fun countBySource(source: Int): Int =
        withContext(Dispatchers.IO) {
            runCatching { engine.countBySource(source) }.getOrDefault(0)
        }

    /** 周期维护：推进三态 + 冷却衰减 + 回收过期 OVER。由常驻服务定时调用。 */
    suspend fun maintain(): MemoryEngine.MaintenanceResult? =
        withContext(Dispatchers.IO) {
            runCatching { engine.maintain() }.getOrNull()
        }

    suspend fun clear(): Int =
        withContext(Dispatchers.IO) {
            runCatching { engine.clear() }.getOrDefault(0)
        }

    private fun com.y30.vmem.data.MemoryEntity.toHit() = MemoryHit(
        id = id,
        content = content,
        type = type,
        imp = imp,
        state = state,
        kp = kp,
        createdAt = createdAt,
        source = source,
        hitCount = hitCount
    )
}
