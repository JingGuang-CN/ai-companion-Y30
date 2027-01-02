package com.y30.app.net

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

/**
 * 一次请求的 token 计量，来自 OpenAI 兼容接口响应里的 `usage` 对象。
 *
 * - `prompt_tokens` / `completion_tokens`：各家通用；
 * - `prompt_cache_hit_tokens` / `prompt_cache_miss_tokens`：DeepSeek 独有，
 *   直接对应「稳定前缀缓存命中了多少」——仪表盘里命中率的原始数据；
 * - OpenAI 风格没有这对字段时，回落读 `prompt_tokens_details.cached_tokens`，
 *   并把 miss 推算为 prompt − cached。
 */
data class LlmUsage(
    val promptTokens: Long,
    val completionTokens: Long,
    val cacheHitTokens: Long = 0,
    val cacheMissTokens: Long = 0
) {
    /** 服务端是否给出了缓存明细；false 时命中率显示为「—」而不是 0%。 */
    val hasCacheFields: Boolean get() = cacheHitTokens > 0 || cacheMissTokens > 0

    companion object {
        /** 从响应根对象解析 `usage`；结构不符合预期返回 null（绝不伪造数据）。 */
        fun from(root: JsonObject?): LlmUsage? {
            val u = root?.get("usage")?.jsonObject ?: return null
            fun n(key: String): Long = u[key]?.jsonPrimitive?.longOrNull ?: 0L
            val prompt = n("prompt_tokens")
            val completion = n("completion_tokens")
            if (prompt <= 0 && completion <= 0) return null
            val hit = n("prompt_cache_hit_tokens")
            val miss = n("prompt_cache_miss_tokens")
            if (hit > 0 || miss > 0) return LlmUsage(prompt, completion, hit, miss)
            // OpenAI 风格回落：cached_tokens 存在时推算 miss
            val cached = u["prompt_tokens_details"]?.jsonObject
                ?.get("cached_tokens")?.jsonPrimitive?.longOrNull ?: 0L
            return if (cached > 0) LlmUsage(prompt, completion, cached, (prompt - cached).coerceAtLeast(0))
            else LlmUsage(prompt, completion)
        }
    }
}
