package com.y30.app.net

import android.content.Context
import android.util.Log
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.ProfileOverrides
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
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

data class ApiSettings(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val enabled: Boolean = false,
    val visionBaseUrl: String = "",
    val visionApiKey: String = "",
    val visionModel: String = "",
    val visionEnabled: Boolean = false,
    val multimodalEnabled: Boolean = false
) {
    fun usable(): Boolean = enabled && baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()

    fun visionUsable(): Boolean =
        visionEnabled && visionBaseUrl.isNotBlank() && visionApiKey.isNotBlank() && visionModel.isNotBlank()

    fun mainMultimodal(): Boolean = multimodalEnabled && usable()
}

object ApiConfig {
    private const val PREFS = "y30_api"

    fun load(context: Context): ApiSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ApiSettings(
            baseUrl = ProfileOverrides.api(context, "base_url", p.getString("base_url", "") ?: ""),
            apiKey = ProfileOverrides.api(context, "api_key", p.getString("api_key", "") ?: ""),
            model = ProfileOverrides.api(context, "model", p.getString("model", "") ?: ""),
            enabled = ProfileOverrides.apiBool(context, "enabled", p.getBoolean("enabled", false)),
            visionBaseUrl = ProfileOverrides.api(
                context, "vision_base_url", p.getString("vision_base_url", "") ?: ""
            ),
            visionApiKey = ProfileOverrides.api(
                context, "vision_api_key", p.getString("vision_api_key", "") ?: ""
            ),
            visionModel = ProfileOverrides.api(context, "vision_model", p.getString("vision_model", "") ?: ""),
            visionEnabled = ProfileOverrides.apiBool(
                context, "vision_enabled", p.getBoolean("vision_enabled", false)
            ),
            multimodalEnabled = ProfileOverrides.apiBool(
                context, "main_multimodal", p.getBoolean("main_multimodal", false)
            )
        )
    }

    fun save(context: Context, s: ApiSettings) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
            .putString("base_url", s.baseUrl.trim())
            .putString("api_key", s.apiKey.trim())
            .putString("model", s.model.trim())
            .putBoolean("enabled", s.enabled)
            .putString("vision_base_url", s.visionBaseUrl.trim())
            .putString("vision_api_key", s.visionApiKey.trim())
            .putString("vision_model", s.visionModel.trim())
            .putBoolean("vision_enabled", s.visionEnabled)
            .putBoolean("main_multimodal", s.multimodalEnabled)
            .apply()
        apply(context)
    }

    fun apply(context: Context) {
        val s = load(context)
        Log.d("Y30Cfg", "base=${s.baseUrl} model=${s.model} keyLen=${s.apiKey.length}")
        if (s.usable()) {
            Llm.set(
                OpenAiCompatLlmClient(
                    s.baseUrl.trim(), s.apiKey, s.model, context.applicationContext,
                    com.y30.app.tools.ToolRunner(context.applicationContext)
                )
            )
        } else {
            Llm.set(PlaceholderLlmClient())
        }
    }
}

private data class RoundResult(
    val code: Int,
    val err: String = "",
    val content: String = "",
    val toolCalls: JsonArray? = null,
    val silent: Boolean = false,
    val waitedSec: Int = 0,
    val chunks: Int = 0,
    val aborted: Boolean = false,
    val thoughtChars: Int = 0,
    val thought: String = "",
    val usage: LlmUsage? = null
)

