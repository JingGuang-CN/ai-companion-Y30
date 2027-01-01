package com.y30.app.net

import android.content.Context

/**
 * 「按用途分配模型」的预留配置（只存模型名，不存 endpoint / key）。
 *
 * 为什么是"预留"：
 * - 现在所有轻量任务（模型门判定、主动消息生成、L3 裁决、记忆提取/总结、脚本 ai.ask）
 *   都走主 API 的**同一个模型**（`ApiConfig.load(ctx).model`）；
 * - 将来如果要给某个用途单独指定一个便宜的/小模型（甚至本地模型），只需要把模型名填进来；
 * - **留空 = 跟随主聊天模型**，行为与现在 100% 一致。
 *
 * 与 F3 / 视觉的区别：F3（`F3Prefs.model`）和视觉（`visionBaseUrl/Key/Model`）本来就有独立配置，
 * 这里不复用它们，避免两套配置打架；新用途按 [usage] 各自的 key 存。
 *
 * 存 SharedPreferences（不碰 Room schema，无迁移风险）。
 */
object AuxModelConfig {

    private const val PREFS = "y30_aux_model"

    // —— 用途 key（调用点传这个，设置页按这个存）——

    /** 心跳：模型门第二道判断（是否该主动开口）。 */
    const val GATE = "gate"

    /** 心跳：放行后生成一句主动消息。 */
    const val GATE_COMPOSE = "gate_compose"

    /** L3 情感裁决（CharacterJudge）。 */
    const val L3 = "l3"

    /** 记忆：即时提取（extractFact）。 */
    const val MEMORY_EXTRACT = "memory_extract"

    /** 记忆：周期总结（summarize）。 */
    const val MEMORY_SUMMARY = "memory_summary"

    /** 脚本：ai.ask 短问答。 */
    const val SCRIPT_ASK = "script_ask"

    /** 展示顺序（设置页用）。label 给用户看，hint 一句话说明。 */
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

    /** 该用途显式配置的模型名（空串 = 没配置）。 */
    fun model(c: Context, usage: String): String =
        prefs(c).getString(usage, "") ?: ""

    fun setModel(c: Context, usage: String, v: String) {
        prefs(c).edit().putString(usage, v.trim()).apply()
    }

    /**
     * 解析该用途最终使用的模型名：
     * 显式配置优先；没配置 → 主聊天模型（`ApiConfig.load` 里的 model）。
     */
    fun resolve(c: Context, usage: String, mainModel: String): String {
        val explicit = model(c, usage)
        return if (explicit.isNotBlank()) explicit else mainModel
    }
}
