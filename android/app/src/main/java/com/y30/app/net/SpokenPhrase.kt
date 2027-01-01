package com.y30.app.net

/**
 * 语音句子的本地提取（纯逻辑、零网络）。
 *
 * 两件事：
 * 1. **认领标签**：模型若写了 `<tts>…</tts>` 或它的常见变体（`[tts]`、`【语音】…【/语音】`、
 *    `<voice>`、`<语音>` 等，大小写不敏感、括号可混用、漏写闭合标签也算），把被包住的句子取出来
 *    当语音内容，同时从展示正文里剥掉这段标记。认领规则比旧版只认 `<tts>` 宽松，是因为模型
 *    经常漏写或写变体，旧版一漏就整段被当普通文字留在气泡里、语音侧什么也拿不到。
 * 2. **本地补选**：概率闸命中但回复里压根没有标签时，不再额外发一次「语音补选」LLM 请求，
 *    直接从展示正文里挑第一句能念的话（去掉代码块、链接、Markdown 装饰，太长在逗号处截断到 40 字）。
 *
 * 注意：本类只做字符串处理，不碰数据库、不发请求，也不改调用方对「展示文本」的其它处理
 * （`%W^…^W%` 意图刻录、思考标签剥离等都在调用方之后继续跑）。
 */
object SpokenPhrase {

    /** 本地补选的上限：与旧版补选提示词约定的「不超过 40 字」一致。 */
    const val MAX_CHARS = 40

    // 长的别名放前面，避免「语音消息」先被「语音」吃掉。
    private const val ALIAS = "tts|voice|speak|spoken|audio|say|语音消息|语音|音频|朗读|念"

    /** 开标签：半角/全角尖括号、方括号、中文方头括号都认。 */
    private val OPEN_TAG = Regex(
        """[<＜\[【〔]\s*($ALIAS)\s*[>＞\]】〕]""",
        RegexOption.IGNORE_CASE
    )

    /** 任意一种别名的闭标签（与开标签别名不一致时的兜底）。 */
    private val ANY_CLOSE_TAG = Regex(
        """[<＜\[【〔]\s*/\s*$ALIAS\s*[>＞\]】〕]""",
        RegexOption.IGNORE_CASE
    )

    /**
     * 残留的孤立标签碎片（找不到配对的开/闭标签、被截断的 `<tts` 之类）。
     * 闭合括号可选，好把半截标签一起清掉；别名必须是 [ALIAS] 里的词，不会误伤「x < 3」「【1】」这类正常符号。
     */
    private val ORPHAN_TAG = Regex(
        """[<＜\[【〔]\s*/?\s*(?:$ALIAS)\s*[>＞\]】〕]?""",
        RegexOption.IGNORE_CASE
    )

    /** 标签被剥掉后剩的空括号对（如 `（<tts>嗯</tts>）` → `（）`），一并清掉。 */
    private val EMPTY_BRACKETS = Regex("""[（(【\[〔<＜]\s*[）)】\]〕>＞]""")

    private fun closeTagFor(alias: String): Regex = Regex(
        """[<＜\[【〔]\s*/\s*${Regex.escape(alias)}\s*[>＞\]】〕]""",
        RegexOption.IGNORE_CASE
    )

    /** 句末标点（含换行）作切分点，保留标点本身，念出来更自然。 */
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

    /**
     * 拆出「展示文本」和「标签里标明的语音句子」。
     *
     * @return first = 去掉标签后的正文（供展示/落库），second = 标签包住的句子列表（可能为空）。
     *         开标签存在但没有闭标签时，取到本行末尾为止（容忍模型漏写闭合）。
     */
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
                // 只有开标签：取到本行末尾（不吞掉后面的段落）
                val nl = reply.indexOf('\n', start)
                val end = if (nl < 0) reply.length else nl
                reply.substring(start, end).trim()
                    .takeIf { it.isNotEmpty() }?.let { spoken += it }
                pos = end
            }
        }
        out.append(reply, pos, reply.length)
        // 没配成对的孤立标签碎片（如剩下的 `</tts>`、半截 `<tts`）视为多余内容直接删掉：
        // 展示给用户的气泡里不该出现这些机器记号；删完就算没有可提取的语音，也照常把文字发出去。
        val cleaned = EMPTY_BRACKETS.replace(ORPHAN_TAG.replace(out.toString(), ""), "")
        val display = MANY_BLANK.replace(cleaned, "\n\n").trim()
        return display to spoken
    }

    /**
     * 本地补选：从展示正文里挑第一句适合朗读的话。
     *
     * 规则：
     * - 代码块、行内代码、图片、链接地址、URL、HTML 残留一律剔除（念不出来）；
     * - Markdown 装饰符号（`* _ ~ # > |`）与行首列表符号清掉；
     * - 按句末标点/换行切句，取第一句「至少含 2 个可读字符」（字母/数字/汉字）的句子；
     * - 超过 [MAX_CHARS] 时，优先在 40 字内的最后一个逗号/顿号/分号处截断，否则硬截断。
     *
     * 找不到可念的句子（纯代码/纯表情/空白）返回 null，调用方据此不发语音。
     */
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
            // 以冒号收尾的多半是「下面是列表/代码」的引子，念出来没头没尾，跳过选下一句
            if (cand.endsWith("：") || cand.endsWith(":")) continue
            return clamp(cand)
        }
        return null
    }

    /** 可读字符数：汉字/字母/数字。纯标点、纯空白的句子不算一句能念的话。 */
    private fun readableCount(s: String): Int = s.count { it.isLetterOrDigit() }

    private fun clamp(s: String, max: Int = MAX_CHARS): String {
        if (s.length <= max) return s.trim()
        val cut = s.substring(0, max)
        val breakAt = cut.indexOfLast { it in "，、；：,;:" }
        val out = if (breakAt >= max / 2) cut.substring(0, breakAt + 1) else cut
        return out.trimEnd(' ', '，', '、', '；', '：', ',', ';', ':', '。', '…').ifBlank { cut.trim() }
    }
}
