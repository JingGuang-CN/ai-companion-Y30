package com.y30.app.memory

import android.content.Context
import com.y30.app.data.BuiltinPrompts
import com.y30.app.net.LlmChatMessage
import com.y30.app.net.PlainLlm
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** 一句话记忆草稿。 */
data class MemoryDraft(
    val content: String,
    val type: Int,        // 0=事实 1=偏好 2=事件
    val importance: Float // w_m
)

/**
 * 记忆定性生成器：主包负责"AI 把对话总结成记忆"，副包只做 embedding + 存储。
 */
object MemorySummarizer {

    private val json = Json { ignoreUnknownKeys = true }

    /** 意图刻录标记：%W^第三人性陈述^W%（AI 想直接写入记忆）。 */
    private val anchorRegex = Regex("%W\\^([\\s\\S]*?)\\^W%")

    /**
     * 让模型把一段对话总结为若干条记忆（JSON 数组）。失败返回空。
     *
     * 走 [PlainLlm] 轻量通道：记忆总结是短任务，不需要 tools / thinking，
     * 也不该把 30 个工具 schema 和聊天 system 带进去（那会白白放大未命中缓存 token）。
     */
    suspend fun summarize(ctx: Context, transcript: String): List<MemoryDraft> {
        val prompt = BuiltinPrompts.render("memory.summarize", "transcript" to transcript)
        val reply = PlainLlm.chat(
            ctx,
            listOf(LlmChatMessage("user", prompt)),
            maxTokens = 600,
            temperature = 0.2,
            tag = "MEMSUM",
            usage = com.y30.app.net.AuxModelConfig.MEMORY_SUMMARY
        ) ?: return emptyList()
        return parse(reply)
    }

    /**
     * 即时提取：针对单条用户消息，判断是否含值得长期记住的稳定事实/偏好，
     * 有则立即提炼（不等每 N 轮总结）。例如用户说「我住在上海」→ 提炼「用户常居上海」。
     * 复用同一套 JSON 解析；没有可记信息返回空列表。同样走轻量通道。
     */
    suspend fun extractFact(ctx: Context, userText: String): List<MemoryDraft> {
        val prompt = BuiltinPrompts.render("memory.extract_fact", "userText" to userText)
        val reply = PlainLlm.chat(
            ctx,
            listOf(LlmChatMessage("user", prompt)),
            maxTokens = 600,
            temperature = 0.2,
            tag = "MEMFACT",
            usage = com.y30.app.net.AuxModelConfig.MEMORY_EXTRACT
        ) ?: return emptyList()
        return parse(reply)
    }

    /** 解析 AI 返回中的 JSON 数组；容错截取 [ ... ]。 */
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