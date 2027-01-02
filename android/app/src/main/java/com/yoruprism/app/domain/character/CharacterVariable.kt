package com.yoruprism.app.domain.character

enum class CharacterGroup { PHYSICAL, RELATION, COGNITIVE, YANDERE, EMOTION }

data class CharacterVarDef(
    val name: String,
    val label: String,
    val group: CharacterGroup,
    val min: Float,
    val max: Float,
    val def: Float,
    val mutable: Boolean,
    val hidden: Boolean = false
)

object CharacterVariable {

    val all: List<CharacterVarDef> = listOf(
        CharacterVarDef("energy", "精力", CharacterGroup.PHYSICAL, 0f, 100f, 70f, mutable = true),
        CharacterVarDef("sleepiness", "困意", CharacterGroup.PHYSICAL, 0f, 100f, 30f, mutable = true),
        CharacterVarDef("stress", "压力", CharacterGroup.PHYSICAL, 0f, 100f, 20f, mutable = true),
        CharacterVarDef("hunger", "饥饿", CharacterGroup.PHYSICAL, 0f, 100f, 20f, mutable = true, hidden = true),
        CharacterVarDef("health", "健康", CharacterGroup.PHYSICAL, 0f, 100f, 90f, mutable = true),
        CharacterVarDef("affinity", "好感", CharacterGroup.RELATION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("trust", "信任", CharacterGroup.RELATION, 0f, 100f, 50f, mutable = true),
        CharacterVarDef("intimacy", "亲密", CharacterGroup.RELATION, 0f, 100f, 10f, mutable = true),
        CharacterVarDef("attachment", "依恋", CharacterGroup.RELATION, 0f, 100f, 10f, mutable = true),
        CharacterVarDef("fear_of_target", "对对方的恐惧", CharacterGroup.RELATION, 0f, 100f, 0f, mutable = true),
        CharacterVarDef("respect", "尊重", CharacterGroup.RELATION, 0f, 100f, 50f, mutable = false),
        CharacterVarDef("focus", "专注", CharacterGroup.COGNITIVE, 0f, 100f, 60f, mutable = false),
        CharacterVarDef("willpower", "意志力", CharacterGroup.COGNITIVE, 0f, 100f, 70f, mutable = false),
        CharacterVarDef("cognitive_load", "认知负荷", CharacterGroup.COGNITIVE, 0f, 100f, 20f, mutable = false),
        CharacterVarDef("motivation", "动机", CharacterGroup.COGNITIVE, 0f, 100f, 60f, mutable = false),
        CharacterVarDef("social_battery", "社交电量", CharacterGroup.COGNITIVE, 0f, 100f, 70f, mutable = false),
        CharacterVarDef("talkativeness", "话多程度", CharacterGroup.COGNITIVE, 0f, 100f, 50f, mutable = false),
        CharacterVarDef("patience", "耐心", CharacterGroup.COGNITIVE, 0f, 100f, 60f, mutable = false),
        CharacterVarDef("obsession", "执念", CharacterGroup.YANDERE, 0f, 100f, 0f, mutable = true),
        CharacterVarDef("possessiveness", "占有欲", CharacterGroup.YANDERE, 0f, 100f, 0f, mutable = true),
        CharacterVarDef("valence", "效价", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("arousal", "唤醒", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("tension", "紧张", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("anger", "愤怒", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("affection", "温情", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true),
        CharacterVarDef("loneliness", "孤独", CharacterGroup.EMOTION, -100f, 100f, 0f, mutable = true)
    )

    val byName: Map<String, CharacterVarDef> = all.associateBy { it.name }

    val mutableNames: List<String> = all.filter { it.mutable }.map { it.name }
    val visibleMutableNames: List<String> = all.filter { it.mutable && !it.hidden }.map { it.name }
    val derivedNames: List<String> = all.filter { !it.mutable }.map { it.name }

    val JUDGE_VALUE_NAMES: List<String> = listOf(
        "affinity", "trust", "intimacy", "attachment", "loneliness", "valence", "stress"
    )

    fun def(name: String): CharacterVarDef? = byName[name]

    fun normalized(name: String, v: Float): Float {
        val d = byName[name] ?: return v.coerceIn(0f, 1f)
        return (v - d.min) / (d.max - d.min)
    }
}
