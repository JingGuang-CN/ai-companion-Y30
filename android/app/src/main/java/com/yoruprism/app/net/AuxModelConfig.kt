package com.yoruprism.app.net

import android.content.Context

object AuxModelConfig {

    private const val PREFS = "yoruprism_aux_model"


    const val GATE = "gate"

    const val GATE_COMPOSE = "gate_compose"

    const val L3 = "l3"

    const val MEMORY_EXTRACT = "memory_extract"

    const val MEMORY_SUMMARY = "memory_summary"

    const val SCRIPT_ASK = "script_ask"

    data class Usage(val key: String, val label: String, val hint: String)

    val usages: List<Usage> = listOf(
        Usage(GATE, "心跳·模型门判断", "决定「此刻该不该主动开口」（只要一行结论，小模型即可）"),
        Usage(GATE_COMPOSE, "心跳·主动消息生成", "放行后写一句主动发给你发的话"),
        Usage(L3, "L3 情感裁决", "主回复后裁决本轮情感变量增减"),
        Usage(MEMORY_EXTRACT, "记忆·即时提取", "每条用户消息后提炼稳定事实/偏好"),
        Usage(MEMORY_SUMMARY, "记忆·周期总结", "每 N 轮把对话总结成记忆"),
        Usage(SCRIPT_ASK, "脚本·ai.ask", "脚本里调模型拿一句判断结果")
    )

    private fun prefs(c: Context) = c.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun model(c: Context, usage: String): String =
        prefs(c).getString(usage, "") ?: ""

    fun setModel(c: Context, usage: String, v: String) {
        prefs(c).edit().putString(usage, v.trim()).apply()
    }

    fun resolve(c: Context, usage: String, mainModel: String): String {
        val explicit = model(c, usage)
        return if (explicit.isNotBlank()) explicit else mainModel
    }
}
