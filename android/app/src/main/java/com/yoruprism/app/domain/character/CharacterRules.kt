package com.yoruprism.app.domain.character

class CharacterSnapshot {
    private val m = HashMap<String, Float>()

    init {
        for (d in CharacterVariable.all) m[d.name] = d.def
    }

    operator fun get(name: String): Float = m[name] ?: 0f
    operator fun set(name: String, v: Float) {
        val d = CharacterVariable.def(name) ?: return
        m[name] = v.coerceIn(d.min, d.max)
    }

    fun toMap(): Map<String, Float> = m.toMap()
    fun mutableMap(): Map<String, Float> = m.filterKeys { CharacterVariable.byName[it]?.mutable == true }
    fun derivedSet(): Set<String> = m.filterKeys { CharacterVariable.byName[it]?.mutable == false }.keys

    fun serialize(): String = m.entries.joinToString("|") { "${it.key}=${it.value}" }

    fun deserialize(raw: String?) {
        if (raw.isNullOrBlank()) return
        for (part in raw.split('|')) {
            val kv = part.split('=', limit = 2)
            if (kv.size != 2) continue
            val v = kv[1].toFloatOrNull() ?: continue
            if (CharacterVariable.def(kv[0]) != null) this[kv[0]] = v
        }
    }
}

enum class CharacterLabel(val key: String, val label: String) {
    NONE("none", "无"),
    YANDERE_REVERSAL("yandere_reversal", "病娇·好感倒挂"),
    COLD_DETACHMENT("cold_detachment", "冷疏离·信任慢恢复"),
    ANXIOUS_CLING("anxious_cling", "焦虑依恋·恐惧驱动黏着")
}

object CharacterRules {

    fun clamp(name: String, v: Float): Float {
        val d = CharacterVariable.def(name) ?: return v.coerceIn(0f, 100f)
        return v.coerceIn(d.min, d.max)
    }

    private const val TRUST_HIT_STEP = -22f
    private const val TRUST_NEG_STEP = -6f
    private const val TRUST_POS_STEP = 1.6f

    fun scaleDelta(name: String, delta: Float, important: Boolean): Float = when (name) {
        "trust" -> when {
            important && delta < 0f -> TRUST_HIT_STEP
            delta < 0f -> TRUST_NEG_STEP
            else -> TRUST_POS_STEP
        }
        "attachment", "intimacy" -> delta * 0.4f
        "fear_of_target" -> if (delta < 0f) delta * 0.5f else delta * 0.8f
        else -> delta
    }

    fun affinityInhibition(snapshot: CharacterSnapshot): Float {
        val trust = snapshot["trust"]
        val affinity = snapshot["affinity"]
        if (trust < 28f) {
            val gap = (28f - trust) / 10f
            return -(gap.coerceAtMost(6f))
        }
        if (affinity > 0f && trust < 50f) {
            return -((50f - trust) / 10f).coerceAtMost(3f)
        }
        return 0f
    }

    fun labelForcesAffinity(label: CharacterLabel): Float? = when (label) {
        CharacterLabel.YANDERE_REVERSAL -> 70f
        CharacterLabel.COLD_DETACHMENT -> 0f
        CharacterLabel.ANXIOUS_CLING -> 25f
        CharacterLabel.NONE -> null
    }

    fun computeDerived(s: CharacterSnapshot): Map<String, Float> {
        fun n(name: String) = CharacterVariable.normalized(name, s[name])
        val out = HashMap<String, Float>()

        out["respect"] = clamp("respect",
            (n("trust") * 96f * 0.55f + (s["affinity"] - CharacterVariable.def("affinity")!!.min) * 0.35f + 8f)
        )

        out["focus"] = clamp("focus",
            100f - (100f - n("energy") * 100f) * 0.5f - n("sleepiness") * 40f - n("stress") * 30f - n("hunger") * 20f
        )

        val willCond = 100f * (
            0.45f * n("energy") + 0.25f * n("health") +
                0.15f * (1f - n("stress")) + 0.15f * (1f - n("sleepiness"))
            )
        out["willpower"] = clamp("willpower", s["willpower"] * 0.6f + willCond * 0.4f)

        out["cognitive_load"] = clamp("cognitive_load",
            n("stress") * 100f * 0.6f + (s["tension"].coerceAtLeast(0f) / 100f) * 40f + n("sleepiness") * 30f
        )

        out["motivation"] = clamp("motivation",
            (s["affinity"] - CharacterVariable.def("affinity")!!.min) * 0.45f + (s["valence"] + 100f) * 0.35f + n("energy") * 70f * 0.2f
        )

        out["social_battery"] = clamp("social_battery",
            s["social_battery"] * 0.75f - n("stress") * 30f - n("fear_of_target") * 40f - n("attachment") * 10f + 18f
        )

        out["talkativeness"] = clamp("talkativeness",
            n("energy") * 100f * 0.35f + (s["affinity"] - CharacterVariable.def("affinity")!!.min) * 0.25f + n("social_battery") * 55f
        )

        val willForPatience = out["willpower"] ?: s["willpower"]
        out["patience"] = clamp("patience",
            willForPatience * 0.55f - n("stress")*100f*0.35f - n("hunger")*30f - n("sleepiness")*25f + 25f
        )

        return out
    }
}
