package com.y30.app.domain.character

/**
 * 角色黑盒状态：26 个变量的定义。
 *
 * 划分原则（用户决策）：
 * - 「AI 必须输出的」→ [CharacterVariable.mutable] = true，LLM 经 L3 通道产出增减值，tick 也驱动。
 * - 「能用其他变量算出来的」→ [CharacterVariable.mutable] = false，由 [CharacterRules.computeDerived] 推导，AI 不碰。
 *
 * 黑盒：用户端看不到也改不了；开发者可通过设置页-情感变量（开盒态）只读查看数值与时间线。
 * 卸载语义：这套状态是核心的一部分（用户决策"直接进核心"），改动不触碰宿主对外契约。
 */
enum class CharacterGroup { PHYSICAL, RELATION, COGNITIVE, YANDERE, EMOTION }

/** 每个变量的元信息。min/max 为取值范围闭区间，def 为默认值。 */
data class CharacterVarDef(
    val name: String,          // 稳定标识，L3 增量 / 持久化 / 派生都用它
    val label: String,         // 中文名（仅展示用）
    val group: CharacterGroup,
    val min: Float,
    val max: Float,
    val def: Float,
    val mutable: Boolean,      // true=AI 可经 L3 输出；false=派生，AI 不碰
    /**
     * true = 已被「隐藏」：变量仍在后台照常服务（tick 演化、参与派生公式、开盒页可见），
     * 但**不再进入任何给 AI 的提示词**（不进状态正文、不进 L3 的可变变量清单与当前值）。
     *
     * 用途见 [CharacterStateEngine.hungerHidden]/[CharacterStateEngine.UNHUNGRY]：
     * 用户不想让 AI 读到「饥饿」这个量，于是把它固定在 UNHUNGRY 值上、对 AI 隐身。
     */
    val hidden: Boolean = false
)

object CharacterVariable {

    /** 全部 26 个变量的定义，按声明顺序。 */
    val all: List<CharacterVarDef> = listOf(
        // ── 生理（tick 主导，AI 少碰）──
        CharacterVarDef("energy", "精力", CharacterGroup.PHYSICAL, 0f, 100f, 70f, mutable = true),
        CharacterVarDef("sleepiness", "困意", CharacterGroup.PHYSICAL, 0f, 100f, 30f, mutable = true),
        CharacterVarDef("stress", "压力", CharacterGroup.PHYSICAL, 0f, 100f, 20f, mutable = true),
        // hunger：语义是**越高越饿**（20=刚吃完的基线，60=明显饿了，100=饿得难受）。
        // 现按用户要求「隐藏」：后台照常存在、照常参与派生公式，但不进任何给 AI 的提示词，
        // 数值由 [CharacterStateEngine.hungerHidden] 固定在 UNHUNGRY（=不饥饿的低值）。
        CharacterVarDef("hunger", "饥饿", CharacterGroup.PHYSICAL, 0f, 100f, 20f, mutable = true, hidden = true),
        CharacterVarDef("health", "健康", CharacterGroup.PHYSICAL, 0f, 100f, 90f, mutable = true),
        // ── 关系（事件/对话驱动）──
        CharacterVarDef("affinity", "好感", CharacterGroup.RELATION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("trust", "信任", CharacterGroup.RELATION, 0f, 100f, 50f, mutable = true),
        CharacterVarDef("intimacy", "亲密", CharacterGroup.RELATION, 0f, 100f, 10f, mutable = true),
        CharacterVarDef("attachment", "依恋", CharacterGroup.RELATION, 0f, 100f, 10f, mutable = true),
        CharacterVarDef("fear_of_target", "对对方的恐惧", CharacterGroup.RELATION, 0f, 100f, 0f, mutable = true),
        CharacterVarDef("respect", "尊重", CharacterGroup.RELATION, 0f, 100f, 50f, mutable = false),
        // ── 认知·社交（聚合派生）──
        CharacterVarDef("focus", "专注", CharacterGroup.COGNITIVE, 0f, 100f, 60f, mutable = false),
        CharacterVarDef("willpower", "意志力", CharacterGroup.COGNITIVE, 0f, 100f, 70f, mutable = false),
        CharacterVarDef("cognitive_load", "认知负荷", CharacterGroup.COGNITIVE, 0f, 100f, 20f, mutable = false),
        CharacterVarDef("motivation", "动机", CharacterGroup.COGNITIVE, 0f, 100f, 60f, mutable = false),
        CharacterVarDef("social_battery", "社交电量", CharacterGroup.COGNITIVE, 0f, 100f, 70f, mutable = false),
        CharacterVarDef("talkativeness", "话多程度", CharacterGroup.COGNITIVE, 0f, 100f, 50f, mutable = false),
        CharacterVarDef("patience", "耐心", CharacterGroup.COGNITIVE, 0f, 100f, 60f, mutable = false),
        // ── 病娇（门控标签激活时增长）──
        CharacterVarDef("obsession", "执念", CharacterGroup.YANDERE, 0f, 100f, 0f, mutable = true),
        CharacterVarDef("possessiveness", "占有欲", CharacterGroup.YANDERE, 0f, 100f, 0f, mutable = true),
        // ── 情绪（瞬态，AI 输出）──
        CharacterVarDef("valence", "效价", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("arousal", "唤醒", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("tension", "紧张", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("anger", "愤怒", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("affection", "温情", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("loneliness", "孤独", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true)
    )

    val byName: Map<String, CharacterVarDef> = all.associateBy { it.name }

    val mutableNames: List<String> = all.filter { it.mutable }.map { it.name }
    /** 对 AI 可见的可变量（隐藏变量不进 L3 的清单，AI 无法调整它）。 */
    val visibleMutableNames: List<String> = all.filter { it.mutable && !it.hidden }.map { it.name }
    val derivedNames: List<String> = all.filter { !it.mutable }.map { it.name }

    /**
     * L3 裁决提示里**显式给出当前数值**的变量（2027-01 精简）：
     * 原先 17 个可变变量把「name=value」全灌进裁决 user 消息，一屏数字既费 token 又把模型带偏；
     * 现在只报最关键的 7 个（关系底色 + 情绪主调 + 压力），其余可变变量仍允许 L3 给出增减
     * （见 visibleSpec），只是不告诉它当前值——它们的范围由引擎钳制，越界不了。
     */
    val JUDGE_VALUE_NAMES: List<String> = listOf(
        "affinity", "trust", "intimacy", "attachment", "loneliness", "valence", "stress"
    )

    fun def(name: String): CharacterVarDef? = byName[name]

    /** 归一化到 [0,1]（供 UI 进度条与派生权重）。负轴 [-100,100] 也归到 0..1。 */
    fun normalized(name: String, v: Float): Float {
        val d = byName[name] ?: return v.coerceIn(0f, 1f)
        return (v - d.min) / (d.max - d.min)
    }
}