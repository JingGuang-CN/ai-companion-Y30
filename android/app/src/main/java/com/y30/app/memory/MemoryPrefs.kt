package com.y30.app.memory

import android.content.Context
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ProfileV2

/**
 * 记忆功能开关与参数（存 SharedPreferences，主包控制）。
 *
 * v2 起读序：本对话档案 `memory.*` → 全局 SP → 默认值。
 * 这不是"再加一层覆盖"，而是让「codex 对话不碰向量记忆」变成结构上的事实：
 * 档案里 `memory.enabled = 0` 时，检索、总结、事实提取三条链路一起停，不用在每个调用点判断。
 */
object MemoryPrefs {

    private const val PREFS = "y30_memory"
    private const val ENABLED = "enabled"
    private const val SUMMARY_EVERY = "summary_every"
    private const val SUMMARY_TOP = "summary_top"

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 是否启用向量记忆（默认开）。 */
    fun enabled(ctx: Context): Boolean {
        val g = p(ctx).getBoolean(ENABLED, true)
        val cid = ConversationPrefs.currentId(ctx)
        return ProfileV2.bool(ctx, cid, ProfileV2.M_ENABLED, g)
    }

    /** 指定对话是否启用（后台/心跳等非当前对话场景用）。 */
    fun enabledFor(ctx: Context, cid: String): Boolean =
        ProfileV2.bool(ctx, cid, ProfileV2.M_ENABLED, p(ctx).getBoolean(ENABLED, true))

    fun setEnabled(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.M_ENABLED, v)
        else p(ctx).edit().putBoolean(ENABLED, v).apply()
    }

    /** 每多少轮用户消息触发一次对话总结写入（默认 50）。 */
    fun summaryEvery(ctx: Context): Int = ProfileV2.int(
        ctx, ConversationPrefs.currentId(ctx), ProfileV2.M_EVERY, p(ctx).getInt(SUMMARY_EVERY, 50)
    )

    fun setSummaryEvery(ctx: Context, n: Int) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.put(ctx, cid, ProfileV2.M_EVERY, n.toString())
        else p(ctx).edit().putInt(SUMMARY_EVERY, n).apply()
    }

    /** 总结时回溯多少条消息喂给模型（默认 50）。 */
    fun summaryTop(ctx: Context): Int = ProfileV2.int(
        ctx, ConversationPrefs.currentId(ctx), ProfileV2.M_TOP, p(ctx).getInt(SUMMARY_TOP, 50)
    )

    fun setSummaryTop(ctx: Context, n: Int) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.put(ctx, cid, ProfileV2.M_TOP, n.toString())
        else p(ctx).edit().putInt(SUMMARY_TOP, n).apply()
    }
}
