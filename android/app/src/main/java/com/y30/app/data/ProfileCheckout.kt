package com.y30.app.data

import android.content.Context
import java.security.MessageDigest
import java.util.Locale

/**
 * 退出对话时的「结算」：采集数值 + 配置 → 规范化 → SHA-256 → 与上次对比 → 写审计日志。
 *
 * 两个哈希分开算，是因为它们的语义不同：
 * - [configHash] 只覆盖配置（注入开关、提示词白名单、各域覆盖值、生效参数），
 *   退出之间没改设置就应该完全一致 —— **这才是「对比」真正要盯的东西**。
 * - [fullHash] = configHash + 26 变量数值快照。数值会被 tick 按真实时间持续演化，
 *   所以每次退出几乎必然不同，这属于正常演化而不是篡改，日志里会单独标注。
 *
 * 刻意不进哈希的内容：时间戳、退出次数、随机数、API 密钥、日志正文。
 * 前两者会让"什么都没改"也报差异；密钥不进哈希是为了不把敏感值写进可导出的日志。
 */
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

    /** 数值快照规范化：按变量名排序 + 定点两位小数，消除顺序与浮点尾差。 */
    fun canonicalValues(serialized: String): String {
        if (serialized.isBlank()) return ""
        return serialized.split('|').mapNotNull { part ->
            val kv = part.split('=', limit = 2)
            if (kv.size != 2) return@mapNotNull null
            val num = kv[1].toFloatOrNull() ?: return@mapNotNull null
            kv[0].trim() to String.format(Locale.US, "%.2f", num)
        }.sortedBy { it.first }.joinToString("\n") { "${it.first}=${it.second}" }
    }

    /** 生成确定性配置文本。所有 map 先排序、浮点用 Locale.US 定点，保证跨语言环境一致。 */
    fun canonicalConfig(c: Context, cid: String, p: ConversationProfile.Profile): String {
        val lines = mutableListOf<String>()
        lines += "schema=1"
        lines += "inject=${p.inject}"
        lines += if (p.whitelistMode) {
            "prompts=" + p.whitelist.sorted().joinToString(",")
        } else "prompts=*"

        // 覆盖值本体
        p.overrides.toSortedMap().forEach { (k, v) -> lines += "override:$k=$v" }

        // 参数调整 / 多轮对话：记录生效值（已含按对话覆盖）
        for (spec in Y30Params.all) {
            lines += "param:${spec.key}=" + String.format(Locale.US, "%.4f", Y30Params.value(c, spec))
        }

        // API 配置（只取非敏感字段；密钥不进哈希也不进日志）
        val api = c.getSharedPreferences("y30_api", Context.MODE_PRIVATE)
        lines += "api:base_url=" + ProfileOverrides.api(c, "base_url", api.getString("base_url", "") ?: "")
        lines += "api:model=" + ProfileOverrides.api(c, "model", api.getString("model", "") ?: "")
        lines += "api:enabled=" + ProfileOverrides.apiBool(c, "enabled", api.getBoolean("enabled", false))
        lines += "api:vision_model=" + ProfileOverrides.api(c, "vision_model", api.getString("vision_model", "") ?: "")
        lines += "api:vision_enabled=" + ProfileOverrides.apiBool(
            c, "vision_enabled", api.getBoolean("vision_enabled", false)
        )

        // TTS
        val st = c.getSharedPreferences("y30_settings", Context.MODE_PRIVATE)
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

        // 脚本启用名单与应用内权限白名单
        lines += "script:enabled_ids=" +
            (ProfileOverrides.enabledScriptIds(c)?.sorted()?.joinToString(",") ?: "*")
        lines += "perm:allowed=" +
            (ProfileOverrides.raw(c, ConversationProfile.DOMAIN_PERM, "allowed")?.takeIf { it.isNotBlank() } ?: "*")

        return lines.sorted().joinToString("\n")
    }

    /**
     * 结算一次「退出」。
     *
     * @param values 调用方传入的当前 26 变量序列化快照；为空时沿用档案里上次的值。
     * @param reason 触发来源（切换对话 / 离开聊天页 / 退到后台），只进日志、不进哈希。
     *
     * 幂等：同一 cid 在 1.5 秒内、且两个哈希都没变化时跳过写日志与计数，
     * 避免「切走对话 → 页面销毁 → onPause」三连触发刷出三条一样的记录。
     */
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
            sync = true   // 退后台/进程即将被杀，必须同步落盘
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

/** 结算审计日志：SharedPreferences 环形文本，一行一条，最多 300 行。 */
object ProfileAudit {
    private const val PREFS = "y30_profile_audit"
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
