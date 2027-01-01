package com.y30.vmem.service

import com.y30.vmem.data.MemoryDao
import com.y30.vmem.data.MemoryEntity
import com.y30.vmem.data.MemoryState
import com.y30.vmem.data.MemoryType
import com.y30.vmem.nlp.Embedder
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * 向量记忆引擎：写 → embedding → 衰减 → 三态流转 → 检索 → **反馈更新** → 回收。
 *
 * 逻辑对齐黑曜石蓝图：
 *   S = Sim × w_m × T        T = e^(-λ·Δt)     λ = ln2/半衰期
 *   类型半衰期：事实半年 / 偏好30天 / 事件1小时
 *   状态：active → dormant(综合分<0.5) → over(kp<0.01)；dormant 强相关(Sim>0.9) → active
 *   检索：仅 Sim ≥ 0.55 注入（见 [INJECT_SIM_THRESHOLD]）；候选池内词面重排；dormant 参与但 ×0.3 降权
 *
 * ## 与旧实现的差别（2026-10 修，用户抓到的三个问题）
 *
 * 1. **权重 imp 以前写完就死**（实体里是 `val imp`），任何"随使用变重、随冷落变轻"都不可能发生。
 *    现在：[confirmHit] 在记忆**真的被采用**时小幅加权，[decayImp] 让长期没用上的慢慢掉回去。
 * 2. **touchedAt 以前只由写入和"强相关唤醒"更新**，被检索命中多少次都不影响寿命。
 *    现在：[confirmHit] 同时刷新 touchedAt，常用记忆才活得久。
 * 3. **状态推进以前只在 search() 里发生**——用户不提问，记忆就永远不衰减。
 *    现在：[maintain] 可被周期任务单独调用（启动 / 常驻服务定时），不等用户提问。
 *
 * 另有 [recycleOver]：OVER 状态的记忆以前只被跳过、永不删除，会永久占库；
 * 现在超过保留期就物理删除（默认 30 天，见 [OVER_KEEP_DAYS]）。
 */
