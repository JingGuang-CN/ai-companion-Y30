package com.yoruprism.app.memory

import android.content.Context
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.ProfileV2

object MemoryPrefs {

    private const val PREFS = "yoruprism_memory"
    private const val ENABLED = "enabled"
    private const val SUMMARY_EVERY = "summary_every"
    private const val SUMMARY_TOP = "summary_top"

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun enabled(ctx: Context): Boolean {
        val g = p(ctx).getBoolean(ENABLED, true)
        val cid = ConversationPrefs.currentId(ctx)
        return ProfileV2.bool(ctx, cid, ProfileV2.M_ENABLED, g)
    }

    fun enabledFor(ctx: Context, cid: String): Boolean =
        ProfileV2.bool(ctx, cid, ProfileV2.M_ENABLED, p(ctx).getBoolean(ENABLED, true))

    fun setEnabled(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.M_ENABLED, v)
        else p(ctx).edit().putBoolean(ENABLED, v).apply()
    }

    fun summaryEvery(ctx: Context): Int = ProfileV2.int(
        ctx, ConversationPrefs.currentId(ctx), ProfileV2.M_EVERY, p(ctx).getInt(SUMMARY_EVERY, 50)
    )

    fun setSummaryEvery(ctx: Context, n: Int) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.put(ctx, cid, ProfileV2.M_EVERY, n.toString())
        else p(ctx).edit().putInt(SUMMARY_EVERY, n).apply()
    }

    fun summaryTop(ctx: Context): Int = ProfileV2.int(
        ctx, ConversationPrefs.currentId(ctx), ProfileV2.M_TOP, p(ctx).getInt(SUMMARY_TOP, 50)
    )

    fun setSummaryTop(ctx: Context, n: Int) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.put(ctx, cid, ProfileV2.M_TOP, n.toString())
        else p(ctx).edit().putInt(SUMMARY_TOP, n).apply()
    }
}
