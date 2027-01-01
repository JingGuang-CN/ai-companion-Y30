package com.y30.app.data

import android.content.Context

/**
 * 提示词的"是否发送"状态（SharedPreferences）。
 *
 * 用户决策：**存在于提示词页的提示词一律发送给 AI**，除非用户把该条的开关关掉。
 * 因此这里存的是「关闭名单」而不是「开启名单」——
 * - 默认状态（名单为空）即"全部发送"，无需首次迁移、也无需在新增提示词时登记；
 * - 删除提示词时顺手移出名单，不会留下悬空 id（旧版单选 activeId 就有这个问题：
 *   删掉生效中的那条后，所有卡片都不亮，用户会以为"我明明设了却没生效"）。
 */
object PromptPrefs {
    private const val PREFS = "y30_prompt"
    private const val KEY_DISABLED = "disabled_ids"

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 当前**不发送**的提示词 id 集合。 */
    fun disabledIds(ctx: Context): Set<Long> =
        p(ctx).getStringSet(KEY_DISABLED, emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet()

    /** 该条是否发送给 AI（默认发送）。 */
    fun isEnabled(ctx: Context, id: Long): Boolean = id !in disabledIds(ctx)

    /** 用户拨动某条提示词后的开关。 */
    fun setEnabled(ctx: Context, id: Long, on: Boolean) {
        val cur = disabledIds(ctx).toMutableSet()
        if (on) cur.remove(id) else cur.add(id)
        p(ctx).edit().putStringSet(KEY_DISABLED, cur.map { it.toString() }.toSet()).apply()
    }

    /** 删除提示词时同步移出名单。 */
    fun forget(ctx: Context, id: Long) {
        val cur = disabledIds(ctx)
        if (id !in cur) return
        p(ctx).edit().putStringSet(KEY_DISABLED, (cur - id).map { it.toString() }.toSet()).apply()
    }
}