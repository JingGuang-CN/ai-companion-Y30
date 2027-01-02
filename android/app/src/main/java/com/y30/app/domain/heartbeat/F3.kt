package com.y30.app.domain.heartbeat

import android.content.Context
import com.y30.app.data.BuiltinPrompts
import com.y30.app.net.ApiConfig
import com.y30.app.net.LlmChatMessage
import com.y30.app.net.LlmUsage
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
 * F3：一个只做一件事的小判定器——**从每一轮对话里听出"这人今天/这周是不是不上班/不上课"**。
 *
 * 为什么要单独一个"AI"：
 * - 主模型每一轮都在处理聊天，让它顺手判断日型，注意力会被稀释，还容易漏；
 * - 这件事的判断很简单（"我们调休，周六上课"/"今天放假"），用**小模型**就够，成本几乎为零；
 * - 用**每轮独立判断**（而不是攒多轮再总结）反而更准：上下文永远只有这一轮，
 *   不会被前面的对话带偏——这就是用户说的"防止注意力分散"。
 *
 * 设计约束（对齐用户的原始要求）：
 * - **调用主 AI 的 API key**（同一套配置），但**模型名可单独指定**，
 *   默认留空 = 跟随主模型；你可以填一个便宜的/小参数模型（如 GitHub 上那些 0.5B~1.5B 的 GGUF 服务、
 *   或者任何 OpenAI 兼容端点），F3 就只花那个模型的钱；
 * - **上下文硬限制 2048 token**：只喂最近几条对话（按字符裁剪到约 2048 token），绝不整段历史；
 * - 判断失败/超时/接口不认识 → **静默跳过**，绝不阻塞聊天，也绝不编造日型。
 *
 * 输出（严格一行 JSON）：
 * ```json
 * {"restday": true|false|null, "date": "2026-10-18"|null, "reason": "短句"}
 * ```
 * - restday=true  → 那天是休息日（放假/不用去学校）
 * - restday=false → 那天要上班/补课（调休上班）
 * - restday=null  → 没听出来
 */
object F3 {

    /** 判定结果。 */
    data class Verdict(
        val restDay: Boolean?,       // null = 没听出来
        val dateKey: String?,        // 哪一天（yyyy-MM-dd）；null = 今天
        val reason: String = "",     // 模型给的一句话依据（写日志用）
        val ok: Boolean = true       // 调用本身是否成功（失败时不改任何状态）
    )

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** 上下文预算：2048 token ≈ 中文 2000 字左右，保守取 1500 字防超。 */
    private const val MAX_CHARS = 1500

    /** 单轮参与判断的最近消息条数（够看清"刚才聊了什么"即可）。 */
    private const val RECENT_MESSAGES = 4

    /** F3 的 system：可在「设置 → 提示词 → 内置提示词 → 判定类」改写。 */
    private val systemPrompt: String get() = BuiltinPrompts.text("f3.system")

    /**
     * 用最近几条消息判断一次日型，**不与历史对话混合**（每次都只喂这几条）。
     *
     * @param userText 用户刚发的那条（主输入）
     * @param aiText   AI 刚回的（可选，帮助理解上下文）
     */
    suspend fun judge(context: Context, userText: String, aiText: String = ""): Verdict =
        withContext(Dispatchers.IO) {
            val app = context.applicationContext
            val s = ApiConfig.load(app)
            if (!s.usable()) {
                // 没配 API 就什么都不做——F3 是增强，不是必需
                return@withContext Verdict(null, null, "未配置 API，F3 跳过", ok = false)
            }
            val model = F3Prefs.model(app).ifBlank { s.model }
            val body = buildJsonObject {
                put("model", model)
                put("temperature", 0.0)
                put("max_tokens", 60)
                // 关思考：小模型不需要想，而且要快、要便宜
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
                    it.write(Json.encodeToString(JsonObject.serializer(), body).toByteArray(Charsets.UTF_8))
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
                    .getOrNull()?.let { com.y30.app.net.UsageStats.record(context, "F3", "", it) }
                val content = root?.get("choices")
                    ?.jsonArray
                    ?.firstOrNull()?.jsonObject
                    ?.get("message")?.jsonObject?.get("content")?.jsonPrimitive?.contentOrNull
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

    /** 把这一轮的对话裁到 2048 token 预算内（按字符近似：中文约 1.5 字/token，取 1500 字）。 */
    private fun trimContext(userText: String, aiText: String): String {
        val u = userText.take(MAX_CHARS)
        val a = aiText.take(MAX_CHARS / 2)
        return BuiltinPrompts.render("f3.context", "user" to u, "ai" to a)
            // 改造前 a 为空时不会输出「AI：」这一行，保持默认行为逐字一致
            .let { if (a.isBlank()) it.removeSuffix("\nAI：") else it }
            .take(MAX_CHARS)
    }

    /** 从模型返回里抠出 JSON 并解析；任何异常都退回"没听出来"。 */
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

    /**
     * 把判定结果落成日型覆盖（只影响日型判定，不影响好感度/频率上限）。
     * 只在"听出来了"时才写，避免模型瞎猜把日型搞乱。
     */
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
