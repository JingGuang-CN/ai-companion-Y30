package com.y30.app.net

import android.content.Context
import android.util.Log
import com.y30.app.data.Y30Params
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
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
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * 打电话专用的**极简流式**模型客户端。
 *
 * 为什么不复用 [OpenAiCompatLlmClient]：
 * 1. 那个客户端**永远带 tools**（工具调用是它的核心），而通话在第一句就要出声 ——
 *    带工具时模型可能先要求调用工具、要等好几轮才开口，电话里就是长时间干等；
 * 2. 它对外只有「等整段生成完才返回」的 `chat()`，通话必须**边生成边合成语音**，
 *    否则一句 10 秒的回复要等 10 秒后才开始响，完全不像打电话；
 * 3. 通信协议不同（无 tools → 不需要回传 `reasoning_content`），单独一条轻路径最不容易互相踩。
 *
 * 因此这里只做一件事：把历史发出去，用 SSE 逐块把正文 delta 回调出来，**不带任何工具**。
 * 与主聊天共用同一份「设置 → API 配置」和同一批超时 / 随机度参数，保证人格与响应风格一致。
 */
object PhoneLlm {

    /** 一轮通话回复的结果。失败时 [error] 是一句可直接展示给用户/记日志的人话。 */
    data class Result(
        val ok: Boolean,
        val text: String,          // 完整回复文本（流式拼接结果）
        val error: String = "",
        val chunks: Int = 0,       // 收到的数据块数（证明 AI 存活过）
        val waitedSec: Int = 0,
        /**
         * 从发出请求到**第一段正文**到达的毫秒数。
         * 这是打电话最关键的数字：它包含模型的思考耗时（若模型先想后说，这段会很长，
         * 靠"让 AI 少说几个字"是治不好的，只能换不思考的模型或调低思考强度）。
         * -1 表示没收到任何正文。
         */
        val firstDeltaMs: Int = -1,
        /** 挂断/打断导致连接被主动断开，不是模型出错；调用方不该把它记成失败。 */
        val stopped: Boolean = false
    )

    /**
     * 发一轮请求并**逐块回调正文**。
     *
     * @param onDelta 每收到一段正文就回调一次。**在 IO 线程回调**，调用方需自行保证线程安全
     *   （通话侧只往队列里塞句子，不做 UI 操作）。
     * @return 成功 [Result.ok]=true 且 [Result.text] 为完整正文；失败 ok=false。
     */
    suspend fun stream(
        context: Context,
        history: List<LlmChatMessage>,
        onDelta: (String) -> Unit,
        control: GenerationHandle? = null,
        /** 归属对话 id：Token 仪表盘按对话分账用。 */
        cid: String = ""
    ): Result = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val s = ApiConfig.load(app)
        if (!s.usable()) {
            return@withContext Result(false, "", "还没有配置主模型接口，请到 设置 → API 配置 里填写地址 / Key / 模型名")
        }
        val endpoint = s.baseUrl.trim()
        val idleSec = Y30Params.int(app, Y30Params.HTTP_READ_TIMEOUT_SEC)
        val connectSec = Y30Params.int(app, Y30Params.HTTP_CONNECT_TIMEOUT_SEC)
        val maxTokens = Y30Params.int(app, Y30Params.MODEL_MAX_TOKENS)
        val temperature = Y30Params.float(app, Y30Params.TEMPERATURE)
        // 关掉思考模式：模型不再「先说前想 3~5 秒」，第一段正文来得早得多 —— 电话里最值钱的就是这几秒。
        // 官方（DeepSeek Chat Completions / OpenAI 兼容格式）字段为顶层 {"thinking":{"type":"disabled"}}，
        // 默认是 enabled；不支持的第三方中转可能在带这个字段时报错，故做成开关由用户自行决定。
        val noThinking = Y30Params.bool(app, Y30Params.PHONE_DISABLE_THINKING)

        val body = buildJsonObject {
            put("model", s.model.trim())
            put("temperature", temperature.toDouble())
            if (maxTokens > 0) put("max_tokens", maxTokens)
            put("messages", buildJsonArray { history.forEach { add(buildJsonObject {
                put("role", it.role)
                put("content", it.content)
            }) } })
            // 通话固定走流式：没有流式就无法「边生成边说话」，也无法用数据到达判断 AI 是否存活
            put("stream", true)
            if (Y30Params.bool(app, Y30Params.STREAM_USAGE)) {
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

        // 登记连接：挂断时直接 disconnect，让阻塞的 readLine() 立即退出。
        control?.bind(conn)
        val started = System.currentTimeMillis()
        var firstDeltaMs = -1
        val sb = StringBuilder()
        var chunks = 0
        // usage 附在最后一个 chunk（无 choices）；拿到就记账，中断/挂断时通常没有
        var usage: LlmUsage? = null
        try {
            if (control?.isCancelled == true) return@withContext Result(false, "", stopped = true)
            conn.outputStream.use {
                it.write(Json.encodeToString(kotlinx.serialization.json.JsonObject.serializer(), body).toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val raw = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                Log.d("Y30Phone", "POST $endpoint -> $code | resp=${raw.take(300)}")
                // 关思考是我们自己加的非标准字段：中转/别家模型不认时会直接 400，得把出路告诉用户
                val hint = if (noThinking && code == 400 && raw.contains("thinking", ignoreCase = true))
                    "（这份接口不认识「关思考」字段，请到 设置 → 参数调整 → 打电话 关掉「通话时关掉模型思考」）" else ""
                return@withContext Result(false, sb.toString(), "接口返回 $code：${raw.take(200)}$hint")
            }
            val reader: BufferedReader = InputStreamReader(conn.inputStream, Charsets.UTF_8).buffered()
            var sawSse = false
            reader.use { r ->
                while (true) {
                    // 挂断/用户插话 → 连接已断，不再把后续 delta 送进朗读队列。
                    if (control?.isCancelled == true) return@withContext Result(false, sb.toString(), stopped = true)
                    // 超时抛 SocketTimeoutException → 说明这些秒内一个字节都没有，AI 卡住/断了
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
                    runCatching { LlmUsage.from(root)?.let { usage = it } }
                    val d = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: continue
                    val piece = d["delta"]?.jsonObject ?: d["message"]?.jsonObject
                    // 只取正文。思考内容（reasoning_content）不朗读、不入正文 —— 电话里不该"念草稿"。
                    val delta = piece?.get("content")?.jsonPrimitive?.contentOrNull ?: continue
                    if (delta.isEmpty()) continue
                    if (firstDeltaMs < 0) firstDeltaMs = (System.currentTimeMillis() - started).toInt()
                    sb.append(delta)
                    onDelta(delta)
                }
            }
            if (!sawSse) {
                // 服务端无视 stream、直接回了一整段 JSON：本轻路径不做非流式兜底。
                // 电话的要害是"边生成边说"，整段等回来就没有通话感了 —— 如实报错，不假装成功。
                return@withContext Result(false, "", "服务端没有返回流式（SSE）数据，电话需要流式支持")
            }
            val secs = ((System.currentTimeMillis() - started) / 1000).toInt()
            usage?.let { runCatching { UsageStats.record(app, "PHONE", cid, it) } }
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