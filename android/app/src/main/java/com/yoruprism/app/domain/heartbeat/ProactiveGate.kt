package com.yoruprism.app.domain.heartbeat

import android.content.Context
import com.yoruprism.app.data.BuiltinPrompts
import com.yoruprism.app.data.Message
import com.yoruprism.app.data.llmText
import com.yoruprism.app.data.PromptPrefs
import com.yoruprism.app.data.ProfileV2
import com.yoruprism.app.data.YoruPrismDatabase
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.domain.character.EmotionInjectGate
import com.yoruprism.app.domain.character.CharacterHolder
import com.yoruprism.app.memory.MemorySummarizer
import com.yoruprism.app.net.PlainLlm
import com.yoruprism.app.net.LlmChatMessage
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

object ProactiveGate {

    data class Verdict(val allowed: Boolean, val reason: String, val raw: String)

    suspend fun decide(
        app: Context,
        cid: String,
        now: Long,
        idleHours: Double,
        n: Int,
        k: Float,
        mood: Float,
        recent: List<Message>
    ): Verdict {
        val denyBias = YoruPrismParams.floatFor(app, cid, YoruPrismParams.HB_DENY_BIAS)
        val system = LlmChatMessage("system", gatePrompt(denyBias))
        val user = LlmChatMessage(
            "user",
            metaText(app, cid, now, idleHours, n, k, mood) + notifSignal(app, cid) + dialogueText(recent)
        )
        val raw = PlainLlm.chat(
            app, listOf(system, user), maxTokens = 80, temperature = 0.0, tag = "GATE",
            usage = com.yoruprism.app.net.AuxModelConfig.GATE
        )
        if (raw == null) {
            DebugLogger.log(DebugLevel.ERROR, "GATE", "模型门调用失败（轻量通道无响应），保守判否")
            HeartbeatAudit.append(app, cid, "GATE_CALL_FAIL", "轻量通道无响应/未配置")
            return Verdict(false, "（调用失败，保守判否）", "")
        }
        HeartbeatAudit.append(app, cid, "GATE_RAW", raw.take(300))
        return parse(raw).also {
            HeartbeatAudit.append(app, cid, "GATE_PARSE", "allowed=${it.allowed} reason=${it.reason}")
        }
    }

    suspend fun compose(
        app: Context,
        cid: String,
        reason: String,
        recent: List<Message>
    ): String {
        val maxChars = YoruPrismParams.intFor(app, cid, YoruPrismParams.HB_MSG_MAX_CHARS)
        val persona = activePersona(app, cid)
        val behavior = try {
            EmotionInjectGate.describe(app, cid, CharacterHolder.get(app))
        } catch (e: Exception) { "" }

        val sysText = buildString {
            if (persona.isNotBlank()) append(persona).append("\n\n")
            if (behavior.isNotBlank()) append(behavior).append("\n\n")
            append(BuiltinPrompts.render("gate.compose", "reason" to reason, "maxChars" to maxChars))
        }
        val msgs = mutableListOf(LlmChatMessage("system", sysText))
        msgs += recent.takeLast(6).map { LlmChatMessage(it.role, it.llmText()) }
        val raw = PlainLlm.chat(
            app, msgs,
            maxTokens = maxOf(160, maxChars * 4), temperature = 0.8, tag = "GATE",
            usage = com.yoruprism.app.net.AuxModelConfig.GATE_COMPOSE
        )
        if (raw == null) {
            DebugLogger.log(DebugLevel.ERROR, "GATE", "主动消息生成失败（轻量通道无响应）")
            HeartbeatAudit.append(app, cid, "COMPOSE_FAIL", "轻量通道无响应")
            return ""
        }
        HeartbeatAudit.append(app, cid, "COMPOSE_RAW", raw.take(300))
        return tidy(raw, maxChars).also {
            HeartbeatAudit.append(app, cid, "COMPOSE_TIDY", it.ifBlank { "（清洗后为空）" }.take(200))
        }
    }


    private fun gatePrompt(denyBias: Float): String {
        val biasKey = when {
            denyBias >= 2f -> "gate.bias_high"
            denyBias >= 0.8f -> "gate.bias_mid"
            else -> "gate.bias_low"
        }
        return BuiltinPrompts.render("gate.system", "bias" to BuiltinPrompts.text(biasKey))
    }

