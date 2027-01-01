package com.y30.app.domain.character

import com.y30.app.data.BuiltinPrompts
import kotlin.math.roundToInt

/**
 * 行为指示折算层：把 26 个变量的快照，折算成「给 AI 可理解的行为指示」。
 *
 * 职责（用户决策 #1）：
 * - AI 读的是文本，拿一堆浮点数无法自行算出心态。这一层把变量集「翻译」成几句可执行指示，
 *   在生成回复时拼进系统提示，作为 LLM 消费 26 变量的统一入口。
 * - 全部为纯函数、无副作用，可低成本在任意时刻调用。
 *
 * 折算方式：当前用"系数线性折算"（等价于一个静态对角权重矩阵 W·x + b 的特殊情形）。
 * 用户已约定：矩阵运算仅作为未来副参考，暂不启用 —— 因其通用矩阵(W 稠密)吃算力，
 * 现阶段先保证效果而选择低开销的系数折算，代码无需为此预留可插拔矩阵后端（避免过度设计）。
 */
object CharacterBehavior {

    /**
     * 所有文案都从内置提示词目录取：用户改过用改过的，关掉则发空串。数值与阈值仍由代码算。
     *
     * 白名单作用域：按对话存档可以只放行部分 `behavior.*` key。用 ThreadLocal 而不是给
     * 每个 t()/r() 调用加参数，是为了不动下面几十处文案调用点；Concurrent 调用各自线程隔离，
     * describe() 结束即还原，不会串到别处。单独调用 factualState()/stylistic() 时作用域为
     * null，行为与改造前完全一致。
     */
    private val allowScope = ThreadLocal<Set<String>?>()

    private fun t(key: String): String {
        val allow = allowScope.get()
        return if (allow != null && key !in allow) "" else BuiltinPrompts.text(key)
    }

    private fun r(key: String, vararg v: Pair<String, Any?>): String {
        val allow = allowScope.get()
        return if (allow != null && key !in allow) "" else BuiltinPrompts.render(key, *v)
    }

    /** 五个行为倾向维度的数值量化。 */
    data class BehaviorProfile(
        val liveliness: Float,     // 0..1 回复活泼/长度倾向
        val moodTone: Float,       // -1..1 情绪明暗（正=温暖，负=带刺）
        val closeness: Float,      // 0..1 亲昵口吻程度
        val avoidance: Float,      // -1..1 正=回避，负=讨好
        val initiative: Float,     // 0..1 主动触达倾向
        val fatigue: Float         // 0..1 疲惫/迟钝程度
    ) {
        /** 一句话描述（供日志/调试）。 */
        fun oneLine(): String =
            "活力%.2f 情绪%+.2f 亲昵%.2f 回避%+.2f 主动%.2f 疲惫%.2f".format(
                liveliness, moodTone, closeness, avoidance, initiative, fatigue
            )
    }

    private fun n(m: Map<String, Float>, name: String): Float =
        CharacterVariable.normalized(name, m[name] ?: 0f)

