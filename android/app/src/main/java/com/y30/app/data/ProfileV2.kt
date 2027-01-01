package com.y30.app.data

import android.content.Context
import com.y30.app.domain.heartbeat.HeartbeatPrefs
import com.y30.app.memory.MemoryPrefs
import com.y30.app.notify.NotifCapturePrefs
import java.security.MessageDigest

/**
 * 对话档案 v2 —— 一个对话 = 一份完整、独立、可整份复制的配置。
 *
 * ## 为什么不再分「全局 + 覆盖」
 *
 * v1 的语义是「全局值 + 本对话覆盖」，覆盖只在你手动点过保存的地方存在。结果是：
 * 新对话天生裸奔（全继承全局）、改全局会顺带改掉所有没覆盖过的对话、参数页显示的值
 * 与真正生效的值可以长期不一致（实测：全局写了 0.5，生效是覆盖层的 1.5）。
 *
 * v2 改成**整份快照**：创建对话时按预设把当时的全部配置抄一份进档案，此后各改各的。
 * 好处是「你在这个对话里调的，就只属于这个对话」这件事从数据结构上成立，不依赖记得点保存。
 *
 * ## 存储
 *
 * 仍然写在 [ConversationProfile] 的同一份 JSON 里（`v:2` + `cfg`），不新增 SP 文件、不碰 Room：
 * - 键一律是**点分路径**（`character.inject`、`params.hb_peak_hours`、`prompts.keys.gate.system`），
 *   值一律是字符串（"1"/"0"、数字、文本）。加字段不用写迁移，坏值有默认值兜底。
 * - 用扁平而不是嵌套对象：一处 `JSONObject` 往返就能读写任意路径，省掉六层 `optJSONObject` 套娃，
 *   也避免「段名拼错静默变默认值」这类只能靠肉眼发现的 bug。
 *
 * ## 缺键时回落到哪
 *
 * **回落到全局**（不是回落到默认值）。理由：档案只有在该对话被创建/套过预设后才写满；
 * 还没写满的老档案，行为必须与改造前完全一致，否则一次升级会静默改掉所有对话的表现。
 *
 * ## 与 v1 字段的关系
 *
 * `inject` / `whitelistMode` / `whitelist` / `values` / `overrides` 全部保留不动，v2 只**新增** `cfg`。
 * 因此本类可以先落地（P1），随后各读取点逐个改成走 [cfg]（P2），期间不存在「一半新一半旧」的坏状态。
 */
object ProfileV2 {

    const val VERSION = 2

    // ── 预设 ────────────────────────────────────────────────────────────────
    /** 普通对话：情感/记忆/心跳全开。 */
    const val PRESET_COMPANION = "companion"

    /**
     * codex：只回答，不主动。情感注入、L3、tick、记忆、心跳、判定类提示词全关。
     * 但**用户自己写的提示词照常注入**（由 [P_CUSTOM_ENABLED] 单独控制）——
     * codex 关的是「陪伴人格」，不该顺手把用户明确写过的 system prompt 也吞掉。
     */
    const val PRESET_CODEX = "codex"

    /** 用户自己改过、已经不属于任何预设的对话。 */
    const val PRESET_CUSTOM = "custom"

    // ── 情感（与 CharacterStateEngine 的四个开关一一对应）───────────────────
    const val C_INJECT = "character.inject"          // 情感变量文本注入总闸（等于 v1 的 inject）
    const val C_L3 = "character.l3"                  // 每轮调 LLM 产出变量增量（一次 API）
    const val C_TICK = "character.tick"              // 生理变量随真实时间演化
    const val C_BEHAVIOR = "character.behavior"      // 把心理状态折算成文字拼进系统提示
    const val C_HUNGER = "character.hungerHidden"    // 对 AI 隐藏饥饿值

    // ── 记忆 ────────────────────────────────────────────────────────────────
    const val M_ENABLED = "memory.enabled"
    const val M_EVERY = "memory.summaryEvery"
    const val M_TOP = "memory.summaryTop"

