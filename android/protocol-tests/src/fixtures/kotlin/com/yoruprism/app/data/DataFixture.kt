package com.yoruprism.app.data

import android.content.Context

object ConversationPrefs {
    fun currentId(context: Context): String = "fixture-conversation"
}

object ConversationProfile { const val DOMAIN_PARAM = "param" }

object ProfileV2 {
    fun paramOverride(context: Context, cid: String, key: String): String? = null
    fun isComplete(context: Context, cid: String): Boolean = false
    fun paramPath(key: String): String = key
    fun put(context: Context, cid: String, path: String, value: String) = Unit
    fun remove(context: Context, cid: String, path: String) = Unit
    fun promptSha(content: String): String = content
    fun customPromptEnabled(context: Context, cid: String, sha: String, default: () -> Boolean): Boolean = default()
}

object ProfileOverrides {
    fun rawFor(context: Context, cid: String, domain: String, key: String): String? = null
    fun put(context: Context, cid: String, domain: String, key: String, value: String) = Unit
    fun clear(context: Context, cid: String, domain: String, key: String) = Unit
}

object BuiltinPrompts {
    fun text(key: String): String = key
    fun render(key: String, vararg values: Pair<String, Any>): String = key
}

data class Message(val role: String, val content: String)
fun Message.llmText(): String = content

object PromptPrefs {
    fun disabledIds(context: Context): Set<String> = emptySet()
}

data class Prompt(val id: String, val content: String)
class PromptDao { suspend fun getAllOnce(): List<Prompt> = emptyList() }
class YoruPrismDatabase {
    companion object { fun get(context: Context): YoruPrismDatabase = YoruPrismDatabase() }
    fun promptDao(): PromptDao = PromptDao()
}
