package com.y30.app.domain.heartbeat

import android.content.Context
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.Message
import com.y30.app.data.llmText
import com.y30.app.data.PromptPrefs
import com.y30.app.data.ProfileV2
import com.y30.app.data.Y30Database
import com.y30.app.data.Y30Params
import com.y30.app.domain.character.EmotionInjectGate
import com.y30.app.domain.character.CharacterHolder
import com.y30.app.memory.MemorySummarizer
import com.y30.app.net.PlainLlm
import com.y30.app.net.LlmChatMessage
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 第二道门（模型门）+ 生成轮。对应设计文档第四节。
 *
 * 概率门（[HazardRate]）抽中只说明「这一拍有想说话的冲动」。是否真的开口，交给一次模型判断 ——
 * 公式做不到「此刻到底该不该说」这种人性判断（现在凌晨 3 点？对方刚说想静静？我刚连发 3 条没被回？）。
 *
 * 头号敌人是**谄媚**（设计文档第五节）：问 LLM「该不该回」，它默认倾向答「是」，那样这道门就形同虚设。
 * 对策（全部写进提示词）：默认「否」、给「否」正当性、把「否」的理由摆出来、并暴露「答否倾向」参数。
 * 唯一能证伪的方式是日志里的**放行率** —— 故每次判定都记录。
 *
 * 放行后再生成一条 ≤ [Y30Params.HB_MSG_MAX_CHARS] 字的主动消息（以「理由」为引，保证时机与内容同源）。
 */
object ProactiveGate {

    /** 模型门判定结果。 */
    data class Verdict(val allowed: Boolean, val reason: String, val raw: String)

