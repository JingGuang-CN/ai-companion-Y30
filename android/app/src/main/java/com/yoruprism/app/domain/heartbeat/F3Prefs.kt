package com.yoruprism.app.domain.heartbeat

import android.content.Context

object F3Prefs {

    private const val P = "yoruprism_f3"
    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = sp(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean("enabled", v).apply() }

    fun model(ctx: Context): String = sp(ctx).getString("model", "") ?: ""
    fun setModel(ctx: Context, v: String) { sp(ctx).edit().putString("model", v.trim()).apply() }

    fun lastSummary(ctx: Context): String = sp(ctx).getString("last_summary", "") ?: ""
    fun setLastSummary(ctx: Context, v: String) { sp(ctx).edit().putString("last_summary", v).apply() }
}
