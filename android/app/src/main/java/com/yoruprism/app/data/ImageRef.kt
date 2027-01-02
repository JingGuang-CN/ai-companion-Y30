package com.yoruprism.app.data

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

data class ImageRef(
    val no: Int,
    val path: String,
    val caption: String = "",
    val notes: List<String> = emptyList()
)

object ImageRefs {

    const val MAX_PER_MESSAGE = 9

    const val INDEX_LIMIT = 24

    const val MAX_NOTES = 3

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

    fun findByNo(messages: List<Message>, no: Int): Pair<Message, ImageRef>? {
        for (m in messages) {
            val r = m.refs().firstOrNull { it.no == no }
            if (r != null) return m to r
        }
        return null
    }

    fun withNote(refs: List<ImageRef>, no: Int, note: String): List<ImageRef> =
        refs.map { r ->
            if (r.no != no) r
            else r.copy(notes = (r.notes + note.take(NOTE_CHARS)).takeLast(MAX_NOTES))
        }

    fun withCaption(refs: List<ImageRef>, no: Int, caption: String): List<ImageRef> =
        refs.map { if (it.no == no) it.copy(caption = caption.take(NOTE_CHARS)) else it }

    fun legacyCaption(text: String): String {
        val t = text.trim().removePrefix("[").removeSuffix("]")
        val idx = t.indexOf("画面内容：")
        return (if (idx >= 0) t.substring(idx + "画面内容：".length) else t).trim().take(NOTE_CHARS)
    }
}

fun Message.refs(): List<ImageRef> {
    val decoded = ImageRefs.decode(imageRefs)
    if (decoded.isNotEmpty()) return decoded
    return imagePath?.takeIf { it.isNotBlank() }
        ?.let { listOf(ImageRef(0, it, text.take(160))) }
        ?: emptyList()
}

fun Message.allImagePaths(): List<String> = refs().map { it.path }

fun Message.llmText(): String {
    if (imageRefs.isNullOrBlank() && isImage) return text.ifBlank { "[图片]" }
    val parts = mutableListOf<String>()
    if (text.isNotBlank()) parts += text
    for (r in refs()) {
        val no = if (r.no > 0) r.no.toString() else "?"
        val desc = r.caption.ifBlank { "（未识别）" }
        BuiltinPrompts.render("chat.image_context_multi", "no" to no, "desc" to desc)
            .takeIf { it.isNotBlank() }?.let { parts += it }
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

object ImageSeq {
    private const val PREFS = "yoruprism_image_seq"

    fun next(context: Context, cid: String, count: Int, currentMax: Int): Int {
        if (count <= 0) return currentMax + 1
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val key = "hi_$cid"
        val stored = if (sp.contains(key)) sp.getInt(key, 0) else -1
        val hi = maxOf(stored, currentMax)
        sp.edit().putInt(key, hi + count).apply()
        return hi + 1
    }

    fun currentMax(messages: List<Message>): Int =
        messages.flatMap { it.refs() }.maxOfOrNull { it.no } ?: 0
}