    // ── 心跳 / 触达 ─────────────────────────────────────────────────────────
    /** 本对话是否允许 AI 主动开口。**总闸**，与 `params.hb_*` 那些节奏参数是「开关」与「刻度」的关系。 */
    const val H_PROACTIVE = "heartbeat.proactive"
    /** 本对话心跳是否在跑（切走后仍可继续跑，见 P3）。 */
    const val H_ENABLED = "heartbeat.enabled"

    // ── 消息助手 ────────────────────────────────────────────────────────────
    const val N_ENABLED = "notify.enabled"
    const val N_PROACTIVE = "notify.proactive"
    const val N_TO_MEMORY = "notify.toMemory"

    // ── 日志 / 调试 / 诊断 ──────────────────────────────────────────────────
    const val D_LEVEL = "diag.logLevel"
    const val D_OPEN_BOX = "diag.openBox"
    const val D_OVERLAY = "diag.overlay"

    // ── 存储 ────────────────────────────────────────────────────────────────
    const val S_IMAGE_LIMIT = "storage.imageLimit"

    // ── 路径前缀 ────────────────────────────────────────────────────────────
    /** 参数表 31 项：`params.<key>`，key 与 [Y30Params.ParamSpec.key] 完全一致。 */
    const val PREFIX_PARAM = "params."

    /** 内置提示词开关：`prompts.keys.<key>`。缺键回落到 `y30_builtin_prompts` 的全局开关。 */
    const val PREFIX_PROMPT = "prompts.keys."

    /** 自撰提示词开关：`prompts.custom.<sha12>`。缺键回落到 `y30_prompt` 的全局关闭名单。 */
    const val PREFIX_CUSTOM = "prompts.custom."

    /**
     * 自撰提示词**总闸**（按对话）。与 `character.inject` 解耦：
     * 后者只管情感/人格文本，前者只管用户在提示词页亲手写的条目。
     * 缺键 = 开启（保持改造前「普通对话一律注入」的行为）。
     */
    const val P_CUSTOM_ENABLED = "prompts.custom_enabled"

    fun paramPath(key: String): String = PREFIX_PARAM + key
    fun promptPath(key: String): String = PREFIX_PROMPT + key
    fun customPath(sha: String): String = PREFIX_CUSTOM + sha

    // ==================== 读写 ====================

    fun cfg(c: Context, cid: String): Map<String, String> = ConversationProfile.get(c, cid).cfg

    fun preset(c: Context, cid: String): String = ConversationProfile.get(c, cid).preset

    /** 原始字符串；缺键返回 null。 */
    fun raw(c: Context, cid: String, path: String): String? = ConversationProfile.get(c, cid).cfg[path]

    fun str(c: Context, cid: String, path: String, def: String): String = raw(c, cid, path) ?: def

    /** "1" / "true" / "on" 视为真；其余为假。缺键用 [def]。 */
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

    /**
     * 写入时同步标记 `preset = custom`（一次性预设 → 用户自定义）。
     * 用于「用户手动改了一个本来属于预设的值」的场合。
     */
    fun putCustom(c: Context, cid: String, path: String, value: String) {
        ConversationProfile.update(c, cid) { p ->
            p.copy(cfg = p.cfg + (path to value), preset = PRESET_CUSTOM)
        }
    }

    // ==================== 各域便捷读取 ====================

    /** 本对话是否允许主动开口。缺键 = 允许（与改造前「心跳对所有对话一视同仁」一致）。 */
    fun proactive(c: Context, cid: String): Boolean = bool(c, cid, H_PROACTIVE, true)

    /** 情感变量文本是否需要注入（只管人格/情感层，不再连带关闭用户自撰提示词）。 */
    fun inject(c: Context, cid: String): Boolean = bool(c, cid, C_INJECT, ConversationProfile.get(c, cid).inject)

    /** 本对话是否注入用户自撰提示词。缺键 = 开启。 */
    fun customPromptsEnabled(c: Context, cid: String): Boolean = bool(c, cid, P_CUSTOM_ENABLED, true)

