package com.y30.app.net

/**
 * 发给模型的对话消息。
 * @param role "user" / "assistant"
 * @param content 纯文本内容
 */
data class LlmChatMessage(
    val role: String,
    val content: String,
    /**
     * 内联图片（data URL，形如 data:image/jpeg;base64,...）。
     * 仅主模型多模态（图片直通）模式下、用户消息使用；为空时按纯文本序列化，
     * 序列化成 content 数组由 ApiClient 负责，调用方只管带上原图。
     */
    val images: List<String> = emptyList()
)

/**
 * 大模型直连客户端接口。
 *
 * 本期只搭骨架、人工 placeholder：UI 里不出现任何 API Key，Key 的录入放在「设置」页。
 * 将来接入真实模型（OpenAI / DeepSeek 兼容）时，实现本接口并在 [Llm.obtain] 里替换即可，
 * ChatViewModel 的调用点不变。
 */
/** 一次回复：正文 + 思考过程（多数模型思考为空串）。 */
data class LlmReply(
    val content: String,
    /** 模型返回的 reasoning_content；不支持思考的模型为空串。 */
    val thought: String = ""
)

interface LlmClient {
    /** 是否已配置可用的模型（本期恒 false，配置后返回 true）。 */
    val isConfigured: Boolean

    /** 发送历史并返回助手回复文本。 */
    suspend fun chat(history: List<LlmChatMessage>): String

    /**
     * 发送历史并同时取回**思考过程**。
     *
     * 默认实现退回 [chat]（thought 为空），所以不需要思考内容的调用方（心跳、电话等）
     * 继续用 [chat] 即可；只有聊天页需要把思考落库、做可展开的思考框。
     *
     * @param control 可选的运行控制柄（停止 / 暂停）。传 null 表示不可中断，
     *   保持所有旧调用点（心跳、记忆、F3 等）零改动。
     */
    suspend fun chatWithThought(
        history: List<LlmChatMessage>,
        control: GenerationHandle? = null,
        /** 归属对话 id：Token 仪表盘按对话分账用；空 = 只记进全局与用途账，不进对话账。 */
        cid: String = ""
    ): LlmReply = LlmReply(chat(history))
}

/** 未配置状态下的占位实现：不联网、不伪造数据，只如实提示状态。 */
class PlaceholderLlmClient : LlmClient {
    override val isConfigured: Boolean = false
    override suspend fun chat(history: List<LlmChatMessage>): String =
        "我还没有接入模型哦。请在“设置”里填写 API Key 后，我们再正式聊天。"
}

/** 模型客户端的持有者，方便后续把真实实现注入进来。 */
object Llm {
    @Volatile
    private var client: LlmClient = PlaceholderLlmClient()

    fun current(): LlmClient = client
    fun set(impl: LlmClient) { client = impl }
}