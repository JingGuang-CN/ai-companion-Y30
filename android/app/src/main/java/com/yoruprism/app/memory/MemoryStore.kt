package com.yoruprism.app.memory

import android.content.Context
import com.yoruprism.vmem.MemoryHit
import com.yoruprism.vmem.data.MemoryDatabase
import com.yoruprism.vmem.data.MemorySource
import com.yoruprism.vmem.nlp.Embedder
import com.yoruprism.vmem.service.MemoryEngine
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

class MemoryStore(private val ctx: Context) {

    private val engine by lazy {
        val db = MemoryDatabase.get(ctx)
        MemoryEngine(db.memoryDao(), Embedder(ctx.applicationContext))
    }

    suspend fun ensureReady(): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { engine.countBySource(com.yoruprism.vmem.data.MemorySource.CHAT); true }
                .onFailure {
                    com.yoruprism.app.ui.components.DebugLogger.log(
                        com.yoruprism.app.ui.components.DebugLevel.ERROR, "MEM",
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

    suspend fun setImportance(id: Long, imp: Float): Boolean =
        withContext(Dispatchers.IO) {
            runCatching { engine.setImportance(id, imp) }.getOrDefault(false)
        }

    suspend fun clearBySource(source: Int): Int =
        withContext(Dispatchers.IO) {
            runCatching { engine.clearBySource(source) }.getOrDefault(0)
        }

    suspend fun countBySource(source: Int): Int =
        withContext(Dispatchers.IO) {
            runCatching { engine.countBySource(source) }.getOrDefault(0)
        }

    suspend fun maintain(): MemoryEngine.MaintenanceResult? =
        withContext(Dispatchers.IO) {
            runCatching { engine.maintain() }.getOrNull()
        }

    suspend fun clear(): Int =
        withContext(Dispatchers.IO) {
            runCatching { engine.clear() }.getOrDefault(0)
        }

    private fun com.yoruprism.vmem.data.MemoryEntity.toHit() = MemoryHit(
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
