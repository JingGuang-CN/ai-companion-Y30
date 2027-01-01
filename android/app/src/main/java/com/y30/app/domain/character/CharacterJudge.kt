package com.y30.app.domain.character

import android.content.Context
import com.y30.app.data.BuiltinPrompts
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

    /** 饥饿规则段：仅在 hunger 未隐藏时拼进提示词（隐藏时整段不出现，AI 不会知道有这个量）。 */
    private val hungerRule: String get() = BuiltinPrompts.text("l3.hunger_rule")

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
     */
    suspend fun judge(
        ctx: Context,
        transcript: String,
        current: Map<String, Float>,
        hungerHidden: Boolean = true
    ): Verdict? {
        // 隐藏变量（hunger）：不进允许调整清单，也不出现在"当前值"里——AI 完全读不到它。
        // 如果只从清单删掉却仍把它写进 currentSpec，模型仍能从当前值看到 hunger=X，等于没藏。
        val visibleSpec = CharacterVariable.all
            .filter { it.mutable && !(it.hidden && hungerHidden) }
            .joinToString("、") { d ->
                BuiltinPrompts.render(
                    "l3.spec_item",
                    "name" to d.name, "label" to d.label, "min" to d.min, "max" to d.max
                )
            }
        // 当前值只列关键几项（2027-01 精简）：17 个可变变量的 name=value 全塞进来既费 token 又把
        // 模型注意力带偏。非关键变量的增减照常允许，只是不给当前值 —— 越界由引擎钳制兜底。
        // 饥饿未隐藏时额外把 hunger 的当前值带上（隐藏时它不该被模型读到）。
        val valueNames = if (hungerHidden) CharacterVariable.JUDGE_VALUE_NAMES
        else CharacterVariable.JUDGE_VALUE_NAMES + "hunger"
        val currentSpec = valueNames
            .mapNotNull { CharacterVariable.def(it) }
            .joinToString(", ") { d ->
                BuiltinPrompts.render(
                    "l3.current_item",
                    "name" to d.name, "value" to "%.0f".format((current[d.name] ?: 0f))
                )
            }

        val labelSpec = CharacterLabel.entries.joinToString("、") {
            BuiltinPrompts.render("l3.label_item", "name" to it.name, "label" to it.label)
        }

        // 语义档位：光给"loneliness=100"这种数字，模型不知道 100 意味着什么，
        // 于是在用户说"有你就好"时只扣 4 分——它以为那只是"一点点"。
        // 这里把量程含义写清楚，裁决才有正确的"缩放尺"。全文可在内置提示词页改写。
        val scaleNote = BuiltinPrompts.text("l3.scale_note")

        val prompt = BuiltinPrompts.render(
            "l3.prompt",
            "scaleNote" to scaleNote,
            "currentSpec" to currentSpec,
            "visibleSpec" to visibleSpec,
            "labelSpec" to labelSpec,
            "hungerRule" to if (hungerHidden) "" else hungerRule,
            "transcript" to transcript
        )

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