package com.yoruprism.app.memory

import android.content.Context
import com.yoruprism.app.data.BuiltinPrompts
import com.yoruprism.app.net.LlmChatMessage
import com.yoruprism.app.net.PlainLlm
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

data class MemoryDraft(
    val content: String,
    val type: Int,
    val importance: Float // w_m
)

object MemorySummarizer {

    private val json = Json { ignoreUnknownKeys = true }

    private val anchorRegex = Regex("%W\\^([\\s\\S]*?)\\^W%")

    suspend fun summarize(ctx: Context, transcript: String): List<MemoryDraft> {
        val prompt = BuiltinPrompts.render("memory.summarize", "transcript" to transcript)
        val reply = PlainLlm.chat(
            ctx,
            listOf(LlmChatMessage("user", prompt)),
            maxTokens = 600,
            temperature = 0.2,
            tag = "MEMSUM",
            usage = com.yoruprism.app.net.AuxModelConfig.MEMORY_SUMMARY
        ) ?: return emptyList()
        return parse(reply)
    }

    suspend fun extractFact(ctx: Context, userText: String): List<MemoryDraft> {
        val prompt = BuiltinPrompts.render("memory.extract_fact", "userText" to userText)
        val reply = PlainLlm.chat(
            ctx,
            listOf(LlmChatMessage("user", prompt)),
            maxTokens = 600,
            temperature = 0.2,
            tag = "MEMFACT",
            usage = com.yoruprism.app.net.AuxModelConfig.MEMORY_EXTRACT
        ) ?: return emptyList()
        return parse(reply)
    }

    private fun parse(reply: String): List<MemoryDraft> {
        val cleaned = reply
            .substringAfter('[', "[")
            .let { "[" + it.substringBeforeLast(']', "]") + "]" }
        return runCatching {
            json.parseToJsonElement(cleaned).jsonArray.mapNotNull { el ->
                val o = el.jsonObject
                val content = o["content"]?.jsonPrimitive?.contentOrNull?.trim()
                    ?: return@mapNotNull null
                if (content.isEmpty()) return@mapNotNull null
                MemoryDraft(
                    content = content,
                    type = o["type"]?.jsonPrimitive?.contentOrNull?.toIntOrNull()
                        ?.coerceIn(0, 2) ?: 0,
                    importance = o["importance"]?.jsonPrimitive?.contentOrNull?.toFloatOrNull()
                        ?.coerceIn(0f, 1f) ?: 0.5f
                )
            }
        }.getOrElse { emptyList() }
    }

    fun findAnchors(reply: String): List<String> =
        anchorRegex.findAll(reply).map { it.groupValues[1].trim() }.filter { it.isNotEmpty() }.toList()

    fun stripAnchors(reply: String): String = reply.replace(anchorRegex, "").trim()
}
