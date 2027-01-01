package com.y30.vmem.nlp

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * BERT 中文分词（正交移植自桌面端 embedder.py / K70 core/embedding.rs）。
 *
 * 流程：clean_text（控制字符清理、中文逐字空格化、小写）→ basic_tokenize
 * （空白/标点切分）→ 贪心最长匹配 WordPiece（## 前缀）→ [CLS]...[SEP]，
 * 截断到 [MAX_LEN]。attention 全 1（ORT 动态形状，不做 padding）。
 */
class BertTokenizer(vocab: Map<String, Int>) {

    val vocab: Map<String, Int> = vocab
    private val unkId = vocab["[UNK]"] ?: ERROR_ID
    private val clsId = vocab["[CLS]"] ?: ERROR_ID
    private val sepId = vocab["[SEP]"] ?: ERROR_ID

    companion object {
        /**
         * 单条文本最多保留多少个 token。
         *
         * 原来是 128：中文逐字切分后 128 个 token 只够约 60~70 个汉字，稍长一点的记忆/对话轮次
         * 会被直接截断，后半段信息连向量都没进入——这是 RAG 召回率偏低的一个隐性原因。
         * bge-small-zh-v1.5 支持到 512，这里给到 256：覆盖绝大多数记忆条目与单轮对话，
         * 同时把单次推理的计算量控制在可接受范围（注意力是 seq² 增长）。
         */
        const val MAX_LEN = 256

        // 安全兜底：词表异常时用 -1 标记，避免静默写坏
        const val ERROR_ID = -1

        fun fromJson(json: String): BertTokenizer {
            val root = Json.parseToJsonElement(json).jsonObject
            val vocabTok = root["model"]?.jsonObject?.get("vocab")?.jsonObject
                ?: throw IllegalArgumentException("tokenizer.json 缺少 model.vocab")
            val map = HashMap<String, Int>(vocabTok.size)
            for ((k, v) in vocabTok) {
                map[k] = v.jsonPrimitive.content.toInt()
            }
            return BertTokenizer(map)
        }
    }

    private fun isControl(cp: Int): Boolean {
        if (cp == 0x09 || cp == 0x0A) return false
        if (cp < 0x20) return true
        return cp in 0x7F..0x9F
    }

    private fun isCjk(ch: Char): Boolean {
        val cp = ch.code
        return cp in 0x3400..0x4DBF || cp in 0x4E00..0x9FFF
    }

    private fun isPunct(ch: Char): Boolean {
        val cp = ch.code
        if (cp in 0x21..0x2F || cp in 0x3A..0x40 || cp in 0x5B..0x60 || cp in 0x7B..0x7E) return true
        if (ch.isWhitespace()) return false
        return !ch.isLetterOrDigit() && !isCjk(ch)
    }

    private fun normalizeText(text: String): String {
        val sb = StringBuilder(text.length)
        for (ch in text) {
            val cp = ch.code
            sb.append(if (cp == 0 || cp == 0xFFFD || isControl(cp)) ' ' else ch)
        }
        val s = sb.toString()
        val buf = StringBuilder(s.length * 2)
        for (ch in s) {
            if (isCjk(ch)) {
                buf.append(' ').append(ch).append(' ')
            } else {
                buf.append(ch)
            }
        }
        return buf.toString().lowercase()
    }

    private fun basicTokenize(text: String): MutableList<String> {
        val out = mutableListOf<String>()
        var cur = StringBuilder()
        for (ch in normalizeText(text)) {
            if (ch.isWhitespace()) {
                if (cur.isNotEmpty()) { out.add(cur.toString()); cur = StringBuilder() }
            } else if (isPunct(ch)) {
                if (cur.isNotEmpty()) { out.add(cur.toString()); cur = StringBuilder() }
                out.add(ch.toString())
            } else {
                cur.append(ch)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    private fun wordpiece(word: String): List<String> {
        var start = 0
        val chars = word.toCharArray()
        val sub = mutableListOf<String>()
        while (start < chars.size) {
            var end = chars.size
            var found: String? = null
            while (start < end) {
                val cand = if (start > 0) "##" + String(chars, start, end - start) else String(chars, start, end - start)
                if (vocab.containsKey(cand)) { found = cand; break }
                end--
            }
            if (found == null) {
                sub.add("[UNK]")
                break
            }
            sub.add(found)
            start = end
        }
        return sub
    }

    /** 返回 token id 序列（以 [CLS] 开头、[SEP] 结尾，attention 全 1，无 padding）。 */
    fun tokenize(text: String): IntArray {
        val ids = ArrayList<Int>()
        ids.add(clsId)
        val cap = MAX_LEN - 1 // 预留 [SEP]
        outer@ for (word in basicTokenize(text)) {
            for (piece in wordpiece(word)) {
                ids.add(vocab[piece] ?: unkId)
                if (ids.size >= cap) break@outer
            }
            if (ids.size >= cap) break
        }
        ids.add(sepId)
        return ids.toIntArray()
    }
}