    /** 本对话的参数值；未落档返回 null，由 [Y30Params] 继续回落 v1 覆盖层与全局。 */
    fun paramOverride(c: Context, cid: String, key: String): String? = raw(c, cid, paramPath(key))

    /** 内置提示词在本对话是否启用；未落档回落到全局开关 [global]。 */
    fun promptEnabled(c: Context, cid: String, key: String, global: () -> Boolean): Boolean =
        raw(c, cid, promptPath(key))?.let { it == "1" || it.equals("true", true) } ?: global()

    /** 自撰提示词在本对话是否启用；未落档回落到全局 [global]。 */
    fun customPromptEnabled(c: Context, cid: String, sha: String, global: () -> Boolean): Boolean =
        raw(c, cid, customPath(sha))?.let { it == "1" || it.equals("true", true) } ?: global()

    /** 自撰提示词的稳定键：正文的 SHA-256 前 12 位（Room 的 id 会随删除重建而变，内容不会）。 */
    fun promptSha(text: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(text.toByteArray(Charsets.UTF_8))
        return d.joinToString("") { "%02x".format(it) }.take(12)
    }

    // ==================== 预设 ====================

    /**
     * 把 [cid] 写成一份完整预设档案（覆盖已有 cfg）。
     *
     * 参数取自**全局层**而非当前对话的生效值：新对话创建时 `current_id` 可能还停在旧对话上，
     * 若按生效值抄，新对话会莫名继承旧对话的覆盖，正是要消灭的那种漂移。
     *
     * @return 写入后的档案。
     */
    fun applyPreset(c: Context, cid: String, preset: String): ConversationProfile.Profile {
        val codex = preset == PRESET_CODEX
        val cfg = LinkedHashMap<String, String>()

        // 1) 参数 31 项：整份快照，此后本对话独立
        Y30Params.snapshotGlobal(c).forEach { (k, v) -> cfg[paramPath(k)] = v }

        // 2) 情感四个开关（tick / l3 / behavior / hunger）+ 注入总闸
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

        // 3) 记忆
        cfg[M_ENABLED] = if (codex) "0" else if (MemoryPrefs.enabled(c)) "1" else "0"
        cfg[M_EVERY] = MemoryPrefs.summaryEvery(c).toString()
        cfg[M_TOP] = MemoryPrefs.summaryTop(c).toString()

        // 4) 心跳 / 触达
        cfg[H_PROACTIVE] = if (codex) "0" else "1"
        cfg[H_ENABLED] = if (codex) "0" else if (HeartbeatPrefs.enabled(c)) "1" else "0"

        // 5) 消息助手：记录照旧（本地缓存无害），但 codex 里不主动提、不沉淀
        cfg[N_ENABLED] = if (NotifCapturePrefs.enabled(c)) "1" else "0"
        cfg[N_PROACTIVE] = if (codex) "0" else if (NotifCapturePrefs.proactive(c)) "1" else "0"
        cfg[N_TO_MEMORY] = if (codex) "0" else if (NotifCapturePrefs.toMemory(c)) "1" else "0"

        // 6) 日志 / 调试 / 诊断
        cfg[D_LEVEL] = globalLogLevel(c)
        cfg[D_OPEN_BOX] = if (globalCharFlag(c, "open_box", false)) "1" else "0"
        cfg[D_OVERLAY] = if (com.y30.app.ui.components.DebugLogger.overlayOn) "1" else "0"

        // 7) 存储
        cfg[S_IMAGE_LIMIT] = IMAGE_LIMIT_DEFAULT.toString()

        // 8) 提示词：codex 关掉「角色扮演 / 判定 / 记忆」这三类，工具层一条不动。
        //    用户自撰提示词是独立总闸，两种预设都默认开启（codex 不再误杀）。
        cfg[P_CUSTOM_ENABLED] = "1"
        if (codex) {
            codexDisabledPromptKeys().forEach { cfg[promptPath(it)] = "0" }
        }

        return ConversationProfile.update(c, cid, sync = true) { p ->
            p.copy(cfg = cfg, preset = preset)
        }
    }