    /**
     * 第一道门抽中后调用：问模型「此刻该不该主动开口」，返回 是/否 + 一句理由。
     * 任何异常/无法解析 → 一律判「否」（保守默认，宁可沉默，不误打扰）。
     */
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
        val denyBias = Y30Params.floatFor(app, cid, Y30Params.HB_DENY_BIAS)
        val system = LlmChatMessage("system", gatePrompt(denyBias))
        val user = LlmChatMessage(
            "user",
            metaText(app, cid, now, idleHours, n, k, mood) + notifSignal(app, cid) + dialogueText(recent)
        )
        // 走轻量通道：不带 21 个工具 schema / tools / tool_choice / reasoning_content / thinking。
        // 带那些东西时模型容易输出解释、思考或工具调用，首行不匹配就被 parse 判否（真机 21/22 判否）。
        val raw = PlainLlm.chat(
            app, listOf(system, user), maxTokens = 80, temperature = 0.0, tag = "GATE",
            usage = com.y30.app.net.AuxModelConfig.GATE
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

    /** 放行后调用：以「理由」为引，生成一句 ≤ 限制字数的主动消息。失败返回空串（上层不落库）。 */
    suspend fun compose(
        app: Context,
        cid: String,
        reason: String,
        recent: List<Message>
    ): String {
        val maxChars = Y30Params.intFor(app, cid, Y30Params.HB_MSG_MAX_CHARS)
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
        // 生成轮同样走轻量通道：这里只需要一句人话，不需要任何工具能力。
        val raw = PlainLlm.chat(
            app, msgs,
            maxTokens = maxOf(160, maxChars * 4), temperature = 0.8, tag = "GATE",
            usage = com.y30.app.net.AuxModelConfig.GATE_COMPOSE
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

    // ==================== 提示词 ====================

    /** 模型门提示词：默认否 + 给否正当性 + 给否依据 + 答否倾向。三档倾向与正文都可在内置提示词页改写。 */
    private fun gatePrompt(denyBias: Float): String {
        val biasKey = when {
            denyBias >= 2f -> "gate.bias_high"
            denyBias >= 0.8f -> "gate.bias_mid"
            else -> "gate.bias_low"
        }
        return BuiltinPrompts.render("gate.system", "bias" to BuiltinPrompts.text(biasKey))
    }

    /** 元状态：模型看不到「现在凌晨 3 点」「我已连发 3 条没被回」，就无从判断。 */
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

    /**
     * 「有人来找过用户」信号：把通知捕获到的他人消息（最近 30 分钟）作为**真实话由**摆给模型门看。
     *
     * 为什么放在这里而不是只放对话上下文：模型门的默认答案是「否」，
     * 若不给它一个具体、可核实的理由，"有人正在等用户回话"这件事实它完全看不到，
     * 主动开口就永远只会是"想刷存在感"。这条信号让"该不该说"有了事实依据。
     *
     * 未授权监听 / 无记录 / 用户关了开关 → 返回空串（零影响）。
     */
    private fun notifSignal(app: Context, cid: String): String {
        if (!com.y30.app.notify.NotifCapturePrefs.enabled(app, cid)) return ""
        // 主动提醒开关：关着时**不把它交给模型门**——用户明确选择"只让我知道，不要主动打扰"，
        // 那么心跳这条主动通道就不该拿它当开口理由（对话内注入是另一条通道，由 ChatViewModel 负责）。
        if (!com.y30.app.notify.NotifCapturePrefs.proactive(app, cid)) return ""
        val brief = try {
            // NotifTools.brief 内部是 Room suspend 查询：这里用 runCatching 兜住异常，
            // 查不到就当没有信号（宁可少一个话由，也不能让心跳循环因为读库失败而中断）。
            kotlinx.coroutines.runBlocking { com.y30.app.tools.NotifTools.brief(app, 30) }
        } catch (e: Exception) {
            ""
        }
        if (brief.isBlank()) return ""
        return "\n\n" + BuiltinPrompts.render("gate.notif_signal", "brief" to brief)
    }

    /** 最近对话（连同 role 标注），供模型把握语境。 */
    private fun dialogueText(recent: List<Message>): String {
        if (recent.isEmpty()) return "\n\n" + BuiltinPrompts.text("gate.dialogue_empty")
        val body = recent.joinToString("\n") { m ->
            val who = if (m.role == "user") "用户" else "你"
            "$who：${m.llmText().replace('\n', ' ').take(120)}"
        }
        return "\n\n" + BuiltinPrompts.text("gate.dialogue_header") + "\n" + body +
            "\n\n" + BuiltinPrompts.text("gate.dialogue_tail")
    }

    /** L2 角色提示词（与打字共用同一批，存在于提示词页且在本对话未关掉的都算）。 */
    private suspend fun activePersona(app: Context, cid: String): String {
        return try {
            val disabled = PromptPrefs.disabledIds(app)
            Y30Database.get(app).promptDao().getAllOnce()
                .filter { it.content.isNotBlank() }
                // 与 ChatViewModel 同一套判据：本对话档案里的开关优先，缺键回落全局名单。
                .filter {
                    ProfileV2.customPromptEnabled(app, cid, ProfileV2.promptSha(it.content)) {
                        it.id !in disabled
                    }
                }
                .joinToString("\n\n") { it.content.trim() }
        } catch (e: Exception) { "" }
    }

    // ==================== 解析 / 清洗 ====================

    /**
     * 解析 `是｜理由` / `否｜理由`。
     *
     * 2026-11-07 放宽：旧实现只认**第一行**以「是」开头，模型一旦先写半句铺垫、
     * 把答案包进代码块、或输出思考标签，就一律「无法解析 → 判否」。真机 22 次判定只放行 1 次，
     * 这一层是重要嫌疑。现在先剥掉思考标签/代码围栏，再在前 5 个非空行里找判定标记。
     * **仍然只有明确出现「是/yes」才放行**，找不到一律保守判否 —— 压谄媚的语义不变。
     */
    fun parse(raw: String): Verdict {
        val cleaned = raw
            .replace(
                Regex(
                    """<\s*(thinking|thought|reasoning|analysis|思考)[^>]*>[\s\S]*?<\s*/\s*\1\s*>""",
                    RegexOption.IGNORE_CASE
                ), ""
            )
            // 只去围栏行，保留围栏内的正文（否则答案包在 ``` 里反而会被整块删掉）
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

    /** 去掉思考标签 / 记忆锚点 / 引号，并按字数上限做保句截断。 */
    private fun tidy(raw: String, maxChars: Int): String {
        var s = MemorySummarizer.stripAnchors(raw)
        s = Regex("""<\s*(thinking|thought|reasoning|analysis|思考)[^>]*>[\s\S]*?<\s*/\s*\1\s*>""", RegexOption.IGNORE_CASE)
            .replace(s, "")
        s = s.trim().trim('"', '“', '”', '「', '」', '\'', '\n', '\r')
        if (s.length > maxChars) {
            // 优先在限长内最后一个句读处截断，其次直接截断（避免把话截在半句更难看）
            val cut = s.take(maxChars)
            val at = cut.indexOfLast { it in "。！？!?…." }
            s = if (at >= maxChars / 3) cut.take(at + 1) else cut
        }
        return s.trim()
    }
}