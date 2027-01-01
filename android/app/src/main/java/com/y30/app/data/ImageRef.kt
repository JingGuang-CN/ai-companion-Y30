package com.y30.app.data

import android.content.Context
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 一张已发送图片的「档案」。
 *
 * 这是图片能力的核心数据结构，解决三件事：
 * 1. **多选**：一条消息可以挂 N 张图，不再是一图一消息；
 * 2. **编号**：[no] 是本对话内持久递增的序号，界面和 AI 用同一个号指名某张图；
 * 3. **多次观看**：[caption] 是发送时视觉模型给的 ~100 字速览（AI 靠它快速认图，
 *    不必把全部原图塞进上下文），[notes] 是 AI 之后自主复查得到的定向结论。
 *
 * 原图始终保留在 [ImageStore] 的本地文件里，[path] 指过去；本对象**不存图像数据**，
 * 只存「索引 + 路径 + 文字结论」，所以历史消息再长也不会撑爆上下文。
 * 序列化用手写 JSON（项目没有引入 kotlinx.serialization 编译器插件，不能用 @Serializable）。
 */
data class ImageRef(
    val no: Int,
    val path: String,
    val caption: String = "",
    val notes: List<String> = emptyList()
)

object ImageRefs {

    /** 单次最多选几张；与 Photo Picker 的 maxItems 保持一致。 */
    const val MAX_PER_MESSAGE = 9

    /** 注入 system prompt 的图片索引最多列几张（只列编号+速览，不含原图）。 */
    const val INDEX_LIMIT = 24

    /** 每张图最多保留几条复查结论，防止反复复查把消息撑大。 */
    const val MAX_NOTES = 3

    /** 单条复查结论字数上限。 */
    const val NOTE_CHARS = 300

    fun encode(refs: List<ImageRef>): String = buildJsonArray {
        refs.forEach { r ->
            add(buildJsonObject {
                put("no", r.no)
                put("p", r.path)
                put("c", r.caption)
                put("n", buildJsonArray { r.notes.forEach { add(it) } })
            })
        }
    }.toString()

    fun decode(json: String?): List<ImageRef> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            Json.parseToJsonElement(json).jsonArray.mapNotNull { element ->
                val o = runCatching { element.jsonObject }.getOrNull() ?: return@mapNotNull null
                // 每项单独兜底：坏掉一条不能连累整张清单全部丢弃。
                val no = runCatching { o["no"]?.jsonPrimitive?.intOrNull }.getOrNull() ?: 0
                val path = runCatching { o["p"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: ""
                if (no <= 0 || path.isBlank()) return@mapNotNull null
                val notes = runCatching {
                    o["n"]?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull } ?: emptyList()
                }.getOrDefault(emptyList())
                val caption = runCatching { o["c"]?.jsonPrimitive?.contentOrNull }.getOrNull() ?: ""
                ImageRef(no, path, caption, notes)
            }
        }.getOrDefault(emptyList())
    }

    /**
     * 生成注入 system prompt 的紧凑图片索引。
     *
     * 用户的原始顾虑：AI 为了找一张图，可能把全部图片都看一遍而撑爆上下文。
     * 所以这里**只给编号 + 100 字速览**，一行一张；AI 先在索引里认出目标编号，
     * 再按需调用 inspect_image 只重看那一张。索引本身有 [INDEX_LIMIT] 上限，
     * 更老的图用 list_images 工具按关键词翻，不占常驻上下文。
     */
    fun indexLines(messages: List<Message>, limit: Int = INDEX_LIMIT): String {
        val all = messages.flatMap { it.refs() }.filter { it.no > 0 }
        if (all.isEmpty()) return ""
        val recent = all.takeLast(limit.coerceAtLeast(1))
        val total = all.size
        val head = if (total > recent.size) "（共 $total 张，以下仅列最近 ${recent.size} 张；更早的用 list_images 查）\n" else ""
        return head + recent.joinToString("\n") { r ->
            val c = r.caption.replace('\n', ' ').take(100).ifBlank { "（未识别）" }
            "#${r.no} $c" + if (r.notes.isNotEmpty()) "（已复查 ${r.notes.size} 次）" else ""
        }
    }

    /** 在全部消息里按编号找图；返回所在消息与该图档案。 */
    fun findByNo(messages: List<Message>, no: Int): Pair<Message, ImageRef>? {
        for (m in messages) {
            val r = m.refs().firstOrNull { it.no == no }
            if (r != null) return m to r
        }
        return null
    }

    /** 给某张图追加一条复查结论（超出上限丢最旧的）。 */
    fun withNote(refs: List<ImageRef>, no: Int, note: String): List<ImageRef> =
        refs.map { r ->
            if (r.no != no) r
            else r.copy(notes = (r.notes + note.take(NOTE_CHARS)).takeLast(MAX_NOTES))
        }

    /** 回填首看简介。 */
    fun withCaption(refs: List<ImageRef>, no: Int, caption: String): List<ImageRef> =
        refs.map { if (it.no == no) it.copy(caption = caption.take(NOTE_CHARS)) else it }

    /** 旧图片消息里 `text` 的形态是「[用户发来一张图片，画面内容：xxx]」，迁移时抽出正文。 */
    fun legacyCaption(text: String): String {
        val t = text.trim().removePrefix("[").removeSuffix("]")
        val idx = t.indexOf("画面内容：")
        return (if (idx >= 0) t.substring(idx + "画面内容：".length) else t).trim().take(NOTE_CHARS)
    }
}

