package com.yoruprism.vmem.service

import android.os.RemoteException
import com.yoruprism.vmem.IMemoryService
import com.yoruprism.vmem.MemoryHit
import com.yoruprism.vmem.data.MemoryDatabase
import com.yoruprism.vmem.data.MemoryEntity
import com.yoruprism.vmem.nlp.Embedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

class MemoryServiceStub(
    private val app: android.content.Context
) : IMemoryService.Stub() {

    private val engine = MemoryEngine(
        dao = MemoryDatabase.get(app).memoryDao(),
        embedder = Embedder(app)
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun embed(text: String): FloatArray {
        return runBlocking(Dispatchers.IO) { engine.embedRaw(text) } ?: FloatArray(0)
    }

    override fun write(content: String, type: Int, importance: Float): Long {
        return runBlocking(Dispatchers.IO) { engine.write(content, type, importance) }
    }

    override fun search(query: String, topK: Int): MutableList<MemoryHit> {
        return runBlocking(Dispatchers.IO) {
            engine.awakenIfStronglyRelevant(query)
            engine.search(query, topK).map { it.toHit() }.toMutableList()
        }
    }

    override fun listAll(): MutableList<MemoryHit> {
        return runBlocking(Dispatchers.IO) {
            engine.listAll().map { it.toHit() }.toMutableList()
        }
    }

    override fun delete(id: Long): Boolean {
        return runBlocking(Dispatchers.IO) { engine.delete(id) }
    }

    override fun clear(): Int {
        return runBlocking(Dispatchers.IO) { engine.clear() }
    }

    fun preload() {
        scope.launch {
            engine.ensureWarm()
        }
    }

    private fun MemoryEntity.toHit() = MemoryHit(
        id = id,
        content = content,
        type = type,
        imp = imp,
        state = state,
        kp = kp,
        createdAt = createdAt
    )
}
