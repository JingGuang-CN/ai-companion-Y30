package com.yoruprism.app.net

import android.content.Context

data class ApiSettings(
    val baseUrl: String, val apiKey: String = "fixture-key",
    val model: String = "fixture-model", val apiFormat: ApiFormat
) {
    fun usable(): Boolean = true
}

object ApiConfig {
    lateinit var settings: ApiSettings
    fun load(context: Context): ApiSettings = settings
}

data class LlmChatMessage(val role: String, val content: String)

object UsageStats {
    val recorded = mutableListOf<Pair<String, LlmUsage>>()
    fun record(context: Context, tag: String, cid: String, usage: LlmUsage) {
        recorded += tag to usage
    }
}
