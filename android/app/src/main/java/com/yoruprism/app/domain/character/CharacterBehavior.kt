package com.yoruprism.app.domain.character

import com.yoruprism.app.data.BuiltinPrompts
import kotlin.math.roundToInt

object CharacterBehavior {

    private val allowScope = ThreadLocal<Set<String>?>()

    private fun t(key: String): String {
        val allow = allowScope.get()
        return if (allow != null && key !in allow) "" else BuiltinPrompts.text(key)
    }

    private fun r(key: String, vararg v: Pair<String, Any?>): String {
        val allow = allowScope.get()
        return if (allow != null && key !in allow) "" else BuiltinPrompts.render(key, *v)
    }

    data class BehaviorProfile(
        val liveliness: Float,
        val moodTone: Float,
        val closeness: Float,
        val avoidance: Float,
        val initiative: Float,
        val fatigue: Float
    ) {
        fun oneLine(): String =
            "活力%.2f 情绪%+.2f 亲昵%.2f 回避%+.2f 主动%.2f 疲惫%.2f".format(
                liveliness, moodTone, closeness, avoidance, initiative, fatigue
            )
    }

    private fun n(m: Map<String, Float>, name: String): Float =
        CharacterVariable.normalized(name, m[name] ?: 0f)

    fun compute(m: Map<String, Float>): BehaviorProfile {
        val liveliness = 0.35f * n(m, "energy") + 0.35f * n(m, "talkativeness") + 0.30f * n(m, "motivation")
        val moodTone =
            n(m, "valence") * 0.50f +
                n(m, "anger") * -0.30f +
                n(m, "affection") * 0.40f +
                n(m, "tension") * -0.25f +
                (1f - n(m, "patience")) * -0.18f
        val closeness = 0.60f * n(m, "intimacy") + 0.40f * n(m, "affinity")
        val avoidance = n(m, "fear_of_target") - n(m, "respect")
        val initiative =
            0.30f * n(m, "affinity") +
                0.20f * n(m, "attachment") +
                0.20f * n(m, "loneliness") +
                0.15f * n(m, "social_battery") +
                0.15f * (1f - n(m, "fear_of_target"))
        val fatigue =
            0.55f * (1f - n(m, "energy")) + 0.20f * n(m, "sleepiness") + 0.25f * n(m, "cognitive_load")
        return BehaviorProfile(
            liveliness = liveliness.coerceIn(0f, 1f),
            moodTone = moodTone.coerceIn(-1f, 1f),
            closeness = closeness.coerceIn(0f, 1f),
            avoidance = avoidance.coerceIn(-1f, 1f),
            initiative = initiative.coerceIn(0f, 1f),
            fatigue = fatigue.coerceIn(0f, 1f)
        )
    }

    fun describe(
        m: Map<String, Float>,
        hungerHidden: Boolean = true,
        allow: Set<String>? = null,
        asleep: Boolean = false
    ): String {
        val prev = allowScope.get()
        allowScope.set(allow)
        return try {
            val fact = factualState(m, hungerHidden, asleep)
            val style = stylistic(m)
            listOf(fact, style).filter { it.isNotBlank() }.joinToString("\n\n")
        } finally {
            allowScope.set(prev)
        }
    }

