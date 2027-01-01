package com.y30.app.data

import android.content.Context

/**
 * 一条「内置提示词」的定义。
 *
 * @param key        稳定标识。注入点只认这个 key，用户覆盖值也按它存取；**不要随意改**，改了等于用户之前的编辑失效。
 * @param group      设置页里的分组名。
 * @param title      设置页里显示的名字。
 * @param note       激活时机 / 用途说明，给用户看的。
 * @param defaultText 默认正文（逐字来自改造前的 Kotlin 字面量）。含 `{{占位符}}` 的是模板，
 *                    运行时由 [BuiltinPrompts.render] 替换；用户编辑时保留占位符才会注入对应数据。
 * @param vars       该条支持的占位符名，用于设置页提示与编辑时的完整性检查。
 */
data class BuiltinPromptEntry(
    val key: String,
    val group: String,
    val title: String,
    val note: String,
    val defaultText: String,
    val vars: List<String> = emptyList()
)

/**
 * 内置提示词的读取 / 覆盖层。
 *
 * 背景：改造前所有内置提示词都写死在 Kotlin 里，用户在 App 里看不到也改不了。
 * 这里把它们集中成一张目录（[BuiltinPromptCatalog]），运行时一律经 [text] / [render] 取值：
 * - 用户没改过 → 返回目录里的默认正文，行为与改造前完全一致；
 * - 用户改过   → 返回覆盖正文，保存后立即生效（每次调用都重新读，不需要重启）；
 * - 用户关掉   → 返回空串，该段不再注入请求。
 *
 * 覆盖值存 SharedPreferences 而不是 Room：不涉及数据库 schema 变更，升级安装不会丢，
 * 也不会碰到 `Y30Database` v8 的迁移链。
 *
 * 初始化：由 `Y30App.onCreate()` 调 [init]。若极早期的调用发生在 init 之前（或单测环境），
 * [text] 会退化成默认正文，不会崩、也不会误读成「用户已编辑」。
 */
object BuiltinPrompts {

    private const val PREFS = "y30_builtin_prompts"
    private const val K_TEXT = "text:"
    private const val K_ON = "on:"

    @Volatile
    private var app: Context? = null

    private val index: Map<String, BuiltinPromptEntry> by lazy {
        BuiltinPromptCatalog.ALL.associateBy { it.key }
    }

    /** 全部内置提示词（目录顺序 = 设置页顺序）。 */
    val all: List<BuiltinPromptEntry> get() = BuiltinPromptCatalog.ALL

    /** 分组名，按目录首次出现顺序。 */
    val groups: List<String> get() = all.map { it.group }.distinct()

    fun init(context: Context) {
        app = context.applicationContext
    }

    private fun prefs() = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun entry(key: String): BuiltinPromptEntry? = index[key]

    /**
     * 该条是否注入请求。
     *
     * 读序（v2 起）：本对话档案 `prompts.keys.<key>` → 全局开关 → 默认全开。
     * 缺键回落到**全局**而不是默认值，是为了让老档案与「从没点过档案页的对话」行为完全不变；
     * 也意味着用户改全局开关，对没单独设过这条的对话仍然生效 —— 符合「全局是模板」的直觉。
     */
    fun isEnabled(key: String): Boolean {
        val global = prefs()?.getBoolean(K_ON + key, true) ?: true
        val ctx = app ?: return global
        return ProfileV2.promptEnabled(ctx, ConversationPrefs.currentId(ctx), key) { global }
    }

    /** 全局层开关（设置页「提示词」列表显示用：显示的是这条提示词在全局是否启用）。 */
    fun isEnabledGlobal(key: String): Boolean = prefs()?.getBoolean(K_ON + key, true) ?: true

    fun setEnabled(key: String, on: Boolean) {
        val ctx = app
        val cid = ctx?.let { ConversationPrefs.currentId(it) } ?: return
        // 本对话已成完整档案 → 只改这个对话；否则沿用全局开关
        if (ProfileV2.isComplete(ctx, cid)) {
            ProfileV2.put(ctx, cid, ProfileV2.promptPath(key), if (on) "1" else "0")
        } else {
            prefs()?.edit()?.putBoolean(K_ON + key, on)?.apply()
        }
    }

    /** 用户是否改写过这条。 */
    fun isModified(key: String): Boolean = prefs()?.contains(K_TEXT + key) == true

    /** 当前生效正文（不管开关），供设置页编辑器显示。 */
    fun currentText(key: String): String =
        prefs()?.getString(K_TEXT + key, null) ?: entry(key)?.defaultText ?: ""

    /** 用户改写；传 null 表示恢复默认。空白正文是合法的（用户可能就是想让这段消失）。 */
    fun setText(key: String, value: String?) {
        val ed = prefs()?.edit() ?: return
        if (value == null) ed.remove(K_TEXT + key) else ed.putString(K_TEXT + key, value)
        ed.apply()
    }

    /** 恢复单条默认正文，并顺手把开关打开。 */
    fun reset(key: String) {
        prefs()?.edit()?.remove(K_TEXT + key)?.remove(K_ON + key)?.apply()
    }

    /** 恢复全部内置提示词。 */
    fun resetAll() {
        prefs()?.edit()?.clear()?.apply()
    }

    /** 已改写的条数（设置页显示用）。 */
    fun modifiedCount(): Int = all.count { isModified(it.key) }

    /**
     * 取一条纯文本提示词。被禁用 / 未登记 → 空串（调用点多半是字符串拼接，空串自然消失）。
     */
    fun text(key: String): String = text(key, "")

    /**
     * 带兜底的取值：目录里没登记这个 key 时原样返回 [fallback]。
     * 用于工具 schema —— 新增工具还没来得及登记目录时，不能让它的说明凭空变空。
     */
    fun text(key: String, fallback: String): String {
        val e = entry(key) ?: return fallback
        if (!isEnabled(key)) return ""
        return prefs()?.getString(K_TEXT + key, null) ?: e.defaultText
    }

    /**
     * 取一条模板提示词并替换 `{{name}}` 占位符。
     *
     * 用户若删掉了某个占位符，对应数据就不会注入 —— 这是允许的（用户可能就是想去掉那段），
     * 设置页保存前会给出提醒，这里不擅自把数据追加回去，以保证「所见即所发」。
     */
    fun render(key: String, vararg values: Pair<String, Any?>): String {
        var s = text(key)
        if (s.isEmpty()) return ""
        for ((name, value) in values) {
            s = s.replace("{{$name}}", value?.toString() ?: "")
        }
        return s
    }

    /** 编辑框里被删掉的占位符（用于保存前提醒）。 */
    fun missingVars(entry: BuiltinPromptEntry, edited: String): List<String> =
        entry.vars.filter { !edited.contains("{{$it}}") }
}