/**
 * 取出一条消息里的全部图片。
 *
 * v13 之前的老消息只有 `imagePath`、且 `text` 里塞着识别简介；
 * 迁移 12→13 已把它们补成 imageRefs，这里再留一层兜底，
 * 万一用户从外部改过库，也不会让图片在界面上凭空消失（编号 0 = 未编号）。
 */
fun Message.refs(): List<ImageRef> {
    val decoded = ImageRefs.decode(imageRefs)
    if (decoded.isNotEmpty()) return decoded
    return imagePath?.takeIf { it.isNotBlank() }
        ?.let { listOf(ImageRef(0, it, text.take(160))) }
        ?: emptyList()
}

/** 一条消息里所有图片文件（含旧版单图），用于删除/清空时统一回收。 */
fun Message.allImagePaths(): List<String> = refs().map { it.path }

/**
 * 这条消息发给主模型时呈现的文字。
 *
 * 与旧实现的关键区别：图片简介不再霸占 `text`，用户自己打的字原样保留；
 * 图片以「编号 + 速览」的形式拼在后面，AI 因此知道「图 #3 是什么」，
 * 之后才能用同一个编号去复查。既往复查结论也一并带上，避免重复看图。
 */
fun Message.llmText(): String {
    // v12 及更早：识别简介本身就在 text 里，原样发即可，别再重复包一层编号。
    if (imageRefs.isNullOrBlank() && isImage) return text.ifBlank { "[图片]" }
    val parts = mutableListOf<String>()
    if (text.isNotBlank()) parts += text
    for (r in refs()) {
        val no = if (r.no > 0) r.no.toString() else "?"
        val desc = r.caption.ifBlank { "（未识别）" }
        BuiltinPrompts.render("chat.image_context_multi", "no" to no, "desc" to desc)
            .takeIf { it.isNotBlank() }?.let { parts += it }
        // 只带最近 2 条复查结论，且限定长度：这些是「已经看过的结果」，不是原图，成本很低。
        r.notes.takeLast(2).forEach { n ->
            parts += "[图#$no 复查结论：$n]"
        }
    }
    if (parts.isNotEmpty()) return parts.joinToString("\n")
    return when {
        isImage -> "[图片]"
        isAudio -> "[语音]"
        else -> ""
    }
}

/**
 * 图片编号发号器：按对话持久递增，删图不回收号码。
 *
 * 为什么不用 `max(no)+1`：用户删掉一张图后，号码会被复用，AI 在前面几轮里
 * 记下的「图 #7」就会指向另一张图。这里用 SharedPreferences 存高水位；
 * 首次读取（例如刚升级完、SP 还没有记录）会用数据库里的最大编号兜底。
 */
object ImageSeq {
    private const val PREFS = "y30_image_seq"

    fun next(context: Context, cid: String, count: Int, currentMax: Int): Int {
        if (count <= 0) return currentMax + 1
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "hi_$cid"
        val stored = if (sp.contains(key)) sp.getInt(key, 0) else -1
        val hi = maxOf(stored, currentMax)
        sp.edit().putInt(key, hi + count).apply()
        return hi + 1
    }

    /** 从一批消息里读当前最大编号，供 [next] 兜底。 */
    fun currentMax(messages: List<Message>): Int =
        messages.flatMap { it.refs() }.maxOfOrNull { it.no } ?: 0
}
