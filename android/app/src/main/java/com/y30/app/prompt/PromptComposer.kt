package com.y30.app.prompt

import com.y30.app.data.Message
import com.y30.app.data.llmText
import com.y30.app.domain.character.CharacterLabel
import com.y30.app.domain.character.CharacterVariable
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * 提示词编排器 —— **整个 App 里唯一决定「发给模型的提示词长什么样」的地方**。
 *
 * 改造前的链路：168 个 key 散落在 12 个文件里各自拼接，每个 key 又能被全局开关、对话档案、
 * 白名单、正文 SHA 四层覆盖，想知道「这一轮到底发了什么」得同时读十几个文件。
 *
 * 改造后只有三件事：
 * - 文案在 [PromptBook]（固定，不可改）与 [EditablePrompts]（6 条可改口吻）；
 * - 取舍与拼接在本文件（每个入口一个函数，读函数即知全貌）；
 * - 调用方只负责**采集数据**（数据库、参数、记忆检索结果），不再自己拼提示词。
 *
 * 一次主聊天的请求结构（[chat]）：
 * ```
 * system  = [语音标记约定（可改，仅陪伴对话）] + [用户自撰提示词]
 * 工具层  = 由 ApiClient 单独插入：toolSystem() 三段（日期天粒度，整天不变）
 * 历史    = 锚定窗口（TokenScheduler）
 * 最后一条 user 消息末尾 =
 *           【本轮系统状态】抬头
 *           情绪状态块（可改 3 段 + 代码里的分档句）
 *           通知上下文（有他人消息时）
 *           图片索引（有图时）
 *           （当前时间：yyyy-MM-dd HH:mm）
 * ```
 * 别的请求（L3 裁决 / 模型门 / F3 / 记忆 / 视觉 / 通话）各有一个同名函数，均为单次独立调用。
 */
object PromptComposer {

    /** 拼进本轮状态块的一段内容；tag 用于日志与调试展示。 */
    data class Block(val tag: String, val text: String)

    /** 一段对话里的「主聊天 + 状态块」。 */
    data class ChatPrompt(val system: String, val tail: String) {
        val isEmptyTail: Boolean get() = tail.isBlank()
    }

    // ==================== 主聊天 ====================

    /**
     * 主聊天请求的提示词。
     *
     * @param companion     是否陪伴层（语音标记约定只在她「有声音」时发；纯助手 codex 对话不发）
     * @param customPrompts 用户自撰提示词（已按本对话总闸与启用名单筛好，多条用空行连接）；可空
     * @param behavior      情绪状态块（`CharacterBehavior.describe` 的结果；未开启时为空串）
     * @param notifBrief    最近 2 小时内他人消息摘要；空则无通知段
     * @param imageIndex    本对话图片索引（编号 + 速览）；空则无图片段
     * @param now           当前时间，yyyy-MM-dd HH:mm
     */
    fun chat(
        companion: Boolean,
        customPrompts: String,
        behavior: String,
        notifBrief: String,
        imageIndex: String,
        now: String
    ): ChatPrompt {
        val system = buildList {
            if (companion) EditablePrompts.text(EditablePrompts.VOICE_HINT).takeIf { it.isNotBlank() }?.let(::add)
            customPrompts.trim().takeIf { it.isNotBlank() }?.let(::add)
        }.joinToString("\n\n")

        val blocks = buildList {
            behavior.trim().takeIf { it.isNotBlank() }?.let { add(Block("情绪状态", it)) }
            // 通知上下文属于陪伴层：纯助手对话不带
            if (companion) {
                notifBrief.trim().takeIf { it.isNotBlank() }?.let { add(Block("通知上下文", PromptBook.notifContext(it))) }
            }
            imageIndex.trim().takeIf { it.isNotBlank() }?.let { add(Block("图片索引", PromptBook.imageIndex(it))) }
        }
        val tail = buildString {
            if (blocks.isNotEmpty()) {
                append(PromptBook.RUNTIME_TAIL_HEADER).append('\n')
                blocks.forEach { append(it.text).append('\n') }
            }
            append("（当前时间：").append(now).append("）")
        }
        return ChatPrompt(system, tail)
    }

    /** 记忆命中时的 user 消息改写：把「已知相关记忆：…」包在原话前面。未命中原样返回。 */
    fun memoryInject(hits: List<String>, userText: String): String {
        if (hits.isEmpty()) return userText
        return PromptBook.memoryInject(hits.joinToString("\n") { "- $it" }, userText)
    }

    // ==================== 通话 ====================

