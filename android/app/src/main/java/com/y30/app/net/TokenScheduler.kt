package com.y30.app.net

object TokenScheduler {

    private const val ANCHOR_CHUNK_MAX = 16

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
