package com.yoruprism.vmem.service

import com.yoruprism.vmem.data.MemoryDao
import com.yoruprism.vmem.data.MemoryEntity
import com.yoruprism.vmem.data.MemoryState
import com.yoruprism.vmem.data.MemoryType
import com.yoruprism.vmem.nlp.Embedder
import java.util.PriorityQueue
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** Time-decayed vector retrieval with explicit feedback for memories included in prompts. */
class MemoryEngine(
    private val dao: MemoryDao,
    private val embedder: Embedder
) {

    companion object {
        const val HIT_BOOST = 0.02f

        const val IMP_CEIL = 1.0f

        const val IMP_FLOOR = 0.05f

        const val OVER_KEEP_DAYS = 30L

        const val INJECT_SIM_THRESHOLD = 0.55f

        const val CANDIDATE_FACTOR = 4

        private val WORD_PATTERN = Regex("[A-Za-z0-9]{2,}")
        private val CJK_PATTERN = Regex("[\u4e00-\u9fff]{2,}")
    }

    suspend fun embedRaw(text: String): FloatArray? = embedder.embed(text)

    suspend fun ensureWarm() { embedder.ensureLoaded() }

    suspend fun write(
        content: String,
        type: Int,
        importance: Float,
        source: Int = com.yoruprism.vmem.data.MemorySource.CHAT
    ): Long {
        val vec = embedder.embed(content) ?: return -1L
        val now = System.currentTimeMillis()
        val imp0 = importance.coerceIn(0f, 1f)
        val e = MemoryEntity(
            content = content,
            type = type,
            imp = imp0,
            vec = ByteArray(vec.size * 4).also { b ->
                java.nio.ByteBuffer.wrap(b).asFloatBuffer().put(vec)
            },
            state = MemoryState.ACTIVE,
            kp = imp0,
            source = source,
            hitCount = 0,
            createdAt = now,
            touchedAt = now
        )
        return dao.insert(e)
    }

    suspend fun search(query: String, topK: Int): List<MemoryEntity> {
        val qv = embedder.embed(query)
        val rows = dao.all()

        advanceStates(rows)

        if (qv == null) return emptyList()
        val k = if (topK > 0) topK else 5
        val now = System.currentTimeMillis()

        val limit = minOf(rows.size.toLong(), k.toLong() * CANDIDATE_FACTOR).toInt().coerceAtLeast(1)
        val bestFirst = compareByDescending<Candidate> { it.score }.thenBy { it.order }
        val scored = PriorityQueue(limit, bestFirst.reversed())
        var order = 0
        for (e in rows) {
            if (e.state == MemoryState.OVER) continue
            val ev = decodeVec(e) ?: continue
            val sim = cosine(qv, ev)
            if (sim < INJECT_SIM_THRESHOLD) continue
            val t = decayT(e.type, now - e.touchedAt)
            val weight = if (e.state == MemoryState.DORMANT) 0.3f else 1f
            val s = sim * e.imp * t * weight
            val candidate = Candidate(e, sim, s, order++)
            if (scored.size < limit) {
                scored.add(candidate)
            } else if (bestFirst.compare(candidate, scored.peek()) < 0) {
                scored.poll()
                scored.add(candidate)
            }
        }
        if (scored.isEmpty()) return emptyList()

        // Preserve insertion order when coarse ranking would not trim the candidate pool.
        val pool = if (order > limit) scored.sortedWith(bestFirst) else scored.sortedBy { it.order }

        val qTokens = lexicalTokens(query)
        val reranked = pool.map { (e, sim, s, _) ->
            val lex = lexicalOverlap(qTokens, e.content)
            val boosted = s * (1f + 0.35f * lex)
            Triple(e, sim, boosted)
        }
        return reranked.sortedByDescending { it.third }.take(k).map { it.first }
    }

    private fun lexicalTokens(s: String): Set<String> {
        val out = HashSet<String>()
        WORD_PATTERN.findAll(s).forEach { out.add(it.value.lowercase()) }
        CJK_PATTERN.findAll(s).forEach { m ->
            val t = m.value
            for (i in 0 until t.length - 1) out.add(t.substring(i, i + 2))
        }
        return out
    }

    private fun lexicalOverlap(queryTokens: Set<String>, content: String): Float {
        if (queryTokens.isEmpty()) return 0f
        val ct = lexicalTokens(content)
        if (ct.isEmpty()) return 0f
        var hit = 0
        for (t in queryTokens) if (t in ct) hit++
        return (hit.toFloat() / queryTokens.size).coerceIn(0f, 1f)
    }

    /** Apply feedback only after the caller has included these memories in a prompt. */
    suspend fun confirmHit(ids: List<Long>) {
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        for (id in ids) {
            val e = dao.byId(id) ?: continue
            e.imp = (e.imp + HIT_BOOST).coerceAtMost(IMP_CEIL)
            e.hitCount += 1
            e.touchedAt = now
            if (e.state == MemoryState.DORMANT) {
                e.state = MemoryState.ACTIVE
                e.kp = e.imp
            }
            dao.update(e)
        }
    }

    suspend fun decayImp(now: Long = System.currentTimeMillis()): Int {
        return decayImp(dao.all(), now)
    }

    private suspend fun decayImp(rows: List<MemoryEntity>, now: Long): Int {
        val updates = ArrayList<MemoryEntity>()
        var changed = 0
        for (e in rows) {
            val idleDays = (now - e.touchedAt).coerceAtLeast(0L) / 86400000.0
            if (idleDays <= 7.0) continue
            val factor = Math.pow(0.995, idleDays - 7.0).toFloat()
            val target = (e.imp * factor).coerceAtLeast(IMP_FLOOR)
            if (target < e.imp - 0.001f) {
                e.imp = target
                if (e.state == MemoryState.DORMANT) {
                    val kpNow = decayT(e.type, now - e.touchedAt)
                    if (kpNow < 0.01f) {
                        e.kp = kpNow.coerceAtLeast(0f)
                        e.state = MemoryState.OVER
                    } else {
                        e.kp = kpNow
                    }
                }
                updates.add(e)
                changed++
            }
        }
        if (updates.isNotEmpty()) dao.updateAll(updates)
        return changed
    }

    suspend fun maintain(now: Long = System.currentTimeMillis()): MaintenanceResult {
        val rows = dao.all()
        advanceStates(rows, now)
        val decayed = decayImp(rows, now)
        val recycled = recycleOver(now)
        return MaintenanceResult(decayed = decayed, recycled = recycled, total = rows.size)
    }

    data class MaintenanceResult(val decayed: Int, val recycled: Int, val total: Int)

    suspend fun recycleOver(now: Long = System.currentTimeMillis()): Int {
        val before = now - OVER_KEEP_DAYS * 86400000L
        return dao.deleteOverOlderThan(MemoryState.OVER, before)
    }

    suspend fun listAll(): List<MemoryEntity> {
        val rows = dao.allDesc()
        for (r in rows) { decodeVec(r) }
        return rows
    }

    suspend fun delete(id: Long): Boolean {
        val e = dao.byId(id) ?: return false
        dao.delete(e)
        return true
    }

    suspend fun clear(): Int {
        val n = dao.count()
        dao.clearAll()
        return n
    }

    suspend fun clearBySource(source: Int): Int = dao.deleteBySource(source)

    suspend fun countBySource(source: Int): Int = dao.countBySource(source)

    suspend fun setImportance(id: Long, imp: Float): Boolean {
        val e = dao.byId(id) ?: return false
        e.imp = imp.coerceIn(IMP_FLOOR, IMP_CEIL)
        e.touchedAt = System.currentTimeMillis()
        dao.update(e)
        return true
    }

    private suspend fun advanceStates(rows: List<MemoryEntity>, now: Long = System.currentTimeMillis()) {
        val updates = ArrayList<MemoryEntity>()
        for (e in rows) {
            val delta = now - e.touchedAt
            val t = decayT(e.type, delta)
            var dirty = false
            when (e.state) {
                MemoryState.ACTIVE -> {
                    if (t < 0.5f) {
                        e.state = MemoryState.DORMANT
                        e.kp = t
                        dirty = true
                    }
                }
                MemoryState.DORMANT -> {
                    // Derive decay from the time anchor; compounding it on each search changes the half-life.
                    val kpNow = t
                    if (kpNow < 0.01f) {
                        e.kp = kpNow
                        e.state = MemoryState.OVER
                        dirty = true
                    } else if (Math.abs(e.kp - kpNow) > 0.0001f) {
                        e.kp = kpNow
                        dirty = true
                    }
                }
                else -> {}
            }
            if (dirty) updates.add(e)
        }
        if (updates.isNotEmpty()) dao.updateAll(updates)
    }

    suspend fun awakenIfStronglyRelevant(query: String) {
        val qv = embedder.embed(query) ?: return
        val rows = dao.all()
        for (e in rows) {
            if (e.state != MemoryState.DORMANT) continue
            val ev = decodeVec(e) ?: continue
            if (cosine(qv, ev) > 0.9f) {
                e.state = MemoryState.ACTIVE
                e.kp = e.imp
                e.touchedAt = System.currentTimeMillis()
                dao.update(e)
            }
        }
    }


    private fun decayT(type: Int, deltaMs: Long): Float {
        val halfLifeS = when (type) {
            MemoryType.FACT -> 180L * 86400L
            MemoryType.PREF -> 30L * 86400L
            else -> 3600L
        }
        val deltaS = (deltaMs.coerceAtLeast(0)) / 1000.0
        val lambda = ln(2.0) / halfLifeS
        return exp(-lambda * deltaS).toFloat()
    }


    private fun decodeVec(e: MemoryEntity): FloatArray? {
        e.vecF?.let { return it }
        val b = e.vec ?: return null
        val fb = java.nio.ByteBuffer.wrap(b).asFloatBuffer()
        val out = FloatArray(fb.remaining())
        fb.get(out)
        e.vecF = out
        return out
    }

    private data class Candidate(
        val entry: MemoryEntity,
        val similarity: Float,
        val score: Float,
        val order: Int
    )

    private fun cosine(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size) return 0f
        var dot = 0.0
        var na = 0.0
        var nb = 0.0
        val n = a.size
        for (i in 0 until n) {
            dot += a[i] * b[i]
            na += a[i] * a[i]
            nb += b[i] * b[i]
        }
        if (na <= 0.0 || nb <= 0.0) return 0f
        return (dot / (sqrt(na) * sqrt(nb))).toFloat()
    }
}
