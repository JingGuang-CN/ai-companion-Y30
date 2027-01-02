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

object PlainLlm {

    private const val TAG = "Y30PlainLlm"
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
        val body = buildJsonObject {
            put("model", model)
            put("temperature", temperature)
            put("max_tokens", maxTokens)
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
        if (sent.thinkingRejected) {
            val retry = buildJsonObject {
                body.forEach { (k, v) -> if (k != "thinking") put(k, v) }
            }
            DebugLogger.log(DebugLevel.WARN, tag, "接口不支持 thinking 字段，去掉后重试一次")
            return@withContext request(s.baseUrl.trim(), s.apiKey, retry, tag, app).text
        }
        null
    }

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
