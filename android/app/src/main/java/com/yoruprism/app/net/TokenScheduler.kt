package com.yoruprism.app.net

object TokenScheduler {

    private const val ANCHOR_CHUNK_MAX = 16

    // ==================== 实测调度（账单口径） ====================
    // API 每轮回传 prompt_tokens（UsageStats 按对话记 lastPrompt），对照「模型上下文上限」：
    // 占用 < 70% 全量携带只追加（缓存逐轮命中）；>= 70% 一刀裁到 ~25%。

    private const val TRIM_AT = 0.70
    private const val TRIM_TO = 0.25

    fun pickStartMeasured(
        history: List<LlmChatMessage>,
        maxCount: Int,
        maxTokens: Int,
        lastPrompt: Long,
        contextLimit: Int
    ): Selection {
        if (history.isEmpty()) return Selection(0, 0, 0)
        if (lastPrompt <= 0 || contextLimit <= 0) return pickStart(history, maxCount, maxTokens)

        if (lastPrompt < contextLimit * TRIM_AT) {
            return Selection(0, history.size, estimateAll(history))
        }

        // TODO(预留·总结钩子)：被裁头块可先交给记忆提炼再丢。
        val target = (contextLimit * TRIM_TO).toInt()
        var idx = history.size
        var tokens = 0
        while (idx > 0) {
            val t = estimateTokens(history[idx - 1].content)
            if (idx < history.size && tokens + t > target) break
            idx--
            tokens += t
        }
        var s = idx
        while (s < history.size && history[s].role != "user") s++
        if (s < history.size) idx = s
        return Selection(idx, history.size - idx, estimateAll(history) - sumBefore(history, idx))
    }

    private fun estimateAll(history: List<LlmChatMessage>): Int =
        history.sumOf { estimateTokens(it.content) }

    private fun sumBefore(history: List<LlmChatMessage>, idx: Int): Int {
        var t = 0
        for (i in 0 until idx) t += estimateTokens(history[i].content)
        return t
    }

    fun estimateTokens(text: String): Int {
        var cjk = 0
        var other = 0
        for (ch in text) {
            val code = ch.code
            if (code >= 0x2E80 || code in 0x2010..0x2027) cjk++ else other++
        }
        return cjk + (other + 2) / 3
    }

    data class Selection(val start: Int, val count: Int, val tokens: Int)

    fun pickStart(history: List<LlmChatMessage>, maxCount: Int, maxTokens: Int): Selection {
        if (history.isEmpty()) return Selection(0, 0, 0)
        val limitCount = maxCount.coerceAtLeast(1)
        val budget = maxTokens.coerceAtLeast(1)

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

        val chunk = (limitCount / 2).coerceIn(1, ANCHOR_CHUNK_MAX)
        var start = (idx / chunk) * chunk

        var s = start
        while (s < idx && history[s].role != "user") s++
        if (s < idx) start = s

        var actual = 0
        for (i in start until history.size) actual += estimateTokens(history[i].content)
        return Selection(start, history.size - start, actual)
    }
}
