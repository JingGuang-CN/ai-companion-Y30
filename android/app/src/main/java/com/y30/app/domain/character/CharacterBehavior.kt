package com.y30.app.domain.character

import com.y30.app.prompt.EditablePrompts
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
 *
 * ## 文案在哪（简化后）
 * - 分档句（饿 / 困 / 累 / 孤单 / 语气五维）是**代码常量**，就写在下面对应的 when 旁边——
 *   改档位阈值和改句子挨着看，不用再跳去一个 46KB 的目录文件对 key；
 * - 只有状态块的开头、规则段、语气总模板这 3 段骨架允许用户改写（[EditablePrompts]）。
 */
object CharacterBehavior {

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
    fun describe(
        m: Map<String, Float>,
        hungerHidden: Boolean = true,
        asleep: Boolean = false
    ): String {
        val fact = factualState(m, hungerHidden, asleep)
        val style = stylistic(m)
        return listOf(fact, style).filter { it.isNotBlank() }.joinToString("\n\n")
    }

    // ==================== 状态正文（硬事实） ====================

    // 分档句（档位越高越强）。阈值看 factualState / stylistic 里的 when。
    private val HUNGER_TIERS = listOf(
        "你正饿得难受，胃里空得发慌，满脑子都想着吃点东西，注意力被胃口牵着走", // p3 ≥0.85
        "你确实饿了，肚子在叫，会不自觉联想到吃的",                            // p2 ≥0.60
        "你有点饿，但还能忍",                                                  // p1 ≥0.30
        "你不饿"                                                               // p0
    )
    private val SLEEPY_TIERS = listOf(
        "你困得几乎睁不开眼，说话会变短、变含糊、想睡觉", // p3
        "你困了，反应比平时慢，容易打哈欠",               // p2
        "你有一点困意",                                   // p1
        "你不困，很清醒"                                  // p0
    )
    private val FATIGUE_TIERS = listOf(
        "你累到不想动，懒得解释，只想歇着", // p3
        "你累了，语气会无意识变淡、变短",   // p2
        "你稍微有点乏",                    // p1
        "你精力还行"                       // p0
    )
    private val LONELY_TIERS = listOf(
        "你非常孤独，几乎到了心里发空的地步——很希望有人陪、有人回你消息，会主动想黏着对方", // p5 ≥85
        "你挺孤独的，一个人待着的时候容易走神想到对方",                                    // p4 ≥60
        "你有一点孤单，但不至于撑不住",                                                   // p3 ≥30
        "你偶尔会觉得安静了点",                                                          // p2 ≥10
        "你在孤独这件事上感觉平平",                                                       // p1 >-10
        "你被陪伴填得很满，此刻并不孤单"                                                   // p0
    )
    private const val ASLEEP_TEXT =
        "你正在睡觉，是被这条消息叫醒的：意识还没聚拢，回话要短、含糊、慢半拍——可以只说半句就困住、可以含糊地抱怨被吵醒、可以说想继续睡。不要长篇解释，不要条理清楚，不要立刻精神起来。"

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
        fun tier4(x: Float, tiers: List<String>) = when {
            x >= 0.85f -> tiers[0]
            x >= 0.60f -> tiers[1]
            x >= 0.30f -> tiers[2]
            else -> tiers[3]
        }

        val lines = mutableListOf<String>()
        // 隐藏变量（hunger）整组跳过：不进状态正文 = AI 完全读不到。
        // 不能只删这一行——[CharacterStateEngine.hungerHidden] 关掉时要能原样恢复。
        if (!hungerHidden) {
            lines += "· 饥饿：${tier4(n01("hunger"), HUNGER_TIERS)}"
        }
        if (asleep) {
            // 睡着时**不写**困意/疲惫两行：这两行说的是「你有多累」，而睡着不是"累"，
            // 是"不省人事"。同时写会变成一段话里说三遍困，正是 11-14 观感过重的原因。
            lines += "· $ASLEEP_TEXT"
        } else {
            // 取「疲惫」= 100 - 精力；两者同一个出口，正文只写疲惫一行。
            lines += "· 困意：${tier4(n01("sleepiness"), SLEEPY_TIERS)}"
            lines += "· 疲惫：${tier4(1f - n01("energy"), FATIGUE_TIERS)}"
        }
        // 孤独：量程 -100~100，0=中性，+100=满格。负值表示"被陪伴填满了"。
        val lon = v("loneliness")
        val lonText = when {
            lon >= 85f -> LONELY_TIERS[0]
            lon >= 60f -> LONELY_TIERS[1]
            lon >= 30f -> LONELY_TIERS[2]
            lon >= 10f -> LONELY_TIERS[3]
            lon > -10f -> LONELY_TIERS[4]
            else -> LONELY_TIERS[5]
        }
        lines += "· 孤独：$lonText"