    /** codex 预设要关掉的内置提示词：判定类 + 记忆 + 主聊天里带人格/记忆/通知色彩的几条。 */
    private fun codexDisabledPromptKeys(): List<String> {
        val perKey = setOf(
            "chat.voice_hint",      // 「像人一样发语音」的表演性指令
            "chat.notif_context",   // 有人找过用户的上下文
            "chat.memory_inject"    // 相关记忆注入模板
        )
        return BuiltinPrompts.all
            .filter { it.group == "判定类" || it.group == "记忆" || it.key in perKey }
            .map { it.key }
    }

    // ==================== 迁移 v1 → v2 ====================

    private const val MIGRATED_FLAG = "migrated_v2"
    private const val IMAGE_LIMIT_DEFAULT = 200

    /**
     * 一次性迁移：把 v1 的 `overrides["param:x"]` 抄进 `cfg["params.x"]`，并把缺的段补齐。
     *
     * 三条纪律：
     * 1. **只补不覆盖** —— 已存在的 cfg 键一律保留，迁移重复执行也不会改动任何已生效的值；
     * 2. **不给没有档案的对话建档** —— 没进过档案页的对话保持「全继承全局」，避免升级瞬间
     *    所有对话一起变成独立副本（那样用户改全局就再也影响不到它们了）；
     * 3. **`overrides` 不动** —— 改造前读覆盖层的代码还在跑，删了会让它们读到全局值。
     */
    fun ensureMigrated(c: Context): Int {
        val sp = ConversationProfile.prefsOf(c)
        if (sp.getBoolean(MIGRATED_FLAG, false)) return 0
        var n = 0
        ConversationProfile.allCids(c).forEach { cid ->
            val p = ConversationProfile.get(c, cid)
            if (p.cfg.isEmpty() && p.overrides.isEmpty()) return@forEach  // 空档案，跳过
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

    /** 补齐缺失的段（用当前全局值），不动已有键。 */
    private fun fillMissing(c: Context, cid: String, p: ConversationProfile.Profile, add: MutableMap<String, String>) {
        Y30Params.snapshotGlobal(c).forEach { (k, v) -> add.putIfAbsent(paramPath(k), v) }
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
        add.putIfAbsent(D_OVERLAY, if (com.y30.app.ui.components.DebugLogger.overlayOn) "1" else "0")
        add.putIfAbsent(S_IMAGE_LIMIT, IMAGE_LIMIT_DEFAULT.toString())
    }

    // ==================== 全局值读取（预设快照的来源）====================

    private fun charPrefs(c: Context) = c.getSharedPreferences("y30_character", Context.MODE_PRIVATE)

    /** 情感引擎的全局开关。默认值与 `CharacterStateEngine` 里的 `getBoolean(..., default)` 严格一致。 */
    private fun globalCharFlag(c: Context, key: String, def: Boolean): Boolean =
        charPrefs(c).getBoolean(key, def)

    private fun globalLogLevel(c: Context): String =
        c.getSharedPreferences("y30_settings", Context.MODE_PRIVATE).getString("log_level", "常规") ?: "常规"

    // ==================== 自检 ====================

    /** 档案是否已成「完整一份」（8 个段都有键）；设置页用来提示「本对话尚未套用预设」。 */
    fun isComplete(c: Context, cid: String): Boolean {
        val m = cfg(c, cid)
        return listOf(C_INJECT, M_ENABLED, H_PROACTIVE, N_ENABLED, D_LEVEL, S_IMAGE_LIMIT)
            .all { it in m } && m.keys.any { it.startsWith(PREFIX_PARAM) }
    }

    /** 供设置页展示：各段的键数。 */
    fun summary(c: Context, cid: String): String {
        val m = cfg(c, cid)
        fun n(p: String) = m.keys.count { it.startsWith(p) }
        return "参数 ${n(PREFIX_PARAM)} · 提示词 ${n(PREFIX_PROMPT) + n(PREFIX_CUSTOM)} · " +
            "情感 ${m.keys.count { it.startsWith("character.") }} · 心跳 ${m.keys.count { it.startsWith("heartbeat.") }}"
    }
}