class MemoryEngine(
    private val dao: MemoryDao,
    private val embedder: Embedder
) {

    companion object {
        /** 命中一次重要度的涨幅。50 次命中到顶（0.5→1.0），太猛会让老记忆永远压死新记忆。 */
        const val HIT_BOOST = 0.02f

        /** 重要度上限（给"初始权重"留出一点余量，避免一进来就满，之后再也涨不上去）。 */
        const val IMP_CEIL = 1.0f

        /** 重要度地板：任何记忆都不应掉到 0，否则等于隐形删除且永不回收。 */
        const val IMP_FLOOR = 0.05f

        /** OVER 记忆保留多少天后物理删除。 */
        const val OVER_KEEP_DAYS = 30L

        /**
         * 注入门槛：Sim（余弦相似度）达到多少才允许进入提示词。
         *
         * 为什么从 0.75 调到 0.55：0.75 是照"余弦相似度 75%"这个直觉设的，但 bge-small-zh
         * 在中文短句上的实测分布明显偏低——一条完全对得上的记忆（"用户有低血压"对"你是不是血压低"）
         * 通常只有 0.6~0.7。卡 0.75 的结果是**好命中也被丢掉**，用户体感就是"它明明记得却不提"。
         * 0.55 是实测的可用下限：再往下开始混入"沾边但不相关"的条目。
         */
        const val INJECT_SIM_THRESHOLD = 0.55f

        /** 候选池倍数：先取 topK×该倍数做重排，再截到 topK，避免"初排靠后但其实更相关"的被漏掉。 */
        const val CANDIDATE_FACTOR = 4
    }

    /** 供 AIDL embed() 用：裸向量（可能为 null）。 */
    suspend fun embedRaw(text: String): FloatArray? = embedder.embed(text)

    /** 预加载模型，降低首次调用延迟。 */
    suspend fun ensureWarm() { embedder.ensureLoaded() }

    /**
     * 写入：embedding 后存为 active。返回新 id；embedding 失败返回 -1。
     *
     * @param source 来源（[com.y30.vmem.data.MemorySource]），用于后续按来源批量清理。
     */
    suspend fun write(
        content: String,
        type: Int,
        importance: Float,
        source: Int = com.y30.vmem.data.MemorySource.CHAT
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

    /**
     * 检索：对 query 做 embedding，遍历全库算 Sim 与 S，返回按 S 降序、Sim≥0.55 的 Top-K，
     * 并顺带推进全库三态流转。
     *
     * **注意：这里不改任何权重。** 检索被调用很多次（例如每轮对话都会搜），
     * 但这不代表记忆"被用上了"。真正的加权在 [confirmHit]——由调用方在确定
     * 这些记忆真的进了提示词后再显式确认。分开是为了避免"搜了就涨、越搜越重"的自激循环。
     */
    suspend fun search(query: String, topK: Int): List<MemoryEntity> {
        val qv = embedder.embed(query)
        val rows = dao.all()

        // 先推进全库状态流转
        advanceStates(rows)

        if (qv == null) return emptyList()
        val k = if (topK > 0) topK else 5
        val now = System.currentTimeMillis()

        // 第一步：粗排 —— 与原来一致的 S = Sim × imp × T，但门槛降到 INJECT_SIM_THRESHOLD，
        // 并且多取 CANDIDATE_FACTOR 倍作为候选池（重排需要更大的池子才有意义）。
        val scored = ArrayList<Triple<MemoryEntity, Float, Float>>() // (entry, sim, S)
        for (e in rows) {
            if (e.state == MemoryState.OVER) continue
            val ev = decodeVec(e) ?: continue
            val sim = cosine(qv, ev)
            if (sim < INJECT_SIM_THRESHOLD) continue
            val t = decayT(e.type, now - e.touchedAt)
            val weight = if (e.state == MemoryState.DORMANT) 0.3f else 1f
            val s = sim * e.imp * t * weight
            scored.add(Triple(e, sim, s))
        }
        if (scored.isEmpty()) return emptyList()

        // 候选池裁剪：粗排先留 topK×CANDIDATE_FACTOR，重排只在这个池子里做
        // （全库重排虽准，但每次聊天都要跑，没必要；池子够大即可把漏排的捞回来）。
        val pool = if (scored.size > k * CANDIDATE_FACTOR) {
            scored.sortedByDescending { it.third }.take(k * CANDIDATE_FACTOR)
        } else scored

        // 第二步：重排 —— 在候选池上叠加「词面重合」信号。
        // 为什么需要：纯向量召回在中文短句上对**专有名词**（人名、地名、游戏名、软件名）不敏感，
        // 问"孙天岑"时可能排不上"用户被安排教孙天岑数学"这条。词面重合能把这类硬事实顶上来。
        val qTokens = lexicalTokens(query)
        val reranked = pool.map { (e, sim, s) ->
            val lex = lexicalOverlap(qTokens, e.content)
            // 词面重合最高加成 35%，不至于盖过向量语义（否则退化成关键词搜索）
            val boosted = s * (1f + 0.35f * lex)
            Triple(e, sim, boosted)
        }
        // pool.map 返回的是不可变 List，不能原地 sortByDescending（那是 MutableList 的方法）
        return reranked.sortedByDescending { it.third }.take(k).map { it.first }
    }

    /**
     * 抽取用于「词面重合」比对的 token。
     *
     * 中文没有空格分词，这里用**二元组 + 数字/英文整词**近似：足够抓人名地名这类专名，
     * 又不依赖外部分词词典（副包要保持零额外依赖）。
     */
    private fun lexicalTokens(s: String): Set<String> {
        val out = HashSet<String>()
        // 英文单词与数字串（>=2 位）整体保留，如 "Y30"、"Rust"、"108万"
        Regex("[A-Za-z0-9]{2,}").findAll(s).forEach { out.add(it.value.lowercase()) }
        // 中文连续段 → 二元组
        Regex("[\\u4e00-\\u9fff]{2,}").findAll(s).forEach { m ->
            val t = m.value
            for (i in 0 until t.length - 1) out.add(t.substring(i, i + 2))
        }
        return out
    }

    /** 查询与记忆的词面重合度（0~1）：重合 token 数 / 查询 token 数，按查询长度归一。 */
    private fun lexicalOverlap(queryTokens: Set<String>, content: String): Float {
        if (queryTokens.isEmpty()) return 0f
        val ct = lexicalTokens(content)
        if (ct.isEmpty()) return 0f
        var hit = 0
        for (t in queryTokens) if (t in ct) hit++
        return (hit.toFloat() / queryTokens.size).coerceIn(0f, 1f)
    }

    /**
     * 反馈更新：这些记忆**确实被采用**（进了发给模型的提示词）后调用。
     *
     * 做三件事：
     * 1. `imp` 小幅上调（上限 [IMP_CEIL]）——用得多的记忆更牢；
     * 2. `hitCount` +1（可观测：证明这条记忆真的被用过）；
     * 3. `touchedAt` = now —— 刷新寿命锚，常用记忆不会被时间衰减误杀。
     *
     * 由调用方（聊天/电话）在拼完提示词后调用，不在这里自动触发。
     */
    suspend fun confirmHit(ids: List<Long>) {
        if (ids.isEmpty()) return
        val now = System.currentTimeMillis()
        for (id in ids) {
            val e = dao.byId(id) ?: continue
            e.imp = (e.imp + HIT_BOOST).coerceAtMost(IMP_CEIL)
            e.hitCount += 1
            e.touchedAt = now
            // 被用到说明它还有效：休眠态顺手唤醒，避免"刚被引用过却被判休眠"
            if (e.state == MemoryState.DORMANT) {
                e.state = MemoryState.ACTIVE
                e.kp = e.imp
            }
            dao.update(e)
        }
    }

    /**
     * 冷却衰减：长期没被采用过的记忆，把它的 imp 缓慢往地板压。
     *
     * 与 [decayT] 的区别：decayT 只影响**检索打分**，不改数据库；这里是**真的改 imp**，
     * 让"权重"这一列真正随时间与使用情况变化——这是用户指出的核心 bug。
     *
     * @param now 当前时刻
     * @return 被修改的记忆条数
     */
    suspend fun decayImp(now: Long = System.currentTimeMillis()): Int {
        val rows = dao.all()
        var changed = 0
        for (e in rows) {
            val idleDays = (now - e.touchedAt).coerceAtLeast(0L) / 86400000.0
            // 超过 7 天没被采用才开始掉，之后每多一天掉 0.5%（约 140 天掉一半）
            if (idleDays <= 7.0) continue
            val factor = Math.pow(0.995, idleDays - 7.0).toFloat()
            val target = (e.imp * factor).coerceAtLeast(IMP_FLOOR)
            if (target < e.imp - 0.001f) {
                e.imp = target
                // 同步压 kp：imp 掉了，休眠中的记忆应该更快进入 over
                if (e.state == MemoryState.DORMANT) {
                    // 与 advanceStates 保持一致：kp 用「距上次触碰的衰减值」直接算，
                    // 不在旧值上反复乘 factor（否则每次维护都再乘一遍，会加速掉进 OVER）。
                    val kpNow = decayT(e.type, now - e.touchedAt)
                    if (kpNow < 0.01f) {
                        e.kp = kpNow.coerceAtLeast(0f)
                        e.state = MemoryState.OVER
                    } else {
                        e.kp = kpNow
                    }
                }
                dao.update(e)
                changed++
            }
        }
        return changed
    }

    /**
     * 周期维护：把"本该随时间发生的事"从"用户提问时顺带做"里解耦出来。
     *
     * 顺序：推进三态 → 冷却衰减 imp → 回收过期的 OVER。
     * 由常驻服务定时调用（或应用启动时补一次），**不依赖 search()**。
     */
    suspend fun maintain(now: Long = System.currentTimeMillis()): MaintenanceResult {
        val rows = dao.all()
        advanceStates(rows)
        val decayed = decayImp(now)
        val recycled = recycleOver(now)
        return MaintenanceResult(decayed = decayed, recycled = recycled, total = rows.size)
    }

    data class MaintenanceResult(val decayed: Int, val recycled: Int, val total: Int)

    /** 回收：OVER 且超过 [OVER_KEEP_DAYS] 天没被触碰的记忆，物理删除。 */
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

    /** 按来源批量删除（例如"清掉所有通知来源的记忆"）。返回删除条数。 */
    suspend fun clearBySource(source: Int): Int = dao.deleteBySource(source)

    /** 某来源的记忆条数（UI 用来显示"有多少条是通知带来的"）。 */
    suspend fun countBySource(source: Int): Int = dao.countBySource(source)

    /** 手动改权重（用户在记忆页直接调）。范围钳制在 [IMP_FLOOR, IMP_CEIL]，并刷新 touchedAt。 */
    suspend fun setImportance(id: Long, imp: Float): Boolean {
        val e = dao.byId(id) ?: return false
        e.imp = imp.coerceIn(IMP_FLOOR, IMP_CEIL)
        e.touchedAt = System.currentTimeMillis()
        dao.update(e)
        return true
    }

    /** 推进所有记忆的 active→dormant→over 流转（无 query 依赖，仅用时间衰减）。 */
    private suspend fun advanceStates(rows: List<MemoryEntity>) {
        val now = System.currentTimeMillis()
        for (e in rows) {
            val delta = now - e.touchedAt
            val t = decayT(e.type, delta)
            var dirty = false
            when (e.state) {
                MemoryState.ACTIVE -> {
                    // 时间衰减后活性不足 → 进入休眠
                    if (t < 0.5f) {
                        e.state = MemoryState.DORMANT
                        e.kp = t
                        dirty = true
                    }
                }
                MemoryState.DORMANT -> {
                    // 休眠中持续衰减 kp，过低 → over。
                    // 注意用「距上次触碰的时间衰减值」直接算，而不是把 kp 再乘一遍 decayT：
                    // 旧写法每次 search/maintain 都会再用同一个 delta 累乘一次，delta 不变 → 幂等性坏了，
                    // 30 分钟维护一次就会把休眠记忆加速压进 OVER（比设计快几十倍）。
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
            if (dirty) dao.update(e)
        }
    }

    /** 唤醒检查：若某条 dormant 记忆与 query 强相关(Sim>0.9)，重置为 active。 */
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

    // ---- 衰减工具 ----

    private fun decayT(type: Int, deltaMs: Long): Float {
        val halfLifeS = when (type) {
            MemoryType.FACT -> 180L * 86400L    // 半年
            MemoryType.PREF -> 30L * 86400L     // 30天
            else -> 3600L                       // 事件：1小时
        }
        val deltaS = (deltaMs.coerceAtLeast(0)) / 1000.0
        val lambda = ln(2.0) / halfLifeS
        return exp(-lambda * deltaS).toFloat()
    }

    // ---- 向量工具 ----

    private fun decodeVec(e: MemoryEntity): FloatArray? {
        e.vecF?.let { return it }
        val b = e.vec ?: return null
        val fb = java.nio.ByteBuffer.wrap(b).asFloatBuffer()
        val out = FloatArray(fb.remaining())
        fb.get(out)
        e.vecF = out
        return out
    }

    private fun cosine(a: FloatArray, b: FloatArray): Float {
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
