package com.yoruprism.app.notify

import android.content.Context
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.ProfileV2

object NotifCapturePrefs {

    private const val PREFS = "yoruprism_notif_capture"
    private const val ENABLED = "enabled"
    private const val PROACTIVE = "proactive"
    private const val TO_MEMORY = "to_memory"

    private const val MIGRATED_DEFAULT_OFF = "migrated_memory_default_off"

    private fun p(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    init {
    }

    fun ensureMigrated(ctx: Context) {
        val sp = p(ctx)
        if (sp.getBoolean(MIGRATED_DEFAULT_OFF, false)) return
        sp.edit()
            .putBoolean(TO_MEMORY, false)
            .putBoolean(MIGRATED_DEFAULT_OFF, true)
            .apply()
    }

    fun enabled(ctx: Context): Boolean = enabled(ctx, ConversationPrefs.currentId(ctx))

    fun enabled(ctx: Context, cid: String): Boolean {
        val g = p(ctx).getBoolean(ENABLED, true)
        return ProfileV2.bool(ctx, cid, ProfileV2.N_ENABLED, g)
    }

    fun setEnabled(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.N_ENABLED, v)
        else p(ctx).edit().putBoolean(ENABLED, v).apply()
    }

    fun proactive(ctx: Context): Boolean = proactive(ctx, ConversationPrefs.currentId(ctx))

    fun proactive(ctx: Context, cid: String): Boolean {
        val g = p(ctx).getBoolean(PROACTIVE, false)
        return ProfileV2.bool(ctx, cid, ProfileV2.N_PROACTIVE, g)
    }

    fun setProactive(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.N_PROACTIVE, v)
        else p(ctx).edit().putBoolean(PROACTIVE, v).apply()
    }

    fun toMemory(ctx: Context): Boolean {
        ensureMigrated(ctx)
        val g = p(ctx).getBoolean(TO_MEMORY, false)
        return ProfileV2.bool(ctx, ConversationPrefs.currentId(ctx), ProfileV2.N_TO_MEMORY, g)
    }

    fun setToMemory(ctx: Context, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.N_TO_MEMORY, v)
        else p(ctx).edit().putBoolean(TO_MEMORY, v).apply()
    }
}
