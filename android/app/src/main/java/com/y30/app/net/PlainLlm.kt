package com.y30.app.net

import android.content.Context
import android.util.Log
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

/**
 * 「轻量通道」：只用配置里的 endpoint / key / model 发一条**纯净**的对话请求。
 *
 * 存在的理由（2026-11-07 真机排障）：
 * [ApiConfig.apply] 给 [Llm.current] 注入的 [OpenAiCompatLlmClient] 恒带 [ToolRunner]，
 * 于是每次 chat() 都会被塞进
 *   - 一条 21 个工具 schema 全文的工具 system，
 *   - `tools` + `tool_choice:auto`，
 *   - 历史 assistant 的 `reasoning_content` 占位串，
 *   - 以及 thinking 预算。
 * 这对聊天页是必要的，但对「只输出一行 是｜理由」的模型门是灾难：模型容易去调工具、
 * 输出思考或解释，首行不匹配就被 [com.y30.app.domain.heartbeat.ProactiveGate.parse] 保守判否。
 *
 * 本通道与 [com.y30.app.domain.heartbeat.F3] 同源（独立 HttpURLConnection、非流式），
 * 但抽成通用方法，供模型门与主动消息生成轮共用：**不带 tools、不带 thinking、不带任何隐式包装**。
 *
 * @return 模型正文；任何失败返回 null（调用方一律按「沉默」处理，不打扰用户）。
 */
object PlainLlm {

    private const val TAG = "Y30PlainLlm"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /**
     * @param maxTokens 输出上限：模型门给几十字即可，生成轮给一两句的额度。
     * @param temperature 判定类用 0（稳定），生成类可略高。
     * @param usage 用途 key（见 [AuxModelConfig]）。设置页为该用途填了模型名就用它，
     *              否则跟随主聊天模型。传空串 = 直接用主模型。
     */
    suspend fun chat(
        context: Context,
        messages: List<LlmChatMessage>,
        maxTokens: Int = 200,
        temperature: Double = 0.0,
        tag: String = "PLAIN",
        usage: String = ""
    ): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val s = ApiConfig.load(app)
        if (!s.usable()) {
            DebugLogger.log(DebugLevel.WARN, tag, "轻量通道跳过：主 API 未配置完整")
            return@withContext null
        }
        // 按用途解析模型名：显式配置优先，没配置跟随主聊天模型
        val model = if (usage.isBlank()) s.model else AuxModelConfig.resolve(app, usage, s.model)
        val body = buildJsonObject {
            put("model", model)
            put("temperature", temperature)
            put("max_tokens", maxTokens)
            // 判定/短消息不需要思考；显式关闭，避免 thinking 模型把答案埋进 reasoning 里
            put("thinking", buildJsonObject { put("type", "disabled") })
            put("messages", buildJsonArray {
                messages.forEach { m ->
                    add(buildJsonObject {
                        put("role", m.role)
                        put("content", m.content)
                    })
                }
            })
        }

        val sent = request(s.baseUrl.trim(), s.apiKey, body, tag, app)
        if (sent.text != null) return@withContext sent.text
        // 少数 OpenAI 兼容服务不认识 thinking 字段会直接 400；去掉该字段再试一次。
        // 只在明确指向 thinking 的错误上重试，其它错误（401/429/5xx）如实返回。
        if (sent.thinkingRejected) {
            val retry = buildJsonObject {
                body.forEach { (k, v) -> if (k != "thinking") put(k, v) }
            }
            DebugLogger.log(DebugLevel.WARN, tag, "接口不支持 thinking 字段，去掉后重试一次")
            return@withContext request(s.baseUrl.trim(), s.apiKey, retry, tag, app).text
        }
        null
    }

    /** 单次请求结果：[text] 为空表示失败；[thinkingRejected] 表示可去掉 thinking 再试。 */
    private data class Result(val text: String? = null, val thinkingRejected: Boolean = false)

    private fun request(endpoint: String, apiKey: String, body: JsonObject, tag: String, app: Context): Result {
        val conn = try {
            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = 8_000
                readTimeout = 30_000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, tag, "轻量通道连接失败：${e.message}")
            return Result()
        }
        return try {
            conn.outputStream.use {
                it.write(Json.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val raw = conn.errorStream?.bufferedReader()?.use { r -> r.readText() } ?: ""
                val thinkingRejected = code == 400 && raw.contains("thinking", ignoreCase = true)
                DebugLogger.log(DebugLevel.ERROR, tag, "轻量通道返回 $code：${raw.take(160)}")
                Log.d(TAG, "POST $endpoint -> $code | ${raw.take(200)}")
                return Result(thinkingRejected = thinkingRejected)
            }
            val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            // Token 记账：按用途 tag 归集（GATE / L3 / MEMSUM / SCRIPT …）
            runCatching { LlmUsage.from(root) }.getOrNull()?.let { UsageStats.record(app, tag, "", it) }
            val msg = root?.get("choices")
                ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
            val content = msg?.get("content")?.jsonPrimitive?.contentOrNull
                // 个别 thinking 模型关不掉时正文会落在 reasoning_content，正文为空则兜底取它
                ?: msg?.get("reasoning_content")?.jsonPrimitive?.contentOrNull
            if (content.isNullOrBlank()) {
                DebugLogger.log(DebugLevel.WARN, tag, "轻量通道空响应：${text.take(160)}")
                return Result()
            }
            Log.d(TAG, "POST $endpoint -> 200 | ${content.take(160)}")
            Result(content)
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, tag, "轻量通道异常：${e.message}")
            Result()
        } finally {
            runCatching { conn.disconnect() }
        }
    }
}