    /**
     * 电话通话的 system：通话口径 + 用户自撰提示词 + 情绪状态块。
     * @param maxChars 单次回复字数上限（参数：通话回复字数）
     */
    fun phone(maxChars: Int, customPrompts: String, behavior: String): String = buildList {
        EditablePrompts.render(EditablePrompts.PHONE_SYSTEM, "maxChars" to maxChars)
            .takeIf { it.isNotBlank() }?.let(::add)
        customPrompts.trim().takeIf { it.isNotBlank() }?.let(::add)
        behavior.trim().takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString("\n\n")

    // ==================== 工具层 / 视觉 / 杂项 ====================

    /** 工具层 system（前缀 + 总说明 + 自写脚本 API 参考）；日期只到天，保证前缀缓存稳定。 */
    fun toolSystem(today: String): String = PromptBook.toolSystem(today)

    fun visionDescribe(): String = PromptBook.VISION_DESCRIBE

    fun visionInspect(question: String): String = PromptBook.visionInspect(question)

    fun reasoningPlaceholder(): String = PromptBook.REASONING_PLACEHOLDER

    fun imageContextMulti(no: String, desc: String): String = PromptBook.imageContextMulti(no, desc)

    // ==================== 主动消息：模型门 + 生成 ====================

    /**
     * 模型门（第二道门）的 system：默认答否 + 答否依据 + 答否倾向。
     * @param denyBias 参数 HB_DENY_BIAS：≥2 话最少；≥0.8 内敛；其余黏人。
     */
    fun gateSystem(denyBias: Float): String = PromptBook.gateSystem(denyBias)

    /** 模型门的 user 消息：当前状态 + 可选「真实搭话由头」+ 最近对话。 */
    fun gateUser(
        now: Long,
        idleHours: Double,
        pending: Int,
        intimacy: Float,
        mood: Float,
        lastProactiveAt: Long,
        notifBrief: String,
        recent: List<Message>
    ): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.getDefault())
        val week = arrayOf("周日", "周一", "周二", "周三", "周四", "周五", "周六")[
            Calendar.getInstance().apply { timeInMillis = now }.get(Calendar.DAY_OF_WEEK) - 1
        ]
        val lastPro = if (lastProactiveAt <= 0L) "（无记录）"
        else "%.1f 天前".format((now - lastProactiveAt).coerceAtLeast(0L) / 86400000.0)

        val meta = PromptBook.gateMeta(
            time = sdf.format(Date(now)),
            week = week,
            idleHours = "%.1f".format(idleHours),
            pending = pending,
            intimacy = "%.2f".format(intimacy),
            mood = "%+.2f".format(mood),
            lastPro = lastPro
        )
        val signal = notifBrief.takeIf { it.isNotBlank() }?.let { "\n\n" + PromptBook.gateNotifSignal(it) } ?: ""
        val dialogue = if (recent.isEmpty()) {
            "\n\n" + PromptBook.GATE_DIALOGUE_EMPTY
        } else {
            val body = recent.joinToString("\n") { m ->
                val who = if (m.role == "user") "用户" else "你"
                "$who：${m.llmText().replace('\n', ' ').take(120)}"
            }
            "\n\n" + PromptBook.GATE_DIALOGUE_HEADER + "\n" + body + "\n\n" + PromptBook.GATE_DIALOGUE_TAIL
        }
        return meta + signal + dialogue
    }

    /** 放行后生成那句主动消息的 system：用户自撰提示词 + 情绪状态块 + 可改的「主动消息口径」。 */
    fun gateCompose(customPrompts: String, behavior: String, reason: String, maxChars: Int): String = buildList {
        customPrompts.trim().takeIf { it.isNotBlank() }?.let(::add)
        behavior.trim().takeIf { it.isNotBlank() }?.let(::add)
        EditablePrompts.render(EditablePrompts.GATE_COMPOSE, "reason" to reason, "maxChars" to maxChars)
            .takeIf { it.isNotBlank() }?.let(::add)
    }.joinToString("\n\n")

    // ==================== F3 日型判定 ====================

    fun f3System(): String = PromptBook.F3_SYSTEM

    /** F3 的 user 消息；按字符预算截断（ai 截 1/2）。 */
    fun f3User(userText: String, aiText: String, maxChars: Int): String {
        val u = userText.take(maxChars)
        val a = aiText.take(maxChars / 2)
        return PromptBook.f3User(u, a).take(maxChars)
    }

    // ==================== L3 情感裁决 ====================

    /**
     * L3 裁决请求（单条 user 消息）。所有清单都在这里从角色变量表直接生成。
     * 隐藏变量（如 hunger）在饥饿隐藏时既不进「允许调整清单」也不进「当前值」。
     */
    fun l3Prompt(transcript: String, current: Map<String, Float>, hungerHidden: Boolean): String {
        val visibleSpec = CharacterVariable.all
            .filter { it.mutable && !(it.hidden && hungerHidden) }
            .joinToString("、") { d ->
                PromptBook.l3VarSpec(d.name, d.label, d.min.toInt(), d.max.toInt())
            }
        val valueNames = if (hungerHidden) CharacterVariable.JUDGE_VALUE_NAMES
        else CharacterVariable.JUDGE_VALUE_NAMES + "hunger"
        val currentSpec = valueNames
            .mapNotNull { CharacterVariable.def(it) }
            .joinToString(", ") { d ->
                PromptBook.l3Current(d.name, "%.0f".format(current[d.name] ?: 0f))
            }
        val labelSpec = CharacterLabel.entries.joinToString("、") {
            PromptBook.l3Label(it.name, it.label)
        }
        return PromptBook.l3Prompt(
            transcript = transcript,
            currentSpec = currentSpec,
            visibleSpec = visibleSpec,
            labelSpec = labelSpec,
            hungerRule = if (hungerHidden) "" else PromptBook.L3_HUNGER_RULE
        )
    }

    // ==================== 记忆 ====================

    fun memorySummarize(transcript: String): String = PromptBook.memorySummarize(transcript)

    fun memoryExtractFact(userText: String): String = PromptBook.memoryExtractFact(userText)
}