    fun factualState(m: Map<String, Float>, hungerHidden: Boolean = true, asleep: Boolean = false): String {
        fun v(name: String): Float = CharacterVariable.def(name)?.let { d ->
            (m[name] ?: d.def).coerceIn(d.min, d.max)
        } ?: 0f
        fun n01(name: String): Float = (v(name) / 100f).coerceIn(0f, 1f)

        fun hungerText(x: Float) = when {
            x >= 0.85f -> t("behavior.hunger.p3")
            x >= 0.60f -> t("behavior.hunger.p2")
            x >= 0.30f -> t("behavior.hunger.p1")
            else -> t("behavior.hunger.p0")
        }
        fun sleepyText(x: Float) = when {
            x >= 0.85f -> t("behavior.sleepiness.p3")
            x >= 0.60f -> t("behavior.sleepiness.p2")
            x >= 0.30f -> t("behavior.sleepiness.p1")
            else -> t("behavior.sleepiness.p0")
        }
        fun tiredText(x: Float) = when {
            x >= 0.85f -> t("behavior.fatigue.p3")
            x >= 0.60f -> t("behavior.fatigue.p2")
            x >= 0.30f -> t("behavior.fatigue.p1")
            else -> t("behavior.fatigue.p0")
        }
        val lon = v("loneliness")
        val lonText = when {
            lon >= 85f -> t("behavior.loneliness.p5")
            lon >= 60f -> t("behavior.loneliness.p4")
            lon >= 30f -> t("behavior.loneliness.p3")
            lon >= 10f -> t("behavior.loneliness.p2")
            lon > -10f -> t("behavior.loneliness.p1")
            else -> t("behavior.loneliness.p0")
        }

        val lines = mutableListOf<String>()
        if (!hungerHidden) {
            lines += r("behavior.line.hunger", "v" to v("hunger").roundToInt()) + hungerText(n01("hunger"))
        }
        if (asleep) {
            lines += t("behavior.sleep.asleep")
        } else {
            lines += r("behavior.line.sleepiness", "v" to v("sleepiness").roundToInt()) + sleepyText(n01("sleepiness"))
            lines += r("behavior.line.fatigue", "v" to (100f - n01("energy") * 100f).roundToInt()) + tiredText(1f - n01("energy"))
        }
        lines += r("behavior.line.loneliness", "v" to lon.roundToInt()) + lonText

        return buildString {
            append(t("behavior.header")).append('\n')
            lines.filter { it.isNotBlank() }.forEach { append("· ").append(it).append('\n') }
            append(
                r(
                    "behavior.footer",
                    "hungerWord" to if (CharacterVariable.def("hunger")?.hidden != true) "饿不饿 / " else ""
                )
            )
        }
    }

    fun stylistic(m: Map<String, Float>): String {
        val bp = compute(m)

        val toneText = when {
            bp.moodTone >= 0.45f -> t("behavior.tone.p4")
            bp.moodTone >= 0.15f -> t("behavior.tone.p3")
            bp.moodTone > -0.15f -> t("behavior.tone.p2")
            bp.moodTone > -0.45f -> t("behavior.tone.p1")
            else -> t("behavior.tone.p0")
        }
        val closenessText = when {
            bp.closeness >= 0.55f -> t("behavior.style_closeness.p2")
            bp.closeness >= 0.30f -> t("behavior.style_closeness.p1")
            else -> t("behavior.style_closeness.p0")
        }
        val approachText = when {
            bp.avoidance >= 0.20f -> t("behavior.approach.p2")
            bp.avoidance <= -0.20f -> t("behavior.approach.p1")
            else -> t("behavior.approach.p0")
        }
        val lengthText = when {
            bp.liveliness >= 0.60f -> t("behavior.length.p2")
            bp.liveliness >= 0.40f -> t("behavior.length.p1")
            else -> t("behavior.length.p0")
        }
        val proactiveText = when {
            bp.initiative >= 0.60f -> t("behavior.proactive.p2")
            bp.initiative >= 0.40f -> t("behavior.proactive.p1")
            else -> t("behavior.proactive.p0")
        }
        val fatigueText = if (bp.fatigue >= 0.55f) t("behavior.fatigue_text") else ""

        return r(
            "behavior.stylistic_template",
            "tone" to toneText,
            "length" to lengthText.replace("回复", ""),
            "closeness" to closenessText,
            "approach" to approachText,
            "proactive" to proactiveText,
            "fatigue" to fatigueText
        )
    }

    fun pct(v: Float): String = "${(v * 100).roundToInt()}%"
}
