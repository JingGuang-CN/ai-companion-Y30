package com.yoruprism.app.net

object SpokenPhrase {

    const val MAX_CHARS = 40

    private const val ALIAS = "tts|voice|speak|spoken|audio|say|语音消息|语音|音频|朗读|念"

    private val OPEN_TAG = Regex(
        """[<＜\[【〔]\s*($ALIAS)\s*[>＞\]】〕]""",
        RegexOption.IGNORE_CASE
    )

    private val ANY_CLOSE_TAG = Regex(
        """[<＜\[【〔]\s*/\s*$ALIAS\s*[>＞\]】〕]""",
        RegexOption.IGNORE_CASE
    )

    private val ORPHAN_TAG = Regex(
        """[<＜\[【〔]\s*/?\s*(?:$ALIAS)\s*[>＞\]】〕]?""",
        RegexOption.IGNORE_CASE
    )

    private val EMPTY_BRACKETS = Regex("""[（(【\[〔<＜]\s*[）)】\]〕>＞]""")

    private fun closeTagFor(alias: String): Regex = Regex(
        """[<＜\[【〔]\s*/\s*${Regex.escape(alias)}\s*[>＞\]】〕]""",
        RegexOption.IGNORE_CASE
    )

    private val SENTENCE_SPLIT = Regex("""(?<=[。！？!?…\n])""")

    private val FENCE = Regex("""```[\s\S]*?```""")
    private val INLINE_CODE = Regex("""`[^`\n]*`""")
    private val IMAGE_MD = Regex("""!\[[^\]]*]\([^)]*\)""")
    private val LINK_MD = Regex("""\[([^\]]+)]\([^)]*\)""")
    private val URL_RE = Regex("""(https?://|www\.)\S+""")
    private val HTML_RE = Regex("""<[^>\n]{1,40}>""")
    private val LINE_PREFIX = Regex("""(?m)^\s{0,3}(#{1,6}\s+|[-*+•]\s+|\d{1,2}[.)、]\s+)""")
    private val MD_EMPH = Regex("""[*_~]+""")
    private val MD_BLOCK = Regex("""[>#|]+""")
    private val MANY_BLANK = Regex("""\n{3,}""")

    fun extract(reply: String): Pair<String, List<String>> {
        if (reply.isEmpty()) return "" to emptyList()
        val spoken = ArrayList<String>()
        val out = StringBuilder()
        var pos = 0
        while (pos < reply.length) {
            val om = OPEN_TAG.find(reply, pos) ?: break
            out.append(reply, pos, om.range.first)
            val alias = om.groupValues[1]
            val start = om.range.last + 1
            val cm = closeTagFor(alias).find(reply, start) ?: ANY_CLOSE_TAG.find(reply, start)
            if (cm != null) {
                reply.substring(start, cm.range.first).trim()
                    .takeIf { it.isNotEmpty() }?.let { spoken += it }
                pos = cm.range.last + 1
            } else {
                val nl = reply.indexOf('\n', start)
                val end = if (nl < 0) reply.length else nl
                reply.substring(start, end).trim()
                    .takeIf { it.isNotEmpty() }?.let { spoken += it }
                pos = end
            }
        }
        out.append(reply, pos, reply.length)
        val cleaned = EMPTY_BRACKETS.replace(ORPHAN_TAG.replace(out.toString(), ""), "")
        val display = MANY_BLANK.replace(cleaned, "\n\n").trim()
        return display to spoken
    }

    fun localPick(reply: String): String? {
        if (reply.isBlank()) return null
        var s = reply
        s = FENCE.replace(s, "\n")
        s = INLINE_CODE.replace(s, " ")
        s = IMAGE_MD.replace(s, " ")
        s = LINK_MD.replace(s, "$1")
        s = URL_RE.replace(s, " ")
        s = HTML_RE.replace(s, " ")
        s = LINE_PREFIX.replace(s, "")
        s = MD_BLOCK.replace(s, " ")
        s = MD_EMPH.replace(s, "")
        for (raw in SENTENCE_SPLIT.split(s)) {
            val cand = raw.trim().trim('"', '“', '”', '\'', '「', '」', '『', '』', ' ', '\n', '\t')
            if (readableCount(cand) < 2) continue
            if (cand.endsWith("：") || cand.endsWith(":")) continue
            return clamp(cand)
        }
        return null
    }

    private fun readableCount(s: String): Int = s.count { it.isLetterOrDigit() }

    private fun clamp(s: String, max: Int = MAX_CHARS): String {
        if (s.length <= max) return s.trim()
        val cut = s.substring(0, max)
        val breakAt = cut.indexOfLast { it in "，、；：,;:" }
        val out = if (breakAt >= max / 2) cut.substring(0, breakAt + 1) else cut
        return out.trimEnd(' ', '，', '、', '；', '：', ',', ';', ':', '。', '…').ifBlank { cut.trim() }
    }
}
