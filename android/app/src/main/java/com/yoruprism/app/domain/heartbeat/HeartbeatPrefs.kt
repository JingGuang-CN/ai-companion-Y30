package com.yoruprism.app.domain.heartbeat

import android.content.Context
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.ConversationProfile
import com.yoruprism.app.data.ProfileV2

object HeartbeatPrefs {

    private const val P = "yoruprism_heartbeat"
    private const val MIGRATED = "migrated_per_cid"

    private val PER_CID_KEYS = listOf(
        "k", "mood",
        "last_user", "last_user_by", "last_proactive", "last_gate_at",
        "stopped_until", "gate_attempts", "gate_allowed"
    )

    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    private fun slot(cid: String, name: String) = "c$cid.$name"


    fun enabled(ctx: Context): Boolean = sp(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean("enabled", v).apply() }

    fun enabledFor(ctx: Context, cid: String): Boolean =
        ProfileV2.bool(ctx, cid, ProfileV2.H_ENABLED, enabled(ctx))

    fun isEnabled(ctx: Context, cid: String): Boolean = enabledFor(ctx, cid)

    fun setEnabledFor(ctx: Context, cid: String, v: Boolean) {
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.H_ENABLED, v)
        else setEnabled(ctx, v)
    }

    fun showStatus(ctx: Context): Boolean = sp(ctx).getBoolean("show_status", false)
    fun setShowStatus(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean("show_status", v).apply() }


    fun k(ctx: Context, cid: String): Float = sp(ctx).getFloat(slot(cid, "k"), 0.6f)
    fun setK(ctx: Context, cid: String, v: Float) { sp(ctx).edit().putFloat(slot(cid, "k"), v).apply() }

    fun mood(ctx: Context, cid: String): Float = sp(ctx).getFloat(slot(cid, "mood"), 0f)
    fun setMood(ctx: Context, cid: String, v: Float) { sp(ctx).edit().putFloat(slot(cid, "mood"), v).apply() }

    fun lastUser(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_user"), 0L)

    fun setLastUser(ctx: Context, cid: String, v: Long, by: String = "unknown") {
        sp(ctx).edit().putLong(slot(cid, "last_user"), v).putString(slot(cid, "last_user_by"), by).apply()
    }

    fun lastUserBy(ctx: Context, cid: String): String =
        sp(ctx).getString(slot(cid, "last_user_by"), "") ?: ""

    fun lastSettingsTouch(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_settings_touch"), 0L)
    fun setLastSettingsTouch(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "last_settings_touch"), v).apply()
    }

    fun lastProactive(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_proactive"), 0L)
    fun setLastProactive(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "last_proactive"), v).apply()
    }

    fun lastGateAt(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_gate_at"), 0L)
    fun setLastGateAt(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "last_gate_at"), v).apply()
    }

    fun stoppedUntil(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "stopped_until"), 0L)
    fun setStoppedUntil(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "stopped_until"), v).apply()
    }


    fun gateAttempts(ctx: Context, cid: String): Int = sp(ctx).getInt(slot(cid, "gate_attempts"), 0)
    fun gateAllowed(ctx: Context, cid: String): Int = sp(ctx).getInt(slot(cid, "gate_allowed"), 0)

    fun bumpGate(ctx: Context, cid: String, allowed: Boolean) {
        var a = gateAttempts(ctx, cid)
        var al = gateAllowed(ctx, cid)
        if (a >= 1_000_000) { a /= 2; al /= 2 }
        sp(ctx).edit()
            .putInt(slot(cid, "gate_attempts"), a + 1)
            .putInt(slot(cid, "gate_allowed"), al + if (allowed) 1 else 0)
            .apply()
    }


    fun migrateLegacy(ctx: Context): Int {
        val sp = sp(ctx)
        if (sp.getBoolean(MIGRATED, false)) return 0
        val legacy = sp.all
        val cids = (ConversationProfile.allCids(ctx) + ConversationPrefs.currentId(ctx)).distinct()
        val now = System.currentTimeMillis()
        val e = sp.edit()
        var n = 0
        cids.forEach { cid ->
            var copiedAnchor = false
            PER_CID_KEYS.forEach { name ->
                if (sp.contains(slot(cid, name))) return@forEach
                when (val v = legacy[name]) {
                    is Float -> e.putFloat(slot(cid, name), v)
                    is Long -> e.putLong(slot(cid, name), v)
                    is Int -> e.putInt(slot(cid, name), v)
                    is String -> e.putString(slot(cid, name), v)
                    is Boolean -> e.putBoolean(slot(cid, name), v)
                    else -> return@forEach
                }
                if (name == "last_user") copiedAnchor = true
                n++
            }
            if (!copiedAnchor) {
                e.putLong(slot(cid, "last_user"), now)
                e.putString(slot(cid, "last_user_by"), "迁移基线")
            }
        }
        e.putBoolean(MIGRATED, true).apply()
        return n
    }
}
