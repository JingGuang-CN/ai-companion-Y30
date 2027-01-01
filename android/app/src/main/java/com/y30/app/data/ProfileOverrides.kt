package com.y30.app.data

import android.content.Context

/**
 * 「按对话覆盖」的统一读取层。
 *
 * 设计取舍：现有十几个设置域都是各自独立的全局 SharedPreferences object，写入点极分散。
 * 若把每个写入点都改成按 cid 分区，改动面大且容易漏；这里改为**读取时覆盖**：
 * 各域读取时先查当前对话档案里的 `domain:key`，没有就回落到原来的全局值。
 * 因此「切换对话时启用对应的配置」在读的那一刻自然生效，设置页只需提供
 * 「把当前值保存为本对话覆盖 / 清除覆盖」两个动作，不必改所有写入点。
 *
 * 权限说明：系统授权状态（[com.y30.app.ui.settings.Perms] 读的 AppOps / Settings.Secure）
 * 是 Android 系统给的、应用内无法按对话保存。这里的「权限」指**应用内策略**：
 * 当前对话允许 AI 调用哪些工具 / 运行哪些脚本，是一份可持久化的白名单。
 */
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

    // ── 参数调整 / 多轮对话 ────────────────────────────────────────
    /** 参数覆盖值，未设置返回 null，由 Y30Params 自行回落到全局 SP 与默认值。 */
    fun param(c: Context, key: String): String? = raw(c, ConversationProfile.DOMAIN_PARAM, key)

    // ── API 配置 ──────────────────────────────────────────────────
    fun api(c: Context, key: String, global: String): String =
        str(c, ConversationProfile.DOMAIN_API, key, global)

    fun apiBool(c: Context, key: String, global: Boolean): Boolean =
        boolValue(c, ConversationProfile.DOMAIN_API, key, global)

    // ── TTS ──────────────────────────────────────────────────────
    fun ttsFloat(c: Context, key: String, global: Float): Float =
        floatValue(c, ConversationProfile.DOMAIN_TTS, key, global)

    fun ttsBool(c: Context, key: String, global: Boolean): Boolean =
        boolValue(c, ConversationProfile.DOMAIN_TTS, key, global)

    /** 云端音源地址等字符串键：之前读裸 SP，导致「关了云端」的 UI 值与运行时值分叉。 */
    fun ttsStr(c: Context, key: String, global: String): String =
        str(c, ConversationProfile.DOMAIN_TTS, key, global)

    // ── 脚本：按对话启用名单 ───────────────────────────────────────
    /**
     * null = 未设置（全部启用）；空集 = 用户明确全部禁用；非空 = 只启用这些 id。
     * 存的是脚本名而不是 Room 自增 id 会更稳，但项目里脚本以 id 为主键，这里沿用 id。
     */
    fun enabledScriptIds(c: Context): Set<Long>? =
        raw(c, ConversationProfile.DOMAIN_SCRIPT, "enabled_ids")?.let { s ->
            s.split(',').mapNotNull { it.trim().toLongOrNull() }.toSet()
        }

    fun scriptEnabled(c: Context, scriptId: Long): Boolean =
        enabledScriptIds(c)?.let { it.contains(scriptId) } ?: true

    // ── 权限：按对话的工具 / 脚本白名单 ────────────────────────────
    /** 未设置或空串 = 全部放行；非空 = 只放行名单内的工具名 / 脚本名。 */
    fun permAllowed(c: Context, name: String): Boolean {
        val s = raw(c, ConversationProfile.DOMAIN_PERM, "allowed") ?: return true
        if (s.isBlank()) return true
        return s.split(',').map { it.trim() }.contains(name)
    }

    fun setPermAllowed(c: Context, cid: String, names: Collection<String>) {
        put(c, cid, ConversationProfile.DOMAIN_PERM, "allowed", names.joinToString(","))
    }
}