class OpenAiCompatLlmClient(
    private val endpoint: String,
    private val apiKey: String,
    private val model: String,
    private val appContext: Context,
    private val toolRunner: com.y30.app.tools.ToolRunner? = null
) : LlmClient {

    override val isConfigured: Boolean = true

    private companion object {
        val REASONING_PLACEHOLDER: String
            get() = BuiltinPrompts.text("api.reasoning_placeholder")

        fun extractReasoning(o: JsonObject): String {
            o["reasoning_content"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { return it }
            o["reasoning"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotEmpty() }?.let { return it }
            val details = runCatching { o["reasoning_details"]?.jsonArray }.getOrNull() ?: return ""
            val sb = StringBuilder()
            for (el in details) {
                val e = runCatching { el.jsonObject }.getOrNull() ?: continue
                e["text"]?.jsonPrimitive?.contentOrNull?.let { sb.append(it) }
            }
            return sb.toString()
        }
    }

    override suspend fun chat(history: List<LlmChatMessage>): String =
        chatWithThought(history).content

    override suspend fun chatWithThought(
        history: List<LlmChatMessage>,
        control: GenerationHandle?,
        cid: String
    ): LlmReply = withContext(Dispatchers.IO) {
        if (endpoint.isBlank()) return@withContext LlmReply("（接口地址无效：请在设置里填写完整的接口地址）")
        //
        val msgs = mutableListOf<JsonObject>()
        val sysPrefix = StringBuilder()
        toolRunner?.let { sysPrefix.append(it.buildSystemMessage()) }
        var from = 0
        if (history.isNotEmpty() && history[0].role == "system") {
            val chatSys = history[0].content
            if (chatSys.isNotBlank()) {
                if (sysPrefix.isNotEmpty()) sysPrefix.append("\n\n")
                sysPrefix.append(chatSys)
            }
            from = 1
        }
        if (sysPrefix.isNotEmpty()) {
            msgs.add(buildJsonObject {
                put("role", "system")
                put("content", sysPrefix.toString())
            })
        }
        for (i in from until history.size) {
            val m = history[i]
            msgs.add(if (m.images.isEmpty()) buildJsonObject {
                put("role", m.role)
                put("content", m.content)
                if (toolRunner != null && m.role == "assistant") put("reasoning_content", REASONING_PLACEHOLDER)
            } else buildJsonObject {
                put("role", m.role)
                put("content", buildJsonArray {
                    add(buildJsonObject {
                        put("type", "text")
                        put("text", m.content)
                    })
                    m.images.forEach { url ->
                        add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject { put("url", url) })
                        })
                    }
                })
            })
        }

        var round = 0
        val thoughtBuf = StringBuilder()
        val maxRounds = Y30Params.int(appContext, Y30Params.TOOL_ROUNDS)
        val maxTokens = Y30Params.int(appContext, Y30Params.MODEL_MAX_TOKENS)
        val temperature = Y30Params.float(appContext, Y30Params.TEMPERATURE)
        val stream = Y30Params.bool(appContext, Y30Params.STREAM_MODE)
        val idleSec = Y30Params.int(appContext, Y30Params.HTTP_READ_TIMEOUT_SEC)
        while (round < maxRounds) {
            if (control?.isCancelled == true) return@withContext LlmReply("")
            control?.awaitResume()
            if (control?.isCancelled == true) return@withContext LlmReply("")
            round++
            val body = buildJsonObject {
                put("model", model)
                put("temperature", temperature.toDouble())
                if (maxTokens > 0) put("max_tokens", maxTokens)
                val thinkLevel = Y30Params.int(appContext, Y30Params.THINKING_LEVEL)
                when {
                    thinkLevel < 0 -> put("thinking", buildJsonObject { put("type", "disabled") })
                    thinkLevel > 0 -> put("thinking", buildJsonObject {
                        put("type", "enabled")
                        put("budget_tokens", if (thinkLevel >= 2) 8192 else 2048)
                    })
                    else -> {   }
                }
                put("messages", buildJsonArray { msgs.forEach { msg -> add(msg) } })
                toolRunner?.let {
                    put("tools", buildJsonArray { it.functionSchemas().forEach { schema -> add(schema) } })
                    put("tool_choice", "auto")
                }
            }

            val r = requestRound(body, stream, idleSec, control)
            if (r.thought.isNotBlank()) {
                if (thoughtBuf.isNotEmpty()) thoughtBuf.append("\n\n")
                thoughtBuf.append(r.thought.trim())
            }
            if (r.aborted) return@withContext LlmReply("", thoughtBuf.toString())
            if (r.silent) {
                DebugLogger.log(
                    DebugLevel.ERROR, "Api",
                    "第 ${round} 轮：连续 ${r.waitedSec}s 未收到任何数据，判定 AI 未响应"
                )
                return@withContext LlmReply("（第 $round 轮连续 ${r.waitedSec} 秒没有收到 AI 的任何数据，判定为「AI 未响应」，已停止。" +
                    "若模型在长时间思考或网络较慢，可到 设置 → 参数调整 调大「单轮静默上限」）",
                    thought = thoughtBuf.toString())
            }
            if (r.code == 0) {
                return@withContext LlmReply("（无法连接：$endpoint，请检查地址与网络 —— ${r.err}）",
                    thought = thoughtBuf.toString())
            }
            if (r.code !in 200..299) {
                return@withContext LlmReply(brief(r.code, r.err, endpoint), thought = thoughtBuf.toString())
            }

            DebugLogger.log(
                DebugLevel.CALC, "Api",
                "第 ${round} 轮完成：耗时 ${r.waitedSec}s，收到 ${r.chunks} 个数据块" +
                    (if (r.thoughtChars > 0) "（含思考内容 ${r.thoughtChars} 字）" else "") +
                    (if (r.toolCalls != null) "，AI 要求调用工具" else "，AI 直接作答")
            )

            r.usage?.let { u ->
                UsageStats.record(appContext, "MAIN", cid, u)
                DebugLogger.log(
                    DebugLevel.CALC, "Api",
                    "第 ${round} 轮计量：上下文 ${u.promptTokens} tok" +
                        "（缓存命中 ${u.cacheHitTokens} / 未命中 ${u.cacheMissTokens}）" +
                        "，输出 ${u.completionTokens} tok"
                )
            }

            val toolCalls = r.toolCalls
            if (toolRunner != null && toolCalls != null && toolCalls.isNotEmpty()) {
                if (control?.isCancelled == true) return@withContext LlmReply("", thoughtBuf.toString())
                control?.awaitResume()
                if (control?.isCancelled == true) return@withContext LlmReply("", thoughtBuf.toString())
                msgs.add(buildJsonObject {
                    put("role", "assistant")
                    put("reasoning_content", if (r.thought.isNotBlank()) r.thought else REASONING_PLACEHOLDER)
                    if (r.content.isNotBlank()) put("content", r.content)
                    put("tool_calls", toolCalls)
                })
                for (tc in toolCalls) {
                    val t = tc.jsonObject
                    val callId = t["id"]?.jsonPrimitive?.contentOrNull ?: ""
                    val fn = t["function"]?.jsonObject
                    val fnName = fn?.get("name")?.jsonPrimitive?.contentOrNull ?: ""
                    val fnArgs = fn?.get("arguments")?.jsonPrimitive?.contentOrNull ?: ""
                    msgs.add(buildJsonObject {
                        put("role", "tool")
                        put("tool_call_id", callId)
                        put("content", toolRunner.execute(fnName, fnArgs, cid))
                    })
                    if (fnName == com.y30.app.tools.ToolRunner.VIEW_IMAGE) {
                        val no = runCatching {
                            Json.parseToJsonElement(fnArgs).jsonObject["no"]
                                ?.jsonPrimitive?.contentOrNull?.trim()?.toIntOrNull()
                        }.getOrNull() ?: 0
                        val path = toolRunner.imagePathByNo(no)
                        val b64 = path?.let { com.y30.app.data.ImageStore.toJpegBase64(it) }
                        if (b64 != null) {
                            msgs.add(buildJsonObject {
                                put("role", "user")
                                put("content", buildJsonArray {
                                    add(buildJsonObject {
                                        put("type", "text")
                                        put("text", "[已调取图 #$no 原图，可直接看图作答]")
                                    })
                                    add(buildJsonObject {
                                        put("type", "image_url")
                                        put("image_url", buildJsonObject {
                                            put("url", "data:image/jpeg;base64,$b64")
                                        })
                                    })
                                })
                            })
                        }
                    }
                }
            } else {
                return@withContext LlmReply(
                    content = if (r.content.isNotBlank()) r.content else "（模型没有返回内容）",
                    thought = thoughtBuf.toString()
                )
            }
        }
        LlmReply(
            content = "（已达到工具调用轮数上限 $maxRounds 轮，已停止；可在 设置 → 参数调整 里调大「工具调用最多轮次」）",
            thought = thoughtBuf.toString()
        )
    }


    private fun requestRound(
        body: JsonObject,
        stream: Boolean,
        idleSec: Int,
        control: GenerationHandle?
    ): RoundResult {
        if (control?.isCancelled == true) return RoundResult(200, aborted = true)
        val payload = if (stream) buildJsonObject {
            body.forEach { (k, v) -> put(k, v) }
            put("stream", true)
            if (Y30Params.bool(appContext, Y30Params.STREAM_USAGE)) {
                put("stream_options", buildJsonObject { put("include_usage", true) })
            }
        } else body

        val conn: HttpURLConnection = try {
            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                connectTimeout = Y30Params.int(appContext, Y30Params.HTTP_CONNECT_TIMEOUT_SEC) * 1000
                readTimeout = idleSec * 1000
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", if (stream) "text/event-stream" else "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
        } catch (e: Exception) {
            return RoundResult(0, e.message ?: e.javaClass.simpleName)
        }

        control?.bind(conn)
        val started = System.currentTimeMillis()
        try {
            if (control?.isCancelled == true) return RoundResult(200, aborted = true)
            conn.outputStream.use {
                it.write(Json.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8))
            }
            val code = conn.responseCode
            if (code !in 200..299) {
                val raw = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                Log.d("Y30Api", "POST $endpoint -> $code | resp=${raw.take(400)}")
                return RoundResult(code, raw, waitedSec = secs(started))
            }
            return if (stream) readStream(conn, started, control) else readWhole(conn, started, control)
        } catch (e: SocketTimeoutException) {
            if (control?.isCancelled == true) return RoundResult(200, aborted = true, waitedSec = secs(started))
            return RoundResult(200, silent = true, waitedSec = secs(started).let { if (it < idleSec) idleSec else it })
        } catch (e: Exception) {
            if (control?.isCancelled == true) return RoundResult(200, aborted = true, waitedSec = secs(started))
            return RoundResult(0, e.message ?: e.javaClass.simpleName, waitedSec = secs(started))
        } finally {
            control?.unbind()
            conn.disconnect()
        }
    }

    private fun readWhole(conn: HttpURLConnection, started: Long, control: GenerationHandle?): RoundResult {
        val raw = conn.inputStream.bufferedReader().use { it.readText() }
        if (control?.isCancelled == true) return RoundResult(200, aborted = true, waitedSec = secs(started))
        Log.d("Y30Api", "POST $endpoint -> 200 | resp=${raw.take(400)}")
        val (content, toolCalls, thought) = parseMessage(raw)
        val usage = runCatching { LlmUsage.from(Json.parseToJsonElement(raw).jsonObject) }.getOrNull()
        return RoundResult(200, content = content, toolCalls = toolCalls,
            waitedSec = secs(started), chunks = 1,
            thoughtChars = thought.length, thought = thought, usage = usage)
    }

    private fun readStream(conn: HttpURLConnection, started: Long, control: GenerationHandle?): RoundResult {
        val content = StringBuilder()
        val thought = StringBuilder()
        val oneShot = StringBuilder()
        val ids = mutableMapOf<Int, String>()
        val names = mutableMapOf<Int, String>()
        val args = mutableMapOf<Int, StringBuilder>()
        var chunks = 0
        var thoughtChars = 0
        var sawSse = false
        var usage: LlmUsage? = null
        val backlog = java.util.ArrayDeque<String>()

        fun mergeToolCalls(arr: JsonArray) {
            for (e in arr) {
                val o = e.jsonObject
                val idx = o["index"]?.jsonPrimitive?.contentOrNull?.toIntOrNull() ?: 0
                o["id"]?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { ids[idx] = it }
                val fn = o["function"]?.jsonObject
                fn?.get("name")?.jsonPrimitive?.contentOrNull?.takeIf { it.isNotBlank() }?.let { names[idx] = it }
                fn?.get("arguments")?.jsonPrimitive?.contentOrNull
                    ?.let { args.getOrPut(idx) { StringBuilder() }.append(it) }
            }
        }

        fun feed(t: String): Boolean {
            val payload = t.removePrefix("data:").trim()
            if (payload == "[DONE]") return false
            chunks++
            val root = try {
                Json.parseToJsonElement(payload).jsonObject
            } catch (_: Exception) {
                null
            } ?: return true
            runCatching { LlmUsage.from(root)?.let { usage = it } }
            val d = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return true
            val piece = d["delta"]?.jsonObject ?: d["message"]?.jsonObject
            piece?.let { p ->
                p["content"]?.jsonPrimitive?.contentOrNull?.let { content.append(it) }
                val reasoning = extractReasoning(p)
                if (reasoning.isNotEmpty()) {
                    thought.append(reasoning)
                    thoughtChars += reasoning.length
                }
                p["tool_calls"]?.jsonArray?.let { mergeToolCalls(it) }
            }
            return true
        }

        fun drainBacklog(): Boolean {
            while (!backlog.isEmpty()) {
                if (!feed(backlog.removeFirst())) return false
            }
            return true
        }

        val reader: BufferedReader = InputStreamReader(conn.inputStream, Charsets.UTF_8).buffered()
        reader.use { r ->
            while (true) {
                val line = r.readLine() ?: break
                if (control?.isCancelled == true) {
                    return RoundResult(200, content = content.toString(), aborted = true,
                        waitedSec = secs(started), chunks = chunks,
                        thoughtChars = thoughtChars, thought = thought.toString())
                }
                val t = line.trim()
                if (t.isEmpty() || t.startsWith(":")) continue
                if (!t.startsWith("data:")) { oneShot.append(line).append('\n'); continue }
                sawSse = true
                if (!drainBacklog()) break
                if (control?.isPaused == true) { backlog.addLast(t); continue }
                if (!feed(t)) break
            }
        }
        drainBacklog()

        if (!sawSse && oneShot.isNotBlank()) {
            val (c2, tc2, th2) = parseMessage(oneShot.toString())
            val u2 = runCatching { LlmUsage.from(Json.parseToJsonElement(oneShot.toString()).jsonObject) }.getOrNull()
            return RoundResult(200, content = c2, toolCalls = tc2,
                waitedSec = secs(started), chunks = chunks,
                thoughtChars = th2.length, thought = th2, usage = u2)
        }

        val toolCalls: JsonArray? = if (ids.isEmpty() && names.isEmpty() && args.isEmpty()) null else buildJsonArray {
            for (i in (ids.keys + names.keys + args.keys).toSortedSet()) {
                add(buildJsonObject {
                    put("id", ids[i] ?: "call_$i")
                    put("type", "function")
                    put("function", buildJsonObject {
                        put("name", names[i] ?: "")
                        put("arguments", args[i]?.toString() ?: "{}")
                    })
                })
            }
        }
        return RoundResult(200, content = content.toString(), toolCalls = toolCalls,
            waitedSec = secs(started), chunks = chunks, thoughtChars = thoughtChars,
            thought = thought.toString(), usage = usage)
    }

    private fun parseMessage(raw: String): Triple<String, JsonArray?, String> {
        val msg = try {
            Json.parseToJsonElement(raw).jsonObject["choices"]
                ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
        } catch (_: Exception) {
            null
        } ?: return Triple("", null, "")
        val content = msg["content"]?.let { c ->
            runCatching { c.jsonPrimitive.contentOrNull }.getOrNull()
                ?: runCatching {
                    c.jsonArray.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                }.getOrDefault("")
        } ?: ""
        val thought = extractReasoning(msg)
        return Triple(content, msg["tool_calls"]?.jsonArray, thought)
    }

    private fun secs(started: Long): Int =
        ((System.currentTimeMillis() - started) / 1000).toInt()

    private fun brief(code: Int, raw: String, endpoint: String): String {
        val body = raw.trim()
        return if (body.startsWith("<")) {
            "（$endpoint 返回 $code，内容是网页而非 API 响应，通常该路径被前置网关/WAF 拦截）"
        } else {
            "（$endpoint 返回 $code：${body.take(300)}）"
        }
    }
}

