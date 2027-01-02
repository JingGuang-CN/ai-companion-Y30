package com.yoruprism.app.domain.character

import android.content.Context
import com.yoruprism.app.data.BuiltinPrompts
import com.yoruprism.app.net.LlmChatMessage
import com.yoruprism.app.net.PlainLlm
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.jsonArray

object CharacterJudge {

    private val json = Json { ignoreUnknownKeys = true }

    private val hungerRule: String get() = BuiltinPrompts.text("l3.hunger_rule")

    data class Verdict(
        val delta: Map<String, Float>,
        val important: Boolean,
        val label: CharacterLabel,
        val ate: Boolean = false,
        val reason: String
    )

    suspend fun judge(
        ctx: Context,
        transcript: String,
        current: Map<String, Float>,
        hungerHidden: Boolean = true
    ): Verdict? {
        val visibleSpec = CharacterVariable.all
            .filter { it.mutable && !(it.hidden && hungerHidden) }
            .joinToString("、") { d ->
                BuiltinPrompts.render(
                    "l3.spec_item",
                    "name" to d.name, "label" to d.label, "min" to d.min, "max" to d.max
                )
            }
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

        val reply = PlainLlm.chat(
            ctx,
            listOf(LlmChatMessage("user", prompt)),
            maxTokens = 600,
            temperature = 0.0,
            tag = "L3",
            usage = com.yoruprism.app.net.AuxModelConfig.L3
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
