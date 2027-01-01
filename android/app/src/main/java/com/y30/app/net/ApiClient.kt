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

/**
 * API 接入配置。字段均在「设置 → API 配置」里录入。
 */
data class ApiSettings(
    val baseUrl: String = "",
    val apiKey: String = "",
    val model: String = "",
    val enabled: Boolean = false,
    // —— 图片识别（视觉）模型：与主聊天模型**完全独立**，只用来“看图”——
    // 分开配置的原因：主聊天模型不一定支持多模态，而识图往往要用另一个模型/另一条通道。
    val visionBaseUrl: String = "",
    val visionApiKey: String = "",
    val visionModel: String = "",
    val visionEnabled: Boolean = false,
    /** 主模型多模态（图片直通）：开 = 图片直接内联进主请求，关 = 走视觉模型描述代理。 */
    val multimodalEnabled: Boolean = false
) {
    /** 是否足以发起一次真实请求。 */
    fun usable(): Boolean = enabled && baseUrl.isNotBlank() && apiKey.isNotBlank() && model.isNotBlank()

    /** 图片识别是否配置完整（开关打开且地址/Key/模型名都填了）。 */
    fun visionUsable(): Boolean =
        visionEnabled && visionBaseUrl.isNotBlank() && visionApiKey.isNotBlank() && visionModel.isNotBlank()

    /** 图片直通是否生效：多模态开关打开且主配置可用。 */
    fun mainMultimodal(): Boolean = multimodalEnabled && usable()
}

/**
 * 把 API 配置持久化到 SharedPreferences，并据此切换 [Llm] 的真实/占位实现。
 * 应用启动与「设置里保存」时都会调用 [apply]。
 */
object ApiConfig {
    private const val PREFS = "y30_api"

