package com.y30.app.domain.heartbeat

import android.content.Context

/**
 * F3（日型小判定器）的开关与模型配置。
 *
 * - [enabled]：是否每轮调用 F3。默认关——它每轮都会发一次网络请求，
 *   在你想清楚"用哪个模型、花多少钱"之前不该偷偷跑；
 * - [model]：F3 独立使用的模型名，**留空 = 跟随主模型**。填一个小模型（如 GitHub 上
 *   0.5B~1.5B 的 GGUF 推理服务、任何 OpenAI 兼容端点）就能把成本压到几乎为零；
 * - [endpoint]/[apiKey] 复用「设置 → API 配置」的主配置，不另存一套密钥。
 */
object F3Prefs {

    private const val P = "y30_f3"
    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean = sp(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean("enabled", v).apply() }

    fun model(ctx: Context): String = sp(ctx).getString("model", "") ?: ""
    fun setModel(ctx: Context, v: String) { sp(ctx).edit().putString("model", v.trim()).apply() }

    /** 最近一次判定的结果摘要（设置页展示，证明它真的在工作）。 */
    fun lastSummary(ctx: Context): String = sp(ctx).getString("last_summary", "") ?: ""
    fun setLastSummary(ctx: Context, v: String) { sp(ctx).edit().putString("last_summary", v).apply() }
}
