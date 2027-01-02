package com.yoruprism.app.data

import android.content.Context
import com.yoruprism.app.domain.heartbeat.HeartbeatPrefs
import com.yoruprism.app.memory.MemoryPrefs
import com.yoruprism.app.notify.NotifCapturePrefs
import java.security.MessageDigest

object ProfileV2 {

    const val VERSION = 2

    const val PRESET_COMPANION = "companion"

    const val PRESET_CODEX = "codex"

    const val PRESET_CUSTOM = "custom"

    const val C_INJECT = "character.inject"
    const val C_L3 = "character.l3"
    const val C_TICK = "character.tick"
    const val C_BEHAVIOR = "character.behavior"
    const val C_HUNGER = "character.hungerHidden"

    const val M_ENABLED = "memory.enabled"
    const val M_EVERY = "memory.summaryEvery"
    const val M_TOP = "memory.summaryTop"

    const val H_PROACTIVE = "heartbeat.proactive"
    const val H_ENABLED = "heartbeat.enabled"

    const val N_ENABLED = "notify.enabled"
    const val N_PROACTIVE = "notify.proactive"
    const val N_TO_MEMORY = "notify.toMemory"

    const val D_LEVEL = "diag.logLevel"
    const val D_OPEN_BOX = "diag.openBox"
    const val D_OVERLAY = "diag.overlay"

    const val S_IMAGE_LIMIT = "storage.imageLimit"

    const val PREFIX_PARAM = "params."

    const val PREFIX_PROMPT = "prompts.keys."

    const val PREFIX_CUSTOM = "prompts.custom."

    const val P_CUSTOM_ENABLED = "prompts.custom_enabled"

    fun paramPath(key: String): String = PREFIX_PARAM + key
    fun promptPath(key: String): String = PREFIX_PROMPT + key
    fun customPath(sha: String): String = PREFIX_CUSTOM + sha


    fun cfg(c: Context, cid: String): Map<String, String> = ConversationProfile.get(c, cid).cfg

    fun preset(c: Context, cid: String): String = ConversationProfile.get(c, cid).preset

    fun raw(c: Context, cid: String, path: String): String? = ConversationProfile.get(c, cid).cfg[path]

    fun str(c: Context, cid: String, path: String, def: String): String = raw(c, cid, path) ?: def

    fun bool(c: Context, cid: String, path: String, def: Boolean): Boolean =
        raw(c, cid, path)?.let { it == "1" || it.equals("true", true) || it.equals("on", true) } ?: def

    fun int(c: Context, cid: String, path: String, def: Int): Int =
        raw(c, cid, path)?.toIntOrNull() ?: def

    fun float(c: Context, cid: String, path: String, def: Float): Float =
        raw(c, cid, path)?.toFloatOrNull() ?: def

    fun put(c: Context, cid: String, path: String, value: String) {
        ConversationProfile.update(c, cid) { p -> p.copy(cfg = p.cfg + (path to value)) }
    }

    fun putBool(c: Context, cid: String, path: String, v: Boolean) = put(c, cid, path, if (v) "1" else "0")

    fun putAll(c: Context, cid: String, values: Map<String, String>) {
        if (values.isEmpty()) return
        ConversationProfile.update(c, cid) { p -> p.copy(cfg = p.cfg + values) }
    }

    fun remove(c: Context, cid: String, path: String) {
        ConversationProfile.update(c, cid) { p ->
            if (path !in p.cfg) p else p.copy(cfg = p.cfg - path)
        }
    }

    fun putCustom(c: Context, cid: String, path: String, value: String) {
        ConversationProfile.update(c, cid) { p ->
            p.copy(cfg = p.cfg + (path to value), preset = PRESET_CUSTOM)
        }
    }


    fun proactive(c: Context, cid: String): Boolean = bool(c, cid, H_PROACTIVE, true)

    fun inject(c: Context, cid: String): Boolean = bool(c, cid, C_INJECT, ConversationProfile.get(c, cid).inject)

    fun customPromptsEnabled(c: Context, cid: String): Boolean = bool(c, cid, P_CUSTOM_ENABLED, true)