    fun load(context: Context): ApiSettings {
        val p = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        // 按对话覆盖优先；未设置时逐字段回落到全局配置。切换对话后需由
        // ConversationScope.onSwitch 调 apply() 重建 Llm 客户端，新配置才会生效。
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

    /** 依据当前配置决定注入真实实现还是占位实现。 */
    fun apply(context: Context) {
        val s = load(context)
        Log.d("Y30Cfg", "base=${s.baseUrl} model=${s.model} keyLen=${s.apiKey.length}")
        if (s.usable()) {
            // 带上 ToolRunner：让 AI 具备终端 / 安卓命令的“较高权限”调用能力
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

/**
 * 一轮请求的结果。超时判定只看「AI 还活不活」，不看总耗时：
 * - [silent] = 连续 [waitedSec] 秒一个字节都没收到 → 判定「AI 未响应」；
 * - 只要数据还在到达（正文、思考过程、SSE 心跳注释都算），耗时多久都不会被判超时。
 */
private data class RoundResult(
    val code: Int,                        // HTTP 状态码；0 = 连接失败
    val err: String = "",                 // 失败原因 / 非 2xx 响应体
    val content: String = "",             // 文本回复（流式时是分片拼接结果）
    val toolCalls: JsonArray? = null,     // 完整 tool_calls（流式分片已按 index 合并）
    val silent: Boolean = false,          // 是否因长时间零数据被判超时
    val waitedSec: Int = 0,               // 本轮实际耗时（仅用于展示/日志，不参与判定）
    val chunks: Int = 0,                  // 收到的数据块数（>0 即证明 AI 存活）
    val aborted: Boolean = false,         // 用户点了停止：连接已被断开，本轮结果作废
    val thoughtChars: Int = 0,            // 思考内容字数（只算存活，不写进对话正文）
    // 思考内容原文：思考模式的模型（如 DeepSeek 思考模式）要求把它在后续轮次**原样回传**，
    // 否则带 tool_calls 的那条 assistant 消息会因缺字段被服务端拒绝（HTTP 400）。
    // 它只回传给模型、不进对话正文、不展示给用户。
    val thought: String = "",
    // 服务端返回的 token 计量（usage 对象）；流式时来自最后一个 chunk，
    // 部分/全部失败或服务端不回 usage 时为 null。仪表盘按它记账。
    val usage: LlmUsage? = null
)

/**
 * OpenAI 兼容接口的直连实现（DeepSeek / OpenAI / 各类中转均适用）。
 * 不使用三方 HTTP 库，仅用 HttpURLConnection，避免新增依赖。
 *
 * 超时策略（重要）：
 * - **不设总时长上限**。每一轮请求各自独立计时，轮次之间不累加——AI 还在干活就让它干完。
 * - 默认开启流式（`stream:true`），于是「还没有内容」与「AI 已经死了」可以区分开：
 *   只要还在持续收到数据就判定 AI 存活，永不超时；只有连续静默超过
 *   「单轮静默上限」才判「AI 未响应」。个别中转不支持流式时会自动回退到非流式。
 * - 终端命令的耗时由 ToolRunner 自己的「单条命令执行超时」管，与本层无关。
 *
 * 支持 function calling（工具调用）：当传入 [toolRunner] 时，请求会携带 `tools`，
 * 若模型返回 `tool_calls`，会逐条执行并把结果以 `role=tool` 回填，再继续向模型要一轮，
 * 直到模型给出纯文本回复或无更多工具调用为止。
 *
 * @param endpoint 用户填写的**完整**接口地址，原样使用，不做任何路径拼接/补全。
 * @param appContext 用于读取「设置 → 参数调整」里的用户自定义数值（轮次 / 超时 / 字数 / 随机度等）。
 * @param toolRunner 可空；非空时启用工具调用并把安卓系统提示词注入会话。
 */
class OpenAiCompatLlmClient(
    private val endpoint: String,
    private val apiKey: String,
    private val model: String,
    private val appContext: Context,
    private val toolRunner: com.y30.app.tools.ToolRunner? = null
) : LlmClient {

    override val isConfigured: Boolean = true

    private companion object {
        /**
         * 历史 assistant 消息缺 `reasoning_content` 时补上的占位串。
         *
         * 为什么必须补：DeepSeek 官方 thinking_mode 文档写明 —— **请求带 `tools` 参数时，
         * 前几轮的 `reasoning_content` 必须原样回传**，缺失直接 400
         * （「The `reasoning_content` in the thinking mode must be passed back to the API.」）。
         * 本应用**永远带 tools**（ToolRunner 常驻），而推理内容只存在于单次请求内，
         * 落库时只存了 role+content，所以历史里的 assistant 消息天然没有这个字段 —— 这正是
         * 「15 分钟无消息 → 高潮期主动发消息」时反复报 400 的原因。
         *
         * 这里补的是**明确的占位标记**，不是伪造推理：真实的思考内容早已不在，无法重建。
         * 用固定串而非随机串，是为了让请求前缀字节稳定，不破坏服务端 KV 缓存命中。
         */
        // 固定串而非随机串，是为了让请求前缀字节稳定，不破坏服务端 KV 缓存命中。
        // 可在「设置 → 提示词 → 内置提示词 → 其它」改写；改动会影响缓存命中率。
        val REASONING_PLACEHOLDER: String
            get() = BuiltinPrompts.text("api.reasoning_placeholder")

        /**
         * 从 delta / message 对象里抽取思考文本。
         *
         * 字段名不统一：DeepSeek 用 `reasoning_content`，OpenRouter 等网关用 `reasoning`，
         * 少数还会用 `reasoning_details[].text`。旧实现只认 `reasoning_content`，
         * 换一家中转就整段思考丢失（chat 页没有思考框）。
         */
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
        // 可变消息序列：system + 历史 + 工具调用/回填，随轮次逐步追加
        //
        // 只保留**一条** system：toolRunner 的工具说明与调用方带的 chat system（语音说明 + 用户
        // 提示词）拼成同一条。旧实现是 msgs = [工具system, 聊天system, ...] 两条并列 —— 有的
        // 服务端只认第一条 system，聊天 system 会被整段丢掉；合并后既避免这个问题，也让前缀
        // 更稳定（两边都是静态文本，不会每轮改写）。
        // 注意：这个拼接顺序（工具 system 在前、聊天 system 在后）必须长期固定，顺序一变就是
        // 全量前缀缓存失效。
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
            // 图片直通：带图消息序列化成 content 数组（文本 + image_url 列表）；
            // 纯文本消息保持原样——一字不变，前缀缓存才不会白白失效。
            msgs.add(if (m.images.isEmpty()) buildJsonObject {
                put("role", m.role)
                put("content", m.content)
                // 带 tools 时，历史里每条 assistant 消息都必须带 reasoning_content，否则 400。
                // 真实推理内容没有留存（只存了 role+content），故补占位串 —— 理由见 REASONING_PLACEHOLDER。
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
        // 累积本轮链路上所有轮次的思考内容（工具调用会多轮，全部拼起来才是完整思路）
        val thoughtBuf = StringBuilder()
        // 上限均来自「设置 → 参数调整」，默认值与改造前一致（6 轮 / 0.7 / 不限制输出长度）
        val maxRounds = Y30Params.int(appContext, Y30Params.TOOL_ROUNDS)
        val maxTokens = Y30Params.int(appContext, Y30Params.MODEL_MAX_TOKENS)
        val temperature = Y30Params.float(appContext, Y30Params.TEMPERATURE)
        val stream = Y30Params.bool(appContext, Y30Params.STREAM_MODE)
        val idleSec = Y30Params.int(appContext, Y30Params.HTTP_READ_TIMEOUT_SEC)
        while (round < maxRounds) {
            // 停止优先于一切：轮次边界先复查，避免「停了还发起下一轮请求」。
            if (control?.isCancelled == true) return@withContext LlmReply("")
            // 暂停：停在轮次边界，不阻塞 SSE 读循环（那里改成缓冲，防止 socket 静默超时）。
            control?.awaitResume()
            if (control?.isCancelled == true) return@withContext LlmReply("")
            round++
            val body = buildJsonObject {
                put("model", model)
                put("temperature", temperature.toDouble())
                if (maxTokens > 0) put("max_tokens", maxTokens)
                // 思考强度：字段名与取值各家略有差异，这里发 DeepSeek 的 thinking 对象；
                // 不支持它的模型会忽略未知字段（个别会 400，此时把参数调回 0 即可）。
                // -1 = 关闭；0 = 不发送（用服务端默认），避免给不支持的模型平白塞字段。
                val thinkLevel = Y30Params.int(appContext, Y30Params.THINKING_LEVEL)
                when {
                    thinkLevel < 0 -> put("thinking", buildJsonObject { put("type", "disabled") })
                    thinkLevel > 0 -> put("thinking", buildJsonObject {
                        put("type", "enabled")
                        // DeepSeek V3.2 用 budget_tokens 表达"想多久"；标准 1 档给中等预算
                        put("budget_tokens", if (thinkLevel >= 2) 8192 else 2048)
                    })
                    else -> { /* 0 = 模型默认，不发字段 */ }
                }
                put("messages", buildJsonArray { msgs.forEach { msg -> add(msg) } })
                toolRunner?.let {
                    put("tools", buildJsonArray { it.functionSchemas().forEach { schema -> add(schema) } })
                    put("tool_choice", "auto")
                }
            }

            val r = requestRound(body, stream, idleSec, control)
            // 先累积本轮思考，再做任何提前返回：否则前面轮次（工具调用）的思考会因
            // 后面某一轮失败/超时一起蒸发（落库时 thought=null，气泡上没有思考框）。
            if (r.thought.isNotBlank()) {
                if (thoughtBuf.isNotEmpty()) thoughtBuf.append("\n\n")
                thoughtBuf.append(r.thought.trim())
            }
            // ⓪ 用户停止：连接已断开，半截结果一律作废，不落库、不执行工具。
            if (r.aborted) return@withContext LlmReply("", thoughtBuf.toString())
            // ① 长时间零数据 → 判定 AI 未响应（注意：判定依据是“静默”，不是“总耗时”）
            if (r.silent) {
                DebugLogger.log(
                    DebugLevel.ERROR, "Api",
                    "第 ${round} 轮：连续 ${r.waitedSec}s 未收到任何数据，判定 AI 未响应"
                )
                return@withContext LlmReply("（第 $round 轮连续 ${r.waitedSec} 秒没有收到 AI 的任何数据，判定为「AI 未响应」，已停止。" +
                    "若模型在长时间思考或网络较慢，可到 设置 → 参数调整 调大「单轮静默上限」）",
                    thought = thoughtBuf.toString())
            }
            // ② 连不上 / 非 2xx：都跟“耗时”无关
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

            // Token 记账：每轮请求独立一次（工具循环会产生多轮，逐轮都算真实消耗）。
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
                // 停止后绝不执行工具：这是旧版「停了还在跑命令」的第二个漏口。
                if (control?.isCancelled == true) return@withContext LlmReply("", thoughtBuf.toString())
                control?.awaitResume()
                if (control?.isCancelled == true) return@withContext LlmReply("", thoughtBuf.toString())
                // 回填 assistant 原始消息（含 tool_calls），再逐条执行
                msgs.add(buildJsonObject {
                    put("role", "assistant")
                    // 思考模式必须把本轮 reasoning_content 原样回传，否则下一轮会被服务端以
                    // 400「The reasoning_content in the thinking mode must be passed back to the API」拒绝。
                    // 本轮确实没有思考内容时也要带上字段（服务端校验的是字段存在），故回落占位串。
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
                    // 图片直通：view_image 调取的原图以 user 消息附在工具结果之后。
                    // OpenAI 兼容协议的 tool 结果只支持纯文本，图片塞 tool role 是各家参差的
                    // 灰色地带；追加 user 消息是合法排列，多模态端点都认。图片在请求尾部，
                    // 不碰前缀，缓存不受影响。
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
                // 工具结果已回填，不 return，让 while 再要一轮（新一轮重新计时，不累计）
            } else {
                // 无工具调用 → 直接取纯文本作答，并带上思考过程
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

    // ==================== 单轮请求 ====================

    /**
     * 发一轮请求并读回结果。
     * [idleSec] 只作为 **socket 静默上限**（两次读到数据之间的最长等待），
     * 不是整轮的总时长——这样 AI 只要还在输出就不会被掐断。
     */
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
            // usage 附在最后一个 chunk（该 chunk 无 choices）；中转不认这个字段时可关。
            if (Y30Params.bool(appContext, Y30Params.STREAM_USAGE)) {
                put("stream_options", buildJsonObject { put("include_usage", true) })
            }
        } else body

        val conn: HttpURLConnection = try {
            (URL(endpoint).openConnection() as HttpURLConnection).apply {
                requestMethod = "POST"
                // 连接超时只作用于“连上”这一步；静默上限见下面注释
                connectTimeout = Y30Params.int(appContext, Y30Params.HTTP_CONNECT_TIMEOUT_SEC) * 1000
                readTimeout = idleSec * 1000   // 每两次读之间的最长等待 = 静默上限
                doOutput = true
                setRequestProperty("Content-Type", "application/json")
                setRequestProperty("Accept", if (stream) "text/event-stream" else "application/json")
                setRequestProperty("Authorization", "Bearer $apiKey")
            }
        } catch (e: Exception) {
            return RoundResult(0, e.message ?: e.javaClass.simpleName)
        }

        // 登记当前连接：停止时能直接 disconnect()，让阻塞中的 readLine() 立刻退出。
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
            // 断开连接会抛异常，这不是「AI 未响应」，而是用户主动停止。
            if (control?.isCancelled == true) return RoundResult(200, aborted = true, waitedSec = secs(started))
            // 静默超时：这些秒内一个字节都没到 → 判定 AI 未响应
            return RoundResult(200, silent = true, waitedSec = secs(started).let { if (it < idleSec) idleSec else it })
        } catch (e: Exception) {
            if (control?.isCancelled == true) return RoundResult(200, aborted = true, waitedSec = secs(started))
            return RoundResult(0, e.message ?: e.javaClass.simpleName, waitedSec = secs(started))
        } finally {
            control?.unbind()
            conn.disconnect()
        }
    }

    /** 非流式：整段读回来一次解析。此时“AI 在思考”表现为长时间零数据，只能靠静默上限兜底。 */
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

    /**
     * 流式（SSE）：逐块读、逐块判存活。
     * - `data:` 行按 delta 拼接文本与 tool_calls（分片按 index 合并）；
     * - `reasoning_content`（思考过程）既计数（判存活），也保留原文（思考模式要求下一轮原样回传）；
     * - 若服务端无视 `stream` 直接回一整段 JSON，则收集后按非流式解析。
     */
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
        // usage 计量：标准流式下附在最后一个 chunk（该 chunk 没有 choices，旧实现会跳过它）
        var usage: LlmUsage? = null
        // 暂停期间**继续读** socket（不读会被 readTimeout 误判为「AI 未响应」），
        // 但把 data: 行缓存起来、暂不解析；恢复后按原顺序回放，不丢字、不提前执行工具。
        val backlog = java.util.ArrayDeque<String>()

        /** 把 tool_calls 分片按 index 合并成完整的调用。 */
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

        /** 解析一行 data:；返回 false 表示读到 [DONE]，应结束。 */
        fun feed(t: String): Boolean {
            val payload = t.removePrefix("data:").trim()
            if (payload == "[DONE]") return false
            chunks++
            val root = try {
                Json.parseToJsonElement(payload).jsonObject
            } catch (_: Exception) {
                null
            } ?: return true
            // usage chunk（无 choices，只有 usage 对象）——先记账再取 choices
            runCatching { LlmUsage.from(root)?.let { usage = it } }
            val d = root["choices"]?.jsonArray?.firstOrNull()?.jsonObject ?: return true
            // 标准流式：delta；少数服务端回 message，一并兼容
            val piece = d["delta"]?.jsonObject ?: d["message"]?.jsonObject
            piece?.let { p ->
                p["content"]?.jsonPrimitive?.contentOrNull?.let { content.append(it) }
                // 思考内容：既要计数（判存活），也要留原文（思考模式要求下一轮回传）
                val reasoning = extractReasoning(p)
                if (reasoning.isNotEmpty()) {
                    thought.append(reasoning)
                    thoughtChars += reasoning.length
                }
                p["tool_calls"]?.jsonArray?.let { mergeToolCalls(it) }
            }
            return true
        }

        /** 恢复后把暂停期间积压的行按原顺序补解析。 */
        fun drainBacklog(): Boolean {
            while (!backlog.isEmpty()) {
                if (!feed(backlog.removeFirst())) return false
            }
            return true
        }

        val reader: BufferedReader = InputStreamReader(conn.inputStream, Charsets.UTF_8).buffered()
        reader.use { r ->
            while (true) {
                // 超时会抛 SocketTimeoutException，由 requestRound 捕获并判为静默
                val line = r.readLine() ?: break
                if (control?.isCancelled == true) {
                    return RoundResult(200, content = content.toString(), aborted = true,
                        waitedSec = secs(started), chunks = chunks,
                        thoughtChars = thoughtChars, thought = thought.toString())
                }
                val t = line.trim()
                if (t.isEmpty() || t.startsWith(":")) continue      // 空行 / SSE 心跳注释（也算存活）
                if (!t.startsWith("data:")) { oneShot.append(line).append('\n'); continue }
                sawSse = true
                if (!drainBacklog()) break
                if (control?.isPaused == true) { backlog.addLast(t); continue }
                if (!feed(t)) break
            }
        }
        // 一直暂停到流结束：积压内容也要补回来，避免丢字。
        drainBacklog()

        // 服务端忽略了 stream：整段 JSON 当一次性响应处理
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

    /** 解析非流式响应体，取出 [文本回复, tool_calls, 思考内容原文]。 */
    private fun parseMessage(raw: String): Triple<String, JsonArray?, String> {
        val msg = try {
            Json.parseToJsonElement(raw).jsonObject["choices"]
                ?.jsonArray?.firstOrNull()?.jsonObject?.get("message")?.jsonObject
        } catch (_: Exception) {
            null
        } ?: return Triple("", null, "")
        val content = msg["content"]?.let { c ->
            // 极少数网关会把 content 返回成 content 分片数组，这里把其中的文本部分拼起来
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

    /** 把失败响应压成一句可读的话：网关拦截页（HTML）不原样丢进对话里。 */
    private fun brief(code: Int, raw: String, endpoint: String): String {
        val body = raw.trim()
        return if (body.startsWith("<")) {
            "（$endpoint 返回 $code，内容是网页而非 API 响应，通常该路径被前置网关/WAF 拦截）"
        } else {
            "（$endpoint 返回 $code：${body.take(300)}）"
        }
    }
}

/**
 * 图片识别（视觉）客户端。
 *
 * 与主聊天模型**完全独立**：地址 / Key / 模型名都在「设置 → API 配置 → 图片识别模型」里单独填写。
 *
 * 为什么单独一个客户端：主聊天模型不一定支持看图；即便支持，识图往往要换更便宜的模型或另一条通道。
 *
 * 现在有两种用法：
 * - [describeImage]：发送时的「首看」，固定提示词，取回 ≤100 字速览，作为图片索引；
 * - [inspectImage]：主 AI 之后自己写好识别指令，带着**原图**定向复查细节，可以反复调用。
 *
 * 两条路都发送真实 JPEG，区别在于提示词。原图一直留在本地，主模型读到的是文字结论，
 * 因此「AI 看多次」不会把图片反复塞进聊天上下文。
 */
object VisionClient {

    /** 首看提示词：不与主模型提示词混用。可在「设置 → 提示词 → 内置提示词 → 主聊天」改写。 */
    val PROMPT: String
        get() = BuiltinPrompts.text("vision.prompt")

    /** 发送时的首看：固定提示词，≤100 字速览。 */
    suspend fun describeImage(context: Context, imagePath: String): Result<String> =
        request(context, imagePath, PROMPT)

    /**
     * 定向复查：提示词由**主 AI 自己写**（[question]），视觉模型只围绕这个问题观察原图。
     *
     * 这正是「100 字速览没覆盖用户真实意图」时的解法：主 AI 根据用户的话判断要看什么，
     * 再把它写成具体指令，例如「逐字抄出右下角发票编号」「只看菜单区域报出所有价格」。
     */
    suspend fun inspectImage(context: Context, imagePath: String, question: String): Result<String> {
        val q = question.trim().take(400)
        if (q.isBlank()) return Result.failure(IllegalArgumentException("识别指令不能为空"))
        val prompt = BuiltinPrompts.render("vision.detail_prompt", "question" to q)
            .takeIf { it.isNotBlank() }
            ?: "请只围绕下面这个问题仔细观察图片并如实回答，不超过 200 字：\n$q"
        return request(context, imagePath, prompt)
    }

    /** 共用的一次多模态请求：本地图片 base64 + 任意提示词。 */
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

    /** 从响应体里取 choices[0].message.content 的文本；content 为分片数组时拼接 text 部分。 */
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