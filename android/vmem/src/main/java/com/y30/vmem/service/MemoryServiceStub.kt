package com.y30.vmem.service

import android.os.RemoteException
import com.y30.vmem.IMemoryService
import com.y30.vmem.MemoryHit
import com.y30.vmem.data.MemoryDatabase
import com.y30.vmem.data.MemoryEntity
import com.y30.vmem.nlp.Embedder
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking

/**
 * 向量记忆的跨进程实现。主包 Y30 通过 AIDL 绑定本服务，完成
 * embedding + 存储 + 三态衰减 + 检索。副包只做"机器活"，定性交给主包的 AI。
 */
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
            // 检索本身已推进三态；这里再补一次强相关唤醒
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

    /** 服务启动后后台预加载模型，降首次延迟。 */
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