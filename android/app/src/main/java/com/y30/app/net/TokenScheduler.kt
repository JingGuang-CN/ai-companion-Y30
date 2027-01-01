package com.y30.app.net

/**
 * 主循环的 token 调度：决定「这一轮到底带哪一段历史」。
 *
 * ## 为什么旧实现会让用量曲线一阵一阵地起伏
 *
 * 旧实现每轮都 `takeLast(N)`：只要对话长度超过 N，窗口头就**每轮往前挪一条**。
 * 服务端的上下文缓存（DeepSeek / OpenAI 都是「按请求前缀逐 token 匹配」）要求从
 * 第 0 个 token 开始一字不差，窗口头一挪，整个前缀全作废 —— 整段历史都按
 * 「未命中缓存」计费（单价约为命中的 10 倍）。于是：
 * - 对话还短（≤ N 条）时：每轮只是在上一轮末尾追加，前缀一字不动 → 几乎全命中；
 * - 对话一过 N 条：窗口开始滑动，前缀每轮从头变一次 → 整段未命中、成本陡升；
 * - 换新对话 / 清空 → 又回到全命中，然后一路涨到再次越界 ……
 * 日用量图看上去就是一轮一轮的波峰波谷。
 *
 * ## 锚定窗口（低水位进位）
 *
 * 换成「按块进位」：正常情况下每轮只往尾部追加，窗口起点不动；只有真正超出
 * 条数 / token 预算时，才一次性把最旧的一整块（chunk 条）丢掉。两次腾挪之间
 * 请求前缀完全不变，缓存持续命中；只在腾挪的那一轮付一次未命中的代价。
 * 代价是窗口可能临时比上限多出不到一块 —— 用一点 token 换几乎每轮命中，划算。
 *
 * 纯函数、无状态：窗口起点由「从末尾往回数」的结果按块向下取整得到，不依赖
 * 跨轮记忆、不落盘，重启 / 切对话 / 进程被杀后行为完全一致。
 */
object TokenScheduler {

    /** 锚定块最大条数。实际块长还会按用户设的历史条数缩小（见 [pickStart]）。 */
    private const val ANCHOR_CHUNK_MAX = 16

    /**
     * 粗估一段文本的 token 数（只用于预算闸门，不用于计费，误差几成无所谓）：
     * CJK / 全角标点约 1 字 1 token；其余字符（英文、数字、空白）约 3 字符 1 token，偏保守。
     */
    fun estimateTokens(text: String): Int {
        var cjk = 0
        var other = 0
        for (ch in text) {
            val code = ch.code
            if (code >= 0x2E80 || code in 0x2010..0x2027) cjk++ else other++
        }
        return cjk + (other + 2) / 3
    }

    /** 选出来的窗口：起点下标、条数、估算 token。 */
    data class Selection(val start: Int, val count: Int, val tokens: Int)

    /**
     * 从 [history]（不含 system，按旧→新排好）里挑出本轮要带的后缀。
     *
     * @param maxCount  最多带多少条（「每轮携带历史条数」）
     * @param maxTokens 估算 token 预算（「上下文预算」）
     */
    fun pickStart(history: List<LlmChatMessage>, maxCount: Int, maxTokens: Int): Selection {
        if (history.isEmpty()) return Selection(0, 0, 0)
        val limitCount = maxCount.coerceAtLeast(1)
        val budget = maxTokens.coerceAtLeast(1)

        // 1) 从末尾往回数，得到「刚好装得下」的最短窗口起点 idx。
        //    最后一条（本轮用户消息）无论多大都必须带上，所以 count == 0 时不查预算。
        var count = 0
        var tokens = 0
        var idx = history.size
        while (idx > 0) {
            val t = estimateTokens(history[idx - 1].content)
            if (count >= limitCount) break
            if (count > 0 && tokens + t > budget) break
            idx--
            count++
            tokens += t
        }
        if (idx <= 0) return Selection(0, history.size, tokens)

        // 2) 锚定：起点按块向下取整。idx 在同一个块内怎么挪都不动起点；
        //    只有 idx 跨过块边界时起点才一次跳一整块 —— 这就是「每轮不挪、隔一阵挪一次」。
        //    块长取条数上限的一半（上限 16）：用户设 2 条这种极端小窗口时块长 1，不锚定。
        val chunk = (limitCount / 2).coerceIn(1, ANCHOR_CHUNK_MAX)
        var start = (idx / chunk) * chunk

        // 3) 起点对齐到一条 user 消息（别让历史以孤立的 assistant 开头）。
        //    只在块内找、且不超过 idx；找不到就保留块边界，保证结果稳定可预测。
        var s = start
        while (s < idx && history[s].role != "user") s++
        if (s < idx) start = s

        var actual = 0
        for (i in start until history.size) actual += estimateTokens(history[i].content)
        return Selection(start, history.size - start, actual)
    }
}