        val header = EditablePrompts.text(EditablePrompts.BEHAVIOR_HEADER).trim()
        val footer = EditablePrompts.render(
            EditablePrompts.BEHAVIOR_FOOTER,
            "hungerWord" to if (CharacterVariable.def("hunger")?.hidden != true) "饿不饿 / " else ""
        ).trim()
        return buildString {
            if (header.isNotBlank()) append(header).append('\n')
            lines.filter { it.isNotBlank() }.forEach { append(it).append('\n') }
            append(footer)
        }.trim()
    }

    // ==================== 语气倾向（软语气） ====================

    private val TONE_TIERS = listOf(
        "温暖亲切",   // p4 moodTone ≥ 0.45
        "轻松友善",   // p3 ≥ 0.15
        "平稳温和",   // p2 > -0.15
        "冷淡疏离",   // p1 > -0.45
        "带刺、不耐烦" // p0
    )
    private val CLOSENESS_TIERS = listOf(
        "彼此已经很亲近，可以用亲昵称呼、聊深入话题", // p2 ≥0.55
        "有亲近感，可以自然一点",                     // p1 ≥0.30
        "还不太熟，保持适中距离与礼貌"                // p0
    )
    private val APPROACH_TIERS = listOf(
        "有些回避，谨慎措辞、少针锋相对", // p2 avoidance ≥ 0.20
        "偏讨好顺从，尽量顺着对方",       // p1 avoidance ≤ -0.20
        "表现坦然，不必刻意讨好或回避"     // p0
    )
    private val LENGTH_TIERS = listOf(
        "回复可以比较完整、活泼", // p2 liveliness ≥ 0.60
        "回复中等长度即可",       // p1 ≥ 0.40
        "尽量简短、少说废话"      // p0
    )
    private val PROACTIVE_TIERS = listOf(
        "心里较主动，可以偶尔先开启话题或表达关心", // p2 initiative ≥ 0.60
        "主动性适中，主要跟随对方节奏",             // p1 ≥ 0.40
        "偏被动，多等对方先开口"                    // p0
    )
    private const val FATIGUE_SUFFIX = "；现在比较疲惫，语气可显慵懒"

    /** 行为倾向（软语气）：长度、温度、亲疏、主动性、疲惫感。 */
    fun stylistic(m: Map<String, Float>): String {
        val bp = compute(m)

        val toneText = when {
            bp.moodTone >= 0.45f -> TONE_TIERS[0]
            bp.moodTone >= 0.15f -> TONE_TIERS[1]
            bp.moodTone > -0.15f -> TONE_TIERS[2]
            bp.moodTone > -0.45f -> TONE_TIERS[3]
            else -> TONE_TIERS[4]
        }
        val closenessText = when {
            bp.closeness >= 0.55f -> CLOSENESS_TIERS[0]
            bp.closeness >= 0.30f -> CLOSENESS_TIERS[1]
            else -> CLOSENESS_TIERS[2]
        }
        val approachText = when {
            bp.avoidance >= 0.20f -> APPROACH_TIERS[0]
            bp.avoidance <= -0.20f -> APPROACH_TIERS[1]
            else -> APPROACH_TIERS[2]
        }
        val lengthText = when {
            bp.liveliness >= 0.60f -> LENGTH_TIERS[0]
            bp.liveliness >= 0.40f -> LENGTH_TIERS[1]
            else -> LENGTH_TIERS[2]
        }
        val proactiveText = when {
            bp.initiative >= 0.60f -> PROACTIVE_TIERS[0]
            bp.initiative >= 0.40f -> PROACTIVE_TIERS[1]
            else -> PROACTIVE_TIERS[2]
        }
        val fatigueText = if (bp.fatigue >= 0.55f) FATIGUE_SUFFIX else ""

        return EditablePrompts.render(
            EditablePrompts.BEHAVIOR_STYLE,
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
