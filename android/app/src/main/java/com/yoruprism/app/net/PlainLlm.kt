package com.yoruprism.app.net

import android.content.Context
import android.util.Log
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

object PlainLlm {

    private const val TAG = "YoruPrismPlainLlm"
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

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
        val model = if (usage.isBlank()) s.model else AuxModelConfig.resolve(app, usage, s.model)
        // Responses counts reasoning in its output limit; small Chat budgets cannot be reused.
        val outputLimit = if (s.apiFormat == ApiFormat.RESPONSES) {
            YoruPrismParams.int(app, YoruPrismParams.AUX_RESPONSES_MAX_TOKENS)
        } else maxTokens
        val body = buildJsonObject {
            put("model", model)
            put("temperature", temperature)
            put("max_tokens", outputLimit)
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

        val sent = request(s.baseUrl.trim(), s.apiKey, body, tag, app, s.apiFormat)
        if (sent.text != null) return@withContext sent.text
        if (sent.thinkingRejected) {
            val retry = buildJsonObject {
                body.forEach { (k, v) -> if (k != "thinking") put(k, v) }
            }
            DebugLogger.log(DebugLevel.WARN, tag, "接口不支持 thinking 字段，去掉后重试一次")
            return@withContext request(s.baseUrl.trim(), s.apiKey, retry, tag, app, s.apiFormat).text
        }
        null
    }

    private data class Result(val text: String? = null, val thinkingRejected: Boolean = false)

    private fun request(endpoint: String, apiKey: String, body: JsonObject, tag: String, app: Context, format: ApiFormat): Result {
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
                it.write(Json.encodeToString(JsonObject.serializer(), ApiProtocol.request(body, format)).toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val raw = conn.errorStream?.bufferedReader()?.use { r -> r.readText() } ?: ""
                val thinkingRejected = format == ApiFormat.CHAT_COMPLETIONS && code == 400 && raw.contains("thinking", ignoreCase = true)
                DebugLogger.log(DebugLevel.ERROR, tag, "轻量通道返回 $code：${raw.take(160)}")
                Log.d(TAG, "POST $endpoint -> $code | ${raw.take(200)}")
                return Result(thinkingRejected = thinkingRejected)
            }
            val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
            // Attribute usage to the caller rather than the main conversation.
            runCatching { LlmUsage.from(root) }.getOrNull()?.let { UsageStats.record(app, tag, "", it) }
            val message = root?.let { ApiProtocol.parse(it, format) }
            val content = message?.content?.ifBlank { message.thought }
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
