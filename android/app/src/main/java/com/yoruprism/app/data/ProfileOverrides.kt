package com.yoruprism.app.data

import android.content.Context

object ProfileOverrides {

    fun cid(c: Context): String = ConversationPrefs.currentId(c)

    fun rawFor(c: Context, cid: String, domain: String, key: String): String? =
        ConversationProfile.override(c, cid, domain, key)

    fun raw(c: Context, domain: String, key: String): String? = rawFor(c, cid(c), domain, key)

    fun str(c: Context, domain: String, key: String, global: String): String =
        raw(c, domain, key) ?: global

    fun strFor(c: Context, cid: String, domain: String, key: String, global: String): String =
        rawFor(c, cid, domain, key) ?: global

    fun intValue(c: Context, domain: String, key: String, global: Int): Int =
        raw(c, domain, key)?.toIntOrNull() ?: global

    fun floatValue(c: Context, domain: String, key: String, global: Float): Float =
        raw(c, domain, key)?.toFloatOrNull() ?: global

    fun boolValue(c: Context, domain: String, key: String, global: Boolean): Boolean =
        raw(c, domain, key)?.let { it == "1" || it.equals("true", true) } ?: global

    fun put(c: Context, cid: String, domain: String, key: String, value: String) {
        ConversationProfile.setOverride(c, cid, domain, key, value)
    }

    fun clear(c: Context, cid: String, domain: String, key: String) {
        ConversationProfile.removeOverride(c, cid, domain, key)
    }

    fun param(c: Context, key: String): String? = raw(c, ConversationProfile.DOMAIN_PARAM, key)

    fun api(c: Context, key: String, global: String): String =
        str(c, ConversationProfile.DOMAIN_API, key, global)

    fun apiBool(c: Context, key: String, global: Boolean): Boolean =
        boolValue(c, ConversationProfile.DOMAIN_API, key, global)

    // ── TTS ──────────────────────────────────────────────────────
    fun ttsFloat(c: Context, key: String, global: Float): Float =
        floatValue(c, ConversationProfile.DOMAIN_TTS, key, global)

    fun ttsBool(c: Context, key: String, global: Boolean): Boolean =
        boolValue(c, ConversationProfile.DOMAIN_TTS, key, global)

    fun ttsStr(c: Context, key: String, global: String): String =
        str(c, ConversationProfile.DOMAIN_TTS, key, global)

    fun enabledScriptIds(c: Context): Set<Long>? =
        raw(c, ConversationProfile.DOMAIN_SCRIPT, "enabled_ids")?.let { s ->
            s.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
        }

    fun scriptEnabled(c: Context, scriptId: Long): Boolean =
        enabledScriptIds(c)?.let { it.contains(scriptId) } ?: true

    fun permAllowed(c: Context, name: String): Boolean {
        val s = raw(c, ConversationProfile.DOMAIN_PERM, "allowed") ?: return true
        if (s.isBlank()) return true
        return s.split(',').map { it.trim() }.contains(name)
    }

    fun setPermAllowed(c: Context, cid: String, names: Collection<String>) {
        put(c, cid, ConversationProfile.DOMAIN_PERM, "allowed", names.joinToString(","))
    }
}
