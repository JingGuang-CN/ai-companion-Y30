package com.y30.app.net

data class LlmChatMessage(
    val role: String,
    val content: String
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
        control: GenerationHandle? = null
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