    fun paramOverride(c: Context, cid: String, key: String): String? = raw(c, cid, paramPath(key))

    fun promptEnabled(c: Context, cid: String, key: String, global: () -> Boolean): Boolean =
        raw(c, cid, promptPath(key))?.let { it == "1" || it.equals("true", true) } ?: global()

    fun customPromptEnabled(c: Context, cid: String, sha: String, global: () -> Boolean): Boolean =
        raw(c, cid, customPath(sha))?.let { it == "1" || it.equals("true", true) } ?: global()

    fun promptSha(text: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(12)
    }


    fun applyPreset(c: Context, cid: String, preset: String): ConversationProfile.Profile {
        val codex = preset == PRESET_CODEX
        val cfg = LinkedHashMap<String, String>()

        YoruPrismParams.snapshotGlobal(c).forEach { (k, v) -> cfg[paramPath(k)] = v }

        if (codex) {
            cfg[C_INJECT] = "0"
            cfg[C_L3] = "0"
            cfg[C_TICK] = "0"
            cfg[C_BEHAVIOR] = "0"
        } else {
            cfg[C_INJECT] = "1"
            cfg[C_L3] = if (globalCharFlag(c, "l3_enabled", false)) "1" else "0"
            cfg[C_TICK] = if (globalCharFlag(c, "tick_enabled", true)) "1" else "0"
            cfg[C_BEHAVIOR] = if (globalCharFlag(c, "behavior_enabled", true)) "1" else "0"
        }
        cfg[C_HUNGER] = if (globalCharFlag(c, "hunger_hidden", true)) "1" else "0"

        cfg[M_ENABLED] = if (codex) "0" else if (MemoryPrefs.enabled(c)) "1" else "0"
        cfg[M_EVERY] = MemoryPrefs.summaryEvery(c).toString()
        cfg[M_TOP] = MemoryPrefs.summaryTop(c).toString()

        cfg[H_PROACTIVE] = if (codex) "0" else "1"
        cfg[H_ENABLED] = if (codex) "0" else if (HeartbeatPrefs.enabled(c)) "1" else "0"

        cfg[N_ENABLED] = if (NotifCapturePrefs.enabled(c)) "1" else "0"
        cfg[N_PROACTIVE] = if (codex) "0" else if (NotifCapturePrefs.proactive(c)) "1" else "0"
        cfg[N_TO_MEMORY] = if (codex) "0" else if (NotifCapturePrefs.toMemory(c)) "1" else "0"

        cfg[D_LEVEL] = globalLogLevel(c)
        cfg[D_OPEN_BOX] = if (globalCharFlag(c, "open_box", false)) "1" else "0"
        cfg[D_OVERLAY] = if (com.yoruprism.app.ui.components.DebugLogger.overlayOn) "1" else "0"

        cfg[S_IMAGE_LIMIT] = IMAGE_LIMIT_DEFAULT.toString()

        cfg[P_CUSTOM_ENABLED] = "1"
        if (codex) {
            codexDisabledPromptKeys().forEach { cfg[promptPath(it)] = "0" }
        }

        return ConversationProfile.update(c, cid, sync = true) { p ->
            p.copy(cfg = cfg, preset = preset)
        }
    }

    private fun codexDisabledPromptKeys(): List<String> {
        val perKey = setOf(
            "chat.voice_hint",
            "chat.notif_context",
            "chat.memory_inject"
        )
        return BuiltinPrompts.all
            .filter { it.group == "判定类" || it.group == "记忆" || it.key in perKey }
            .map { it.key }
    }


    private const val MIGRATED_FLAG = "migrated_v2"
    private const val IMAGE_LIMIT_DEFAULT = 200