    private fun metaText(app: Context, cid: String, now: Long, idleHours: Double, n: Int, k: Float, mood: Float): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val week = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")[
            Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.DAY_OF_WEEK) - 1
        ]
        val lastPro = HeartbeatPrefs.lastProactive(app, cid)
        val lastProDesc = if (lastPro <= 0L) "（无记录）"
            else "%.1f 天前".format((now - lastPro).coerceAtLeast(0L) / 86400000.0)
        return BuiltinPrompts.render(
            "gate.meta",
            "time" to sdf.format(Date(now)),
            "week" to week,
            "idleHours" to "%.1f".format(idleHours),
            "n" to n,
            "k" to "%.2f".format(k),
            "mood" to "%+.2f".format(mood),
            "lastPro" to lastProDesc
        )
    }

    private fun notifSignal(app: Context, cid: String): String {
        if (!com.yoruprism.app.notify.NotifCapturePrefs.enabled(app, cid)) return ""
        if (!com.yoruprism.app.notify.NotifCapturePrefs.proactive(app, cid)) return ""
        val brief = try {
            kotlinx.coroutines.runBlocking { com.yoruprism.app.tools.NotifTools.brief(app, 30) }
        } catch (e: Exception) {
            ""
        }
        if (brief.isBlank()) return ""
        return "\n\n" + BuiltinPrompts.render("gate.notif_signal", "brief" to brief)
    }

    private fun dialogueText(recent: List<Message>): String {
        if (recent.isEmpty()) return "\n\n" + BuiltinPrompts.text("gate.dialogue_empty")
        val body = recent.joinToString("\n") { m ->
            val who = if (m.role == "user") "用户" else "你"
            "$who：${m.llmText().replace('\n', ' ').take(120)}"
        }
        return "\n\n" + BuiltinPrompts.text("gate.dialogue_header") + "\n" + body +
            "\n\n" + BuiltinPrompts.text("gate.dialogue_tail")
    }

    private suspend fun activePersona(app: Context, cid: String): String {
        return try {
            val disabled = PromptPrefs.disabledIds(app)
            YoruPrismDatabase.get(app).promptDao().getAllOnce()
                .filter { it.content.isNotBlank() }
                .filter {
                    ProfileV2.customPromptEnabled(app, cid, ProfileV2.promptSha(it.content)) {
                        it.id !in disabled
                    }
                }
                .joinToString("\n\n") { it.content.trim() }
        } catch (e: Exception) { "" }
    }


    fun parse(raw: String): Verdict {
        val cleaned = raw
            .replace(
                Regex(
                    """<\s*(thinking|thought|reasoning|analysis|思考)[^>]*>[\s\S]*?<\s*/\s*\1\s*>""",
                    RegexOption.IGNORE_CASE
                ), ""
            )
            .replace(Regex("""```[a-zA-Z]*"""), "")
        val line = cleaned.lineSequence()
            .map { it.trim().trim('`', '*', '>', '-', ' ') }
            .filter { it.isNotEmpty() }
            .take(5)
            .firstOrNull { l ->
                l.startsWith("是") || l.startsWith("否") || l.startsWith("不") ||
                    l.startsWith("yes", true) || l.startsWith("no", true)
            } ?: ""
        val allowed = line.startsWith("是") || line.startsWith("yes", true)
        val denied = line.startsWith("否") || line.startsWith("不") || line.startsWith("no", true)
        if (!allowed && !denied) {
            DebugLogger.log(DebugLevel.WARN, "GATE", "模型门输出无法解析，保守判否：${raw.take(60)}")
            return Verdict(false, "（无法解析，保守判否）", raw)
        }
        val reason = line.drop(1).trimStart('｜', '|', '：', ':', ' ', '，', '。').trim()
        return Verdict(allowed, reason.ifBlank { "（未给理由）" }, raw)
    }

    private fun tidy(raw: String, maxChars: Int): String {
        var s = MemorySummarizer.stripAnchors(raw)
        s = Regex("""<\s*(thinking|thought|reasoning|analysis|思考)[^>]*>[\s\S]*?<\s*/\s*\1\s*>""", RegexOption.IGNORE_CASE)
            .replace(s, "")
        s = s.trim().trim('"', '“', '”', '「', '」', '\'', '\n', '\r')
        if (s.length > maxChars) {
            val cut = s.take(maxChars)
            val at = cut.indexOfLast { it in "。！？!?…." }
            s = if (at >= maxChars / 3) cut.take(at + 1) else cut
        }
        return s.trim()
    }
}
