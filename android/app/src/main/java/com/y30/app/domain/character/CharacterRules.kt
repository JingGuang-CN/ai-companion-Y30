package com.y30.app.domain.character

/**
 * 一次"变量快照"的数值容器。key = 变量名（见 [CharacterVariable.all]）。
 * 用可变 Map 便于引擎在内存中演化，落库时序列化为字符串。
 */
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

    /** 序列化：name=v|name=v ...（可含负号、小数）。 */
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

/**
 * 病娇例外标签（柔性覆盖）：
 * 命中时暂停/反向覆盖对应的基线联动。默认全关，由 LLM 在 L3 里按剧情逻辑激活。
 * 典型：`tsudere_reversal` —— "信任低 → 好感低" 这条硬约束被覆盖，改为信任很低但好感锁定高位。
 */
enum class CharacterLabel(val key: String, val label: String) {
    NONE("none", "无"),
    YANDERE_REVERSAL("yandere_reversal", "病娇·好感倒挂"),
    COLD_DETACHMENT("cold_detachment", "冷疏离·信任慢恢复"),
    ANXIOUS_CLING("anxious_cling", "焦虑依恋·恐惧驱动黏着")
}

/**
 * 变量计算"法则"层（纯函数）。
 * - 派生：把可变变量算成 8 个派生变量，AI 不直接碰。
 * - 基线：把 L3 的原始增减值折算成最终落库的增减（范围钳制、信任/依赖等特殊约束）。
 * - 标签覆盖：命中病娇类标签时改写某条基线。
 */
object CharacterRules {

    fun clamp(name: String, v: Float): Float {
        val d = CharacterVariable.def(name) ?: return v.coerceIn(0f, 100f)
        return v.coerceIn(d.min, d.max)
    }

    /** 信任步进：伤害/背叛类 = 急跌；普通负事件 = 缓跌；正向 = 极慢恢复。恢复率差是信任"最脆慢变量"的关键。 */
    private const val TRUST_HIT_STEP = -22f
    private const val TRUST_NEG_STEP = -6f
    private const val TRUST_POS_STEP = 1.6f

    /**
     * 折算单变量增量。返回该变量本次实际生效的增减（已按基线约束）。
     * @param important 本增量是否属于"伤害/背叛类"重大负事件。
     */
    fun scaleDelta(name: String, delta: Float, important: Boolean): Float = when (name) {
        // 信任：特殊步进
        "trust" -> when {
            important && delta < 0f -> TRUST_HIT_STEP
            delta < 0f -> TRUST_NEG_STEP
            else -> TRUST_POS_STEP
        }
        // 依恋/病娇：慢变量，压缩步进
        "attachment", "intimacy" -> delta * 0.4f
        "fear_of_target" -> if (delta < 0f) delta * 0.5f else delta * 0.8f
        // 其余自然变量：原样（范围在 apply 时钳制）
        else -> delta
    }

    /**
     * 基线联动：常规关系"信任低 → 间接拖低好感"。病娇标签激活时本跳被"膜"覆盖（不做减法）。
     * 这里仅返回「该被抑制的好感减量」，实际由引擎在 [CharacterLabel.YANDERE_REVERSAL] 激活时忽略。
     */
    fun affinityInhibition(snapshot: CharacterSnapshot): Float {
        val trust = snapshot["trust"]
        val affinity = snapshot["affinity"]
        // 信任 < 28 时，好感每低于信任 10 分，额外拖累 2 分（封顶 -12）。建立"低信任压抑好感"的常规感。
        if (trust < 28f) {
            val gap = (28f - trust) / 10f
            return -(gap.coerceAtMost(6f)) // 最大 -6
        }
        // 信任中等偏低但好感仍为正时，轻微往回拉，避免"好感热、信任冷"长期脱离常识。
        if (affinity > 0f && trust < 50f) {
            return -((50f - trust) / 10f).coerceAtMost(3f) // 往负方向微拉，最多 -3
        }
        return 0f
    }

    /** 当标签激活时，把某条基线锁/改成给定值：返回"是否对 affinity 采取倒挂"。 */
    fun labelForcesAffinity(label: CharacterLabel): Float? = when (label) {
        CharacterLabel.YANDERE_REVERSAL -> 70f   // 好感锁高位（即使信任很低）
        CharacterLabel.COLD_DETACHMENT -> 0f
        CharacterLabel.ANXIOUS_CLING -> 25f
        CharacterLabel.NONE -> null
    }

