package com.yoruprism.app.net

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.longOrNull

/** Server-reported usage for Chat Completions and Responses; absent counters remain unknown. */
data class LlmUsage(
    val promptTokens: Long,
    val completionTokens: Long,
    val cacheHitTokens: Long = 0,
    val cacheMissTokens: Long = 0
) {
    /** False leaves the cache hit rate unknown rather than displaying an invented zero. */
    val hasCacheFields: Boolean get() = cacheHitTokens > 0 || cacheMissTokens > 0

    companion object {
        /** Missing or empty usage never creates a dashboard entry. */
        fun from(root: JsonObject?): LlmUsage? {
            val u = root?.get("usage") as? JsonObject ?: return null
            fun n(key: String): Long = (u[key] as? JsonPrimitive)?.longOrNull ?: 0L
            val prompt = if ("input_tokens" in u) n("input_tokens") else n("prompt_tokens")
            val completion = if ("output_tokens" in u) n("output_tokens") else n("completion_tokens")
            if (prompt <= 0 && completion <= 0) return null
            val hit = n("prompt_cache_hit_tokens")
            val miss = n("prompt_cache_miss_tokens")
            if (hit > 0 || miss > 0) return LlmUsage(prompt, completion, hit, miss)
            val details = (u["input_tokens_details"] ?: u["prompt_tokens_details"]) as? JsonObject
            val cached = (details?.get("cached_tokens") as? JsonPrimitive)?.longOrNull
            return if (cached != null) LlmUsage(prompt, completion, cached, (prompt - cached).coerceAtLeast(0))
            else LlmUsage(prompt, completion)
        }
    }
}