object VisionClient {

    val PROMPT: String
        get() = BuiltinPrompts.text("vision.prompt")

    suspend fun describeImage(context: Context, imagePath: String): Result<String> =
        request(context, imagePath, PROMPT)

    suspend fun inspectImage(context: Context, imagePath: String, question: String): Result<String> {
        val q = question.trim().take(400)
        if (q.isBlank()) return Result.failure(IllegalArgumentException("识别指令不能为空"))
        val prompt = BuiltinPrompts.render("vision.detail_prompt", "question" to q)
            .takeIf { it.isNotBlank() }
            ?: "请只围绕下面这个问题仔细观察图片并如实回答，不超过 200 字：\n$q"
        return request(context, imagePath, prompt)
    }

    private suspend fun request(context: Context, imagePath: String, prompt: String): Result<String> =
        withContext(Dispatchers.IO) {
            val s = ApiConfig.load(context)
            if (!s.visionUsable()) {
                return@withContext Result.failure(IllegalStateException("未配置图片识别模型"))
            }
            val b64 = com.y30.app.data.ImageStore.toJpegBase64(imagePath)
                ?: return@withContext Result.failure(IllegalStateException("图片读取/压缩失败：$imagePath"))

            val payload = buildJsonObject {
                put("model", s.visionModel.trim())
                put("messages", buildJsonArray {
                    add(buildJsonObject {
                        put("role", "user")
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", prompt)
                            })
                            add(buildJsonObject {
                                put("type", "image_url")
                                put("image_url", buildJsonObject {
                                    put("url", "data:image/jpeg;base64,$b64")
                                })
                            })
                        })
                    })
                })
            }

            val endpoint = s.visionBaseUrl.trim()
            val conn = try {
                (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    connectTimeout = Y30Params.int(context, Y30Params.HTTP_CONNECT_TIMEOUT_SEC) * 1000
                    readTimeout = Y30Params.int(context, Y30Params.HTTP_READ_TIMEOUT_SEC) * 1000
                    doOutput = true
                    setRequestProperty("Content-Type", "application/json")
                    setRequestProperty("Authorization", "Bearer ${s.visionApiKey}")
                }
            } catch (e: Exception) {
                return@withContext Result.failure(e)
            }
            try {
                conn.outputStream.use {
                    it.write(Json.encodeToString(JsonObject.serializer(), payload).toByteArray(Charsets.UTF_8))
                }
                val code = conn.responseCode
                if (code !in 200..299) {
                    val raw = conn.errorStream?.bufferedReader()?.use { it.readText() } ?: ""
                    Log.d("Y30Vision", "POST $endpoint -> $code | resp=${raw.take(300)}")
                    return@withContext Result.failure(
                        IllegalStateException("图片识别接口 $endpoint 返回 $code：${raw.take(200)}")
                    )
                }
                val raw = conn.inputStream.bufferedReader().use { it.readText() }
                runCatching { LlmUsage.from(Json.parseToJsonElement(raw).jsonObject) }
                    .getOrNull()?.let { UsageStats.record(context, "VISION", "", it) }
                val text = extractText(raw)
                if (text.isBlank()) Result.failure(IllegalStateException("图片识别返回空内容"))
                else Result.success(text)
            } catch (e: Exception) {
                Result.failure(e)
            } finally {
                conn.disconnect()
            }
        }

    private fun extractText(raw: String): String = try {
        val msg = Json.parseToJsonElement(raw).jsonObject["choices"]
            ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
        val c = msg?.get("content")
        when {
            c == null -> ""
            else -> runCatching { c.jsonPrimitive.contentOrNull }.getOrNull()
                ?: runCatching {
                    c.jsonArray.joinToString("") { it.jsonObject["text"]?.jsonPrimitive?.contentOrNull ?: "" }
                }.getOrDefault("")
        }
    } catch (_: Exception) {
        ""
    }.trim()
}