    /**
     * 派生变量计算。输入可变变量+少数派生做交叉时，只读来源快照，不争用当前派生。
     * 忠实执行用户的"能算出来的就不让 AI 输出"。
     *
     * 本函数保持纯函数（不改入参）；把结果**写回快照**由 [CharacterStateEngine] 在演化后负责，
     * 这样公式里 `s["willpower"]` 这类自引用才读得到上一轮的值（一阶平滑），而不是永远读到 def 常数。
     * 注意：自引用项必须写成 `g*prev + (1-g)*条件` 的凸组合（条件已归一到 0..100），
     * 否则不动点会跑到量程之外、必然饱和 —— willpower 原来就是这样（不动点 120）。
     */
    fun computeDerived(s: CharacterSnapshot): Map<String, Float> {
        fun n(name: String) = CharacterVariable.normalized(name, s[name])
        val out = HashMap<String, Float>()

        // 尊重 ← 信任 + 好感（对可靠性与亲和度的复合评价）
        out["respect"] = clamp("respect",
            (n("trust") * 96f * 0.55f + (s["affinity"] - CharacterVariable.def("affinity")!!.min) * 0.35f + 8f)
        )

        // 专注 ← 精力 - 困意/压力/饥饿
        // （饥饿项：用户明确说"专注可由困意、压力以及饥饿等算出"，原公式漏了饥饿，
        //   导致 hungry 除了 patience 之外没有第二个出口。）
        out["focus"] = clamp("focus",
            100f - (100f - n("energy") * 100f) * 0.5f - n("sleepiness") * 40f - n("stress") * 30f - n("hunger") * 20f
        )

        // 意志力 ← 精力/健康（正）+ 压力/困意（负），与自身上一轮做一阶平滑。
        // 原式有两处问题：① `10f * n("sleepiness") * 50f` 是 500 倍量级（困意 30 就扣 150 分），
        // 按默认值算出来是 -45 → 被钳死为 0；② 条件项量程不是 [-100,100] 而归一化后直接加，
        // 不动点算出来是 120 → 写回快照后恒饱和为 100。这里改为标准凸组合：不动点=条件值，落在量程内。
        val willCond = 100f * (
            0.45f * n("energy") + 0.25f * n("health") +
                0.15f * (1f - n("stress")) + 0.15f * (1f - n("sleepiness"))
            )
        out["willpower"] = clamp("willpower", s["willpower"] * 0.6f + willCond * 0.4f)

        // 认知负荷 ← 高压、高紧张、低睡眠
        // 原式把 tension（量程 [-100,100]）当 [0,1] 用，`coerceIn(0f,1f)*40f` 实际是
        // "超过 1 就 +40、否则 0" 的阶梯而非连续量。改为只取正向紧张（0=中性，100=最紧张）。
        out["cognitive_load"] = clamp("cognitive_load",
            n("stress") * 100f * 0.6f + (s["tension"].coerceAtLeast(0f) / 100f) * 40f + n("sleepiness") * 30f
        )

        // 动机 ← 好感 + 效价 + 精力
        out["motivation"] = clamp("motivation",
            (s["affinity"] - CharacterVariable.def("affinity")!!.min) * 0.45f + (s["valence"] + 100f) * 0.35f + n("energy") * 70f * 0.2f
        )

        // 社交电量 ← 压力与恐惧侵蚀 + 依恋消耗，与自身上一轮做一阶平滑（不动点 72-4*惩罚，落在量程内，无需改）
        out["social_battery"] = clamp("social_battery",
            s["social_battery"] * 0.75f - n("stress") * 30f - n("fear_of_target") * 40f - n("attachment") * 10f + 18f
        )

        // 话多 ← 精力 + 好感 + 社交电量
        out["talkativeness"] = clamp("talkativeness",
            n("energy") * 100f * 0.35f + (s["affinity"] - CharacterVariable.def("affinity")!!.min) * 0.25f + n("social_battery") * 55f
        )

        // 耐心 ← 意志力 - 压力 - 饥饿 - 困意，下限不再是负就被压制
        // 意志力取本轮刚算出的值（out），与展示口径一致；此前读的是快照里永不更新的 def，
        // 于是"展示的意志力=0、耐心却以为=70"，同一状态两处口径打架。
        val willForPatience = out["willpower"] ?: s["willpower"]
        out["patience"] = clamp("patience",
            willForPatience * 0.55f - n("stress")*100f*0.35f - n("hunger")*30f - n("sleepiness")*25f + 25f
        )

        return out
    }
}