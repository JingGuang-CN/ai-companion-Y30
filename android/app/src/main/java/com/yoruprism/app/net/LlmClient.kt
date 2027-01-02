package com.yoruprism.app.net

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

data class LlmReply(
    val content: String,
    val thought: String = ""
)

interface LlmClient {
    val isConfigured: Boolean

    suspend fun chat(history: List<LlmChatMessage>): String

    suspend fun chatWithThought(
        history: List<LlmChatMessage>,
        control: GenerationHandle? = null,
        /** 归属对话 id：Token 仪表盘按对话分账用；空 = 只记进全局与用途账，不进对话账。 */
        cid: String = ""
    ): LlmReply = LlmReply(chat(history))
}

class PlaceholderLlmClient : LlmClient {
    override val isConfigured: Boolean = false
    override suspend fun chat(history: List<LlmChatMessage>): String =
        "我还没有接入模型哦。请在“设置”里填写 API Key 后，我们再正式聊天。"
}

object Llm {
    @Volatile
    private var client: LlmClient = PlaceholderLlmClient()

    fun current(): LlmClient = client
    fun set(impl: LlmClient) { client = impl }
}
