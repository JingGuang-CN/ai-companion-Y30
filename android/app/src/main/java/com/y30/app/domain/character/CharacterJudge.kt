package com.y30.app.domain.character

import android.content.Context
import com.y30.app.prompt.PromptComposer
import com.y30.app.net.LlmChatMessage
import com.y30.app.net.PlainLlm
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray

/**
 * L3 通道：在一次主回复（L1/L2）落库后，再调用一次 LLM，让它"看完上一轮对话"裁决出本轮
 * 变量的增减值 + 是否触发病娇例外标签。参照 [com.y30.app.memory.MemorySummarizer] 的二次调用范式。
 *
 * 安全边界：LLM 只能对"可变变量"提交增量；派生变量与范围钳制/基线折算/标签覆盖全部由
 * [CharacterStateEngine.applyDelta] 在 L3 输出之后强制执行，LLM 无法直接设值。
 */
object CharacterJudge {

    private val json = Json { ignoreUnknownKeys = true }

    /** L3 产出。delta 为"变量名→增量"；供引擎落库。 */
    data class Verdict(
        val delta: Map<String, Float>,
        val important: Boolean,
        val label: CharacterLabel,
        /** 本轮是否发生了「真的吃了东西」（决定饥饿是否大幅下降，见 CharacterRules）。 */
        val ate: Boolean = false,
        val reason: String
    )

    /**
     * 让 LLM 基于最近的用户消息 + AI 回复 + 当前变量，产出一次增量裁决。
     * 失败返回 null（调用方静默跳过，不伪造数据）。
     *
     * 提示词本身由 [com.y30.app.prompt.PromptComposer.l3Prompt] 统一组装：
     * 隐藏变量（hunger）在 hungerHidden 时既不进允许调整清单、也不进当前值。
     */
    suspend fun judge(
        ctx: Context,
        transcript: String,
        current: Map<String, Float>,
        hungerHidden: Boolean = true
    ): Verdict? {
        val prompt = PromptComposer.l3Prompt(transcript, current, hungerHidden)

        // 走轻量通道：L3 裁决是短判定任务，不需要 tools / thinking，也不该带聊天 system；
        // 此前走 Llm.current()（常驻 30 个工具 schema + 聊天 system）既慢又放大未命中缓存 token。
        val reply = PlainLlm.chat(
            ctx,
            listOf(LlmChatMessage("user", prompt)),
            maxTokens = 600,
            temperature = 0.0,
            tag = "L3",
            usage = com.y30.app.net.AuxModelConfig.L3
        ) ?: return null

        return parse(reply)
    }

    private fun parse(reply: String): Verdict? {
        val cleaned = reply
            .let { it.substringAfter('{', "{") }
            .let { "{" + it.substringBeforeLast('}'.toString(), "}") + "}" }
        return runCatching {
            val o = json.parseToJsonElement(cleaned).jsonObject
            val delta = o["delta"]?.jsonObject ?: json.parseToJsonElement("{}").jsonObject
            val deltas = HashMap<String, Float>()
            for ((k, v) in delta) {
                val dv = v.jsonPrimitive.contentOrNull?.toFloatOrNull() ?: continue
                if (CharacterVariable.def(k)?.mutable == true) deltas[k] = dv
            }
            val important = o["important"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            val ate = o["ate"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull() ?: false
            val label = o["label"]?.jsonPrimitive?.contentOrNull
                ?.let { CharacterLabel.entries.firstOrNull { l -> l.name == it } } ?: CharacterLabel.NONE
            val reason = o["reason"]?.jsonPrimitive?.contentOrNull?.trim() ?: ""
            Verdict(deltas, important, label, ate, reason)
        }.getOrNull()
    }
}