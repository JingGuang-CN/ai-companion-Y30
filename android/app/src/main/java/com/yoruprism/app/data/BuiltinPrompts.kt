package com.yoruprism.app.data

import android.content.Context

data class BuiltinPromptEntry(
    val key: String,
    val group: String,
    val title: String,
    val note: String,
    val defaultText: String,
    val vars: List<String> = emptyList()
)

object BuiltinPrompts {

    private const val PREFS = "yoruprism_builtin_prompts"
    private const val K_TEXT = "text:"
    private const val K_ON = "on:"

    @Volatile
    private var app: Context? = null

    private val index: Map<String, BuiltinPromptEntry> by lazy {
        BuiltinPromptCatalog.ALL.associateBy { it.key }
    }

    val all: List<BuiltinPromptEntry> get() = BuiltinPromptCatalog.ALL

    val groups: List<String> get() = all.map { it.group }.distinct()

    fun init(context: Context) {
        app = context.applicationContext
    }

    private fun prefs() = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun entry(key: String): BuiltinPromptEntry? = index[key]

    fun isEnabled(key: String): Boolean {
        val global = prefs()?.getBoolean(K_ON + key, true) ?: true
        val ctx = app ?: return global
        return ProfileV2.promptEnabled(ctx, ConversationPrefs.currentId(ctx), key) { global }
    }

    fun isEnabledGlobal(key: String): Boolean = prefs()?.getBoolean(K_ON + key, true) ?: true

    fun setEnabled(key: String, on: Boolean) {
        val ctx = app
        val cid = ctx?.let { ConversationPrefs.currentId(it) } ?: return
        if (ProfileV2.isComplete(ctx, cid)) {
            ProfileV2.put(ctx, cid, ProfileV2.promptPath(key), if (on) "1" else "0")
        } else {
            prefs()?.edit()?.putBoolean(K_ON + key, on)?.apply()
        }
    }

    fun isModified(key: String): Boolean = prefs()?.contains(K_TEXT + key) == true

    fun currentText(key: String): String =
        prefs()?.getString(K_TEXT + key, null) ?: entry(key)?.defaultText ?: ""

    fun setText(key: String, value: String?) {
        val ed = prefs()?.edit() ?: return
        if (value == null) ed.remove(K_TEXT + key) else ed.putString(K_TEXT + key, value)
        ed.apply()
    }

    fun reset(key: String) {
        prefs()?.edit()?.remove(K_TEXT + key)?.remove(K_ON + key)?.apply()
    }

    fun resetAll() {
        prefs()?.edit()?.clear()?.apply()
    }

    fun modifiedCount(): Int = all.count { isModified(it.key) }

    fun text(key: String): String = text(key, "")

    fun text(key: String, fallback: String): String {
        val e = entry(key) ?: return fallback
        if (!isEnabled(key)) return ""
        return prefs()?.getString(K_TEXT + key, null) ?: e.defaultText
    }

    fun render(key: String, vararg values: Pair<String, Any?>): String {
        var s = text(key)
        if (s.isEmpty()) return ""
        for ((name, value) in values) {
            s = s.replace("{{$name}}", value?.toString() ?: "")
        }
        return s
    }

    fun missingVars(entry: BuiltinPromptEntry, edited: String): List<String> =
        entry.vars.filter { !edited.contains("{{$it}}") }
}
