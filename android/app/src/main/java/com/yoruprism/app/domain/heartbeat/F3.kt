package com.yoruprism.app.domain.heartbeat

import android.content.Context
import com.yoruprism.app.data.BuiltinPrompts
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.net.ApiFormat
import com.yoruprism.app.net.ApiProtocol
import com.yoruprism.app.net.ApiConfig
import com.yoruprism.app.net.LlmUsage
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL

object F3 {

    data class Verdict(
        val restDay: Boolean?,
        val dateKey: String?,
        val reason: String = "",
        val ok: Boolean = true
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    private const val MAX_CHARS = 1500

    private const val RECENT_MESSAGES = 4

    private val systemPrompt: String get() = BuiltinPrompts.text("f3.system")

    suspend fun judge(context: Context, userText: String, aiText: String = ""): Verdict =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val s = ApiConfig.load(app)
            if (!s.usable()) {
                return@withContext Verdict(null, null, "未配置 API，F3 跳过", ok = false)
            }
            val model = F3Prefs.model(app).ifBlank { s.model }
            val outputLimit = if (s.apiFormat == ApiFormat.RESPONSES) {
                YoruPrismParams.int(app, YoruPrismParams.AUX_RESPONSES_MAX_TOKENS)
            } else 60
            val body = buildJsonObject {
                put("model", model)
                put("temperature", 0.0)
                put("max_tokens", outputLimit)
                put("thinking", buildJsonObject { put("type", "disabled") })
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "system")
                        put("content", systemPrompt)
                    })
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", trimContext(userText, aiText))
                    })
                })
            }

            val conn = try {
                (URL(s.baseUrl.trim()).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = 8_000
                    readTimeout = 12_000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer ${s.apiKey}")
                }
            } catch (e: Exception) {
                DebugLogger.log(DebugLevel.WARN, "F3", "连接失败，跳过：${e.message}")
                return@withContext Verdict(null, null, "连接失败", ok = false)
            }

            try {
                conn.outputStream.use {
                    it.write(Json.encodeToString(JsonObject.serializer(), ApiProtocol.request(body, s.apiFormat)).toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    val raw = conn.errorStream?.bufferedReader()?.use { r -> r.readText() } ?: ""
                    DebugLogger.log(DebugLevel.WARN, "F3", "接口返回 $code，跳过：${raw.take(120)}")
                    return@withContext Verdict(null, null, "接口 $code", ok = false)
                }
                val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                val root = runCatching { json.parseToJsonElement(text).jsonObject }.getOrNull()
                runCatching { LlmUsage.from(root) }
                    .getOrNull()?.let { com.yoruprism.app.net.UsageStats.record(context, "F3", "", it) }
                val content = root?.let { ApiProtocol.parse(it, s.apiFormat).content }
                    ?: return@withContext Verdict(null, null, "空响应", ok = false)
                val v = parse(content)
                if (v.restDay != null) {
                    DebugLogger.log(
                        DebugLevel.INFO, "F3",
                        "判定：${if (v.restDay) "休息日" else "工作日"}（${v.reason}）"
                    )
                }
                v
            } catch (e: Exception) {
                DebugLogger.log(DebugLevel.WARN, "F3", "判定异常，跳过：${e.message}")
                Verdict(null, null, e.message ?: "异常", ok = false)
            } finally {
                runCatching { conn.disconnect() }
            }
        }

    private fun trimContext(userText: String, aiText: String): String {
        val u = userText.take(MAX_CHARS)
        val a = aiText.take(MAX_CHARS / 2)
        return BuiltinPrompts.render("f3.context", "user" to u, "ai" to a)
            .let { if (a.isBlank()) it.removeSuffix("\nAI：") else it }
            .take(MAX_CHARS)
    }

    fun parse(raw: String): Verdict {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return Verdict(null, null, "非 JSON 输出")
        val obj = runCatching { json.parseToJsonElement(raw.substring(start, end + 1)).jsonObject }.getOrNull()
            ?: return Verdict(null, null, "JSON 解析失败")
        val rest = when (val p = obj["restday"]?.jsonPrimitive) {
            null -> null
            else -> when (p.contentOrNull?.lowercase()) {
                "true", "1", "yes" -> true
                "false", "0", "no" -> false
                else -> null
            }
        }
        val date = obj["date"]?.jsonPrimitive?.contentOrNull?.takeIf {
            Regex("""\d{4}-\d{2}-\d{2}""").matches(it)
        }
        val reason = obj["reason"]?.jsonPrimitive?.contentOrNull?.take(30) ?: ""
        return Verdict(rest, date, reason)
    }

    fun apply(context: Context, v: Verdict): Boolean {
        val rest = v.restDay ?: return false
        val key = v.dateKey ?: java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            .format(java.util.Date())
        val kind = if (rest) DayType.Kind.RESTDAY else DayType.Kind.HARD_CLASS
        DayType.setF3Override(context, key, kind)
        DebugLogger.log(DebugLevel.INFO, "F3", "已记录 $key = ${kind.label}（${v.reason}）")
        return true
    }
}
