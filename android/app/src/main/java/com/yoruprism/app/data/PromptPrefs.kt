package com.yoruprism.app.data

import android.content.Context

object PromptPrefs {
    private const val PREFS = "yoruprism_prompt"
    private const val KEY_DISABLED = "disabled_ids"

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun disabledIds(ctx: Context): Set<Long> =
        p(ctx).getStringSet(KEY_DISABLED, emptySet())!!.mapNotNull { it.toLongOrNull() }.toSet()

    fun isEnabled(ctx: Context, id: Long): Boolean = id !in disabledIds(ctx)

    fun setEnabled(ctx: Context, id: Long, on: Boolean) {
        val cur = disabledIds(ctx).toMutableSet()
        if (on) cur.remove(id) else cur.add(id)
        p(ctx).edit().putStringSet(KEY_DISABLED, cur.map { it.toString() }.toSet()).apply()
    }

    fun forget(ctx: Context, id: Long) {
        val cur = disabledIds(ctx)
        if (id !in cur) return
        p(ctx).edit().putStringSet(KEY_DISABLED, (cur - id).map { it.toString() }.toSet()).apply()
    }
}
