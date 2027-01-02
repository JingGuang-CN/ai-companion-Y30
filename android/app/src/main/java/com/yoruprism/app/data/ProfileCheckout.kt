package com.yoruprism.app.data

import android.content.Context
import java.security.MessageDigest
import java.util.Locale

object ProfileCheckout {

    private const val HEX = "0123456789abcdef"

    data class Result(
        val configHash: String,
        val fullHash: String,
        val configChanged: Boolean,
        val fullChanged: Boolean,
        val first: Boolean,
        val skipped: Boolean
    )

    fun sha256(s: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(s.toByteArray(Charsets.UTF_8))
        val sb = StringBuilder(d.size * 2)
        for (b in d) {
            val v = b.toInt() and 0xff
            sb.append(HEX[v ushr 4]).append(HEX[v and 0x0f])
        }
        return sb.toString()
    }

    fun short(hash: String): String = if (hash.length >= 12) hash.take(12) else hash.ifBlank { "—" }

    fun canonicalValues(serialized: String): String {
        if (serialized.isBlank()) return ""
        return serialized.split('|').mapNotNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size != 2) return@mapNotNull null
            val num = kv[1].toFloatOrNull() ?: return@mapNotNull null
            kv[0].trim() to String.format(Locale.US, "%.2f", num)
        }.sortedBy { it.first }.joinToString("\n") { "${it.first}=${it.second}" }
    }

    fun canonicalConfig(c: Context, cid: String, p: ConversationProfile.Profile): String {
        val lines = mutableListOf<String>()
        lines += "schema=1"
        lines += "inject=${p.inject}"
        lines += if (p.whitelistMode) {
            "prompts=" + p.whitelist.sorted().joinToString(",")
        } else "prompts=*"

        p.overrides.toSortedMap().forEach { (k, v) -> lines += "override:$k=$v" }

        for (spec in YoruPrismParams.all) {
            lines += "param:${spec.key}=" + String.format(Locale.US, "%.4f", YoruPrismParams.value(c, spec))
        }

        val api = c.getSharedPreferences("yoruprism_api", Context.MODE_PRIVATE)
        lines += "api:base_url=" + ProfileOverrides.api(c, "base_url", api.getString("base_url", "") ?: "")
        lines += "api:model=" + ProfileOverrides.api(c, "model", api.getString("model", "") ?: "")
        lines += "api:enabled=" + ProfileOverrides.apiBool(c, "enabled", api.getBoolean("enabled", false))
        lines += "api:vision_model=" + ProfileOverrides.api(c, "vision_model", api.getString("vision_model", "") ?: "")
        lines += "api:vision_enabled=" + ProfileOverrides.apiBool(
            c, "vision_enabled", api.getBoolean("vision_enabled", false)
        )

        lines += "api:api_format=" + ProfileOverrides.api(c, "api_format", api.getString("api_format", "chat-completions") ?: "chat-completions")
        lines += "api:vision_api_format=" + ProfileOverrides.api(c, "vision_api_format", api.getString("vision_api_format", "chat-completions") ?: "chat-completions")

        // TTS
        val st = c.getSharedPreferences("yoruprism_settings", Context.MODE_PRIVATE)
        lines += "tts:enabled=" + ProfileOverrides.ttsBool(c, "tts_enabled", st.getBoolean("tts_enabled", true))
        lines += "tts:rate=" + String.format(
            Locale.US, "%.4f",
            ProfileOverrides.ttsFloat(c, "tts_rate", st.getFloat("tts_rate", 1.0f))
        )
        lines += "tts:pitch=" + String.format(
            Locale.US, "%.4f",
            ProfileOverrides.ttsFloat(c, "tts_pitch", st.getFloat("tts_pitch", 1.0f))
        )
        lines += "tts:voice_prob=" + String.format(
            Locale.US, "%.4f",
            ProfileOverrides.ttsFloat(c, "tts_voice_prob", st.getFloat("tts_voice_prob", 0.3f))
        )

        lines += "script:enabled_ids=" +
            (ProfileOverrides.enabledScriptIds(c)?.sorted()?.joinToString(",") ?: "*")
        lines += "perm:allowed=" +
            (ProfileOverrides.raw(c, ConversationProfile.DOMAIN_PERM, "allowed")?.takeIf { it.isNotBlank() } ?: "*")

        return lines.sorted().joinToString("\n")
    }

    fun checkout(c: Context, cid: String, reason: String, values: String): Result {
        val p = ConversationProfile.get(c, cid)
        val effectiveValues = values.ifBlank { p.values }
        val configText = canonicalConfig(c, cid, p)
        val configHash = sha256(configText)
        val fullHash = sha256(configText + "\n--values--\n" + canonicalValues(effectiveValues))

        val first = p.lastConfigHash.isBlank() && p.lastFullHash.isBlank()
        val configChanged = !first && configHash != p.lastConfigHash
        val fullChanged = !first && fullHash != p.lastFullHash
        val now = System.currentTimeMillis()

        if (!first && !configChanged && !fullChanged && now - p.lastExitAt < 1_500L) {
            return Result(configHash, fullHash, false, false, false, skipped = true)
        }

        ConversationProfile.save(
            c, cid,
            p.copy(
                values = effectiveValues,
                lastConfigHash = configHash,
                lastFullHash = fullHash,
                lastExitAt = now,
                exitCount = p.exitCount + 1,
                lastExitReason = reason
            ),
            sync = true
        )

        val cfgWord = when {
            first -> "首次建档"
            configChanged -> "配置已变更"
            else -> "配置一致"
        }
        val valWord = when {
            first -> "首次建档"
            !fullChanged -> "数值未变"
            else -> "数值演化(tick/对话所致)"
        }
        ProfileAudit.append(
            c,
            "EXIT",
            "对话=$cid 来源=$reason | $cfgWord $valWord | " +
                "cfg ${short(p.lastConfigHash)}→${short(configHash)} " +
                "full ${short(p.lastFullHash)}→${short(fullHash)} " +
                "| 第 ${p.exitCount + 1} 次"
        )
        return Result(configHash, fullHash, configChanged, fullChanged, first, skipped = false)
    }
}

object ProfileAudit {
    private const val PREFS = "yoruprism_profile_audit"
    private const val KEY_LINES = "lines"
    private const val MAX_LINES = 300
    private const val MAX_DETAIL = 500

    @Synchronized
    fun append(c: Context, event: String, detail: String) {
        val p = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val kept = p.getString(KEY_LINES, "")?.lines()?.filter { it.isNotBlank() } ?: emptyList()
        val stamp = java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
            .format(java.util.Date())
        val line = "[$stamp] $event ${detail.take(MAX_DETAIL)}"
        p.edit().putString(KEY_LINES, (kept + line).takeLast(MAX_LINES).joinToString("\n")).commit()
    }

    fun text(c: Context): String =
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_LINES, "") ?: ""

    fun clear(c: Context) {
        c.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY_LINES).apply()
    }
}
