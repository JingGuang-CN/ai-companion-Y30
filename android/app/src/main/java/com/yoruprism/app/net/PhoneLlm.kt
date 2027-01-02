package com.yoruprism.app.net

import android.content.Context
import android.util.Log
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

object PhoneLlm {

    data class Result(
        val ok: Boolean,
        val text: String,
        val error: String = "",
        val chunks: Int = 0,
        val waitedSec: Int = 0,
        val firstDeltaMs: Int = -1,
        val stopped: Boolean = false
    )

    suspend fun stream(
        context: Context,
        history: List<LlmChatMessage>,
        onDelta: (String) -> Unit,
        control: GenerationHandle? = null,
        /** Conversation used to attribute token usage. */
        cid: String = ""
    ): Result = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val s = ApiConfig.load(app)
        if (!s.usable()) {
            return@withContext Result(false, "", "还没有配置主模型接口，请到 设置 → API 配置 里填写地址 / Key / 模型名")
        }
        val endpoint = s.baseUrl.trim()
        val idleSec = YoruPrismParams.int(app, YoruPrismParams.HTTP_READ_TIMEOUT_SEC)
        val connectSec = YoruPrismParams.int(app, YoruPrismParams.HTTP_CONNECT_TIMEOUT_SEC)
        val maxTokens = YoruPrismParams.int(app, YoruPrismParams.MODEL_MAX_TOKENS)
        val temperature = YoruPrismParams.float(app, YoruPrismParams.TEMPERATURE)
        val noThinking = YoruPrismParams.bool(app, YoruPrismParams.PHONE_DISABLE_THINKING)

        val body = buildJsonObject {
            put("model", s.model.trim())
            put("temperature", temperature.toDouble())
            if (maxTokens > 0) put("max_tokens", maxTokens)
            put("messages", buildJsonArray { history.forEach { add(buildJsonObject {
                put("role", it.role)
                put("content", it.content)
            }) } })
            put("stream", true)
            if (YoruPrismParams.bool(app, YoruPrismParams.STREAM_USAGE)) {
                put("stream_options", buildJsonObject { put("include_usage", true) })
            }
            if (noThinking) put("thinking", buildJsonObject { put("type", "disabled") })
        }
        DebugLogger.log(
            DebugLevel.CALC, "PHONE",
            "通话请求：模型=${s.model.trim()} 思考=${if (noThinking) "关闭" else "开启（默认，先想后说）"}" +
                " 随机度=$temperature 文本上限=${if (maxTokens > 0) maxTokens else "不限"} 历史${history.size}条"
        )

        val conn: HttpURLConnection = try {
            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = connectSec * 1000
                readTimeout = idleSec * 1000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", "text/event-stream")
                setRequestProperty("Authorization", "Bearer ${s.apiKey}")
            }
        } catch (e: Exception) {
            return@withContext Result(false, "", "无法连接：$endpoint（${e.message}）")
        }

        control?.bind(conn)
        val started = System.currentTimeMillis()
        var firstDeltaMs = -1
        val sb = StringBuilder()
        var chunks = 0
        // Interrupted calls may end before the server sends usage.
        val stream = ApiStream(s.apiFormat)
        try {
            if (control?.isCancelled == true) return@withContext Result(false, "", stopped = true)
            conn.outputStream.use {
                it.write(Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), ApiProtocol.request(body, s.apiFormat)).toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val raw = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                Log.d("YoruPrismPhone", "POST $endpoint -> $code | resp=${raw.take(300)}")
                val hint = if (s.apiFormat == ApiFormat.CHAT_COMPLETIONS && noThinking && code == 400 && raw.contains("thinking", ignoreCase = true))
                    "（这份接口不认识「关思考」字段，请到 设置 → 参数调整 → 打电话 关掉「通话时关掉模型思考」）" else ""
                return@withContext Result(false, sb.toString(), "接口返回 $code：${raw.take(200)}$hint")
            }
            val reader: BufferedReader = InputStreamReader(conn.inputStream, Charsets.UTF_8).buffered()
            var sawSse = false
            reader.use { r ->
                while (true) {
                    if (control?.isCancelled == true) return@withContext Result(false, sb.toString(), stopped = true)
                    val line = r.readLine() ?: break
                    val t = line.trim()
                    if (t.isEmpty() || t.startsWith(":")) continue
                    if (!t.startsWith("data:")) continue
                    sawSse = true
                    val payload = t.removePrefix("data:").trim()
                    if (payload == "[DONE]") break
                    chunks++
                    val root = try {
                        Json.parseToJsonElement(payload).jsonObject
                    } catch (_: Exception) {
                        null
                    } ?: continue
                    val delta = stream.feed(root)
                    if (delta.isNotEmpty()) {
                        if (firstDeltaMs < 0) firstDeltaMs = (System.currentTimeMillis() - started).toInt()
                        sb.append(delta)
                        onDelta(delta)
                    }
                    if (root["type"]?.jsonPrimitive?.contentOrNull == "response.completed") break
                }
            }
            if (!sawSse) {
                return@withContext Result(false, "", "服务端没有返回流式（SSE）数据，电话需要流式支持")
            }
            val secs = ((System.currentTimeMillis() - started) / 1000).toInt()
            stream.result()
            stream.usage?.let { runCatching { UsageStats.record(app, "PHONE", cid, it) } }
            Result(true, sb.toString(), chunks = chunks, waitedSec = secs, firstDeltaMs = firstDeltaMs)
        } catch (e: SocketTimeoutException) {
            if (control?.isCancelled == true) Result(false, sb.toString(), stopped = true)
            else {
                val secs = ((System.currentTimeMillis() - started) / 1000).toInt().let { if (it < idleSec) idleSec else it }
                Result(false, sb.toString(), "连续 ${secs} 秒没有收到 AI 的任何数据，判定为「AI 未响应」", chunks, secs, firstDeltaMs)
            }
        } catch (e: Exception) {
            if (control?.isCancelled == true) Result(false, sb.toString(), stopped = true)
            else Result(false, sb.toString(), "通话请求异常：${e.message}", chunks,
                ((System.currentTimeMillis() - started) / 1000).toInt(), firstDeltaMs)
        } finally {
            control?.unbind()
            conn.disconnect()
        }
    }
}