    /** 由快照折算行为倾向。入参建议用 [CharacterStateEngine.currentMap]（含派生），但只读取，无副作用。 */
    fun compute(m: Map<String, Float>): BehaviorProfile {
        val liveliness = 0.35f * n(m, "energy") + 0.35f * n(m, "talkativeness") + 0.30f * n(m, "motivation")
        // 情绪明暗：+ 项为效价/温情，- 项为愤怒/紧张/低耐心。
        // 耐心是本次新接的出口：它此前算完只落在开盒页。它与 anger/tension 同属"负面情绪"这条线，
        // 接进 moodTone 语义最顺（低耐心 → 语气带刺）。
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
        // 疲惫：精力的原权重（0.70）拆出 0.25 给认知负荷，三项之和仍为 1.0，故整体量级不变。
        // 认知负荷是本次新接的出口（此前只落在开盒页）：负荷高 → 反应迟钝、回复更短，与"疲惫"共用出口。
        // focus / willpower 不接 —— 它们的信号已被困意/压力/认知负荷覆盖，再接等于同一句话对 AI 说几遍。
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

    /**
     * 生成可拼进系统提示的「角色状态」全文 = 状态正文（硬事实）+ 行为倾向（软语气）。
     *
     * ## 为什么必须分成两层（2026-10 修）
     *
     * 旧实现只输出行为倾向（"尽量简短""偏被动"），于是出现了两个被用户当场抓到的 bug：
     * - 饥饿 100% 时问它"饿吗" → 答"还不饿"：因为 hunger **从来没以"饿"这个语义进入提示词**，
     *   它只折进了 patience/focus 两个分数，模型只知道"耐心低"，不知道"这人在挨饿"；
     * - 孤独 100% 时问它"孤单吗" → 答"有一点"：loneliness 只折进 initiative，
     *   模型收到的是"可以更主动些"，而不是"我很孤独"。
     *
     * 修法：先给一段**状态正文**，把关键变量的绝对值按语义说出来（不说数字，说人话），
     * 并明确它是"真实的生理/情绪事实、不许否认"；再给行为倾向作为语气修饰。
     */
    /**
     * @param allow 非空时只放行集合内的 `behavior.*` key，其余返回空串（按对话提示词白名单）。
     *              null = 不过滤，与改造前一致。
     */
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
            // 白名单可能把整段模板关掉，过滤空白段避免留下空行 / 孤立的 "\n\n"
            listOf(fact, style).filter { it.isNotBlank() }.joinToString("\n\n")
        } finally {
            allowScope.set(prev)
        }
    }

    /**
     * 状态正文：把具体变量翻译成模型能直接当作"自身事实"使用的话。
     *
     * 语义分档（用户拍板：不管数值多少都说出来会出戏，故分四档，≥30 才开始"有感觉"）：
     * - ≥85 强烈 / 60~84 明显 / 30~59 轻微 / <30 几乎无
     *
     * 2027-01 精简（用户要求「原先的 20 多个变量数值只保留必要的几个」）：
     * - 正文只留 4 个**会直接改变说话内容**的生理/情绪事实：饿(默认隐藏)、困、累、孤单；
     * - 压力 / 亲密 / 好感 / 依恋 不再单独成行 —— 它们已经折进 [stylistic] 的情绪明暗、亲疏、
     *   主动性与回避倾向里，正文再抄一遍等于同一件事对模型说两遍，白烧 token；
     * - 行标签不再打印「当前 43」「0-100」这类原始数值：模型要的是档位语义而不是分数，
     *   数值本身还会随情感时钟每几分钟跳一次（既让模型出戏，也让整段文本不稳定）。
     *   数值仍在引擎与日志里，核对状态用 [BehaviorProfile.oneLine] / 开盒页。
     */
    fun factualState(m: Map<String, Float>, hungerHidden: Boolean = true, asleep: Boolean = false): String {
        fun v(name: String): Float = CharacterVariable.def(name)?.let { d ->
            (m[name] ?: d.def).coerceIn(d.min, d.max)
        } ?: 0f
        /** 0~100 量程变量转 0~1（负数按 0 处理）。 */
        fun n01(name: String): Float = (v(name) / 100f).coerceIn(0f, 1f)

        // 饿 / 困 / 累：越高越明显，四档表述。句子全文可在「内置提示词 → 情绪模拟」逐档改写。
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
        // 孤独：量程 -100~100，0=中性，+100=满格。负值表示"被陪伴填满了"。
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
        // 隐藏变量（hunger）整组跳过：不进状态正文 = AI 完全读不到。
        // 不能只删这一行——[CharacterStateEngine.hungerHidden] 关掉时要能原样恢复。
        if (!hungerHidden) {
            lines += r("behavior.line.hunger", "v" to v("hunger").roundToInt()) + hungerText(n01("hunger"))
        }
        if (asleep) {
            // 睡着时**不写**困意/疲惫两行：这两行说的是「你有多累」，而睡着不是"累"，
            // 是"不省人事"。同时写会变成一段话里说三遍困，正是 11-14 观感过重的原因。
            lines += t("behavior.sleep.asleep")
        } else {
            // 取「疲惫」= 100 - 精力；两者同一个出口，正文只写疲惫一行。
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

    /** 行为倾向（软语气）：长度、温度、亲疏、主动性、疲惫感。 */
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

    /** 0..1 数值 → 百分比文本（日志/展示辅助）。 */
    fun pct(v: Float): String = "${(v * 100).roundToInt()}%"
}