    fun ensureMigrated(c: Context): Int {
        val sp = ConversationProfile.prefsOf(c)
        if (sp.getBoolean(MIGRATED_FLAG, false)) return 0
        var n = 0
        ConversationProfile.allCids(c).forEach { cid ->
            val p = ConversationProfile.get(c, cid)
            if (p.cfg.isEmpty() && p.overrides.isEmpty()) return@forEach
            val add = LinkedHashMap<String, String>()
            p.overrides.forEach { (k, v) ->
                if (k.startsWith("${ConversationProfile.DOMAIN_PARAM}:")) {
                    add.putIfAbsent(paramPath(k.substringAfter(':')), v)
                }
            }
            fillMissing(c, cid, p, add)
            if (add.isNotEmpty()) {
                ConversationProfile.save(c, cid, p.copy(cfg = p.cfg + add, preset = if (p.preset.isBlank()) PRESET_CUSTOM else p.preset), sync = true)
                n++
            }
        }
        sp.edit().putBoolean(MIGRATED_FLAG, true).apply()
        return n
    }

    private fun fillMissing(c: Context, cid: String, p: ConversationProfile.Profile, add: MutableMap<String, String>) {
        YoruPrismParams.snapshotGlobal(c).forEach { (k, v) -> add.putIfAbsent(paramPath(k), v) }
        add.putIfAbsent(C_INJECT, if (p.inject) "1" else "0")
        add.putIfAbsent(C_L3, if (globalCharFlag(c, "l3_enabled", false)) "1" else "0")
        add.putIfAbsent(C_TICK, if (globalCharFlag(c, "tick_enabled", true)) "1" else "0")
        add.putIfAbsent(C_BEHAVIOR, if (globalCharFlag(c, "behavior_enabled", true)) "1" else "0")
        add.putIfAbsent(C_HUNGER, if (globalCharFlag(c, "hunger_hidden", true)) "1" else "0")
        add.putIfAbsent(P_CUSTOM_ENABLED, "1")
        add.putIfAbsent(M_ENABLED, if (MemoryPrefs.enabled(c)) "1" else "0")
        add.putIfAbsent(M_EVERY, MemoryPrefs.summaryEvery(c).toString())
        add.putIfAbsent(M_TOP, MemoryPrefs.summaryTop(c).toString())
        add.putIfAbsent(H_PROACTIVE, "1")
        add.putIfAbsent(H_ENABLED, if (HeartbeatPrefs.enabled(c)) "1" else "0")
        add.putIfAbsent(N_ENABLED, if (NotifCapturePrefs.enabled(c)) "1" else "0")
        add.putIfAbsent(N_PROACTIVE, if (NotifCapturePrefs.proactive(c)) "1" else "0")
        add.putIfAbsent(N_TO_MEMORY, if (NotifCapturePrefs.toMemory(c)) "1" else "0")
        add.putIfAbsent(D_LEVEL, globalLogLevel(c))
        add.putIfAbsent(D_OPEN_BOX, if (globalCharFlag(c, "open_box", false)) "1" else "0")
        add.putIfAbsent(D_OVERLAY, if (com.yoruprism.app.ui.components.DebugLogger.overlayOn) "1" else "0")
        add.putIfAbsent(S_IMAGE_LIMIT, IMAGE_LIMIT_DEFAULT.toString())
    }


    private fun charPrefs(c: Context) = c.getSharedPreferences("yoruprism_character", Context.MODE_PRIVATE)

    private fun globalCharFlag(c: Context, key: String, def: Boolean): Boolean =
        charPrefs(c).getBoolean(key, def)

    private fun globalLogLevel(c: Context): String =
        c.getSharedPreferences("yoruprism_settings", Context.MODE_PRIVATE).getString("log_level", "常规") ?: "常规"


    fun isComplete(c: Context, cid: String): Boolean {
        val m = cfg(c, cid)
        return listOf(C_INJECT, M_ENABLED, H_PROACTIVE, N_ENABLED, D_LEVEL, S_IMAGE_LIMIT)
            .all { it in m } && m.keys.any { it.startsWith(PREFIX_PARAM) }
    }

    fun summary(c: Context, cid: String): String {
        val m = cfg(c, cid)
        fun n(p: String) = m.keys.count { it.startsWith(p) }
        return "参数 ${n(PREFIX_PARAM)} · 提示词 ${n(PREFIX_PROMPT) + n(PREFIX_CUSTOM)} · " +
            "情感 ${m.keys.count { it.startsWith("character.") }} · 心跳 ${m.keys.count { it.startsWith("heartbeat.") }}"
    }
}
