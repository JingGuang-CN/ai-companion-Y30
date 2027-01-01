package com.y30.app.tools

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * 供 AI 调用的一类工具。
 *
 * - [name]/[displayName]/[description]：名称、界面展示名、给模型的说明；
 * - [params]：参数名 → 参数说明（用于生成 OpenAI function schema）；
 * - [required]：必填参数名（默认全填）。
 *
 * 工具说明只有这里一份——它就是发给模型的 function schema，不再另存一份可编辑目录：
 * 原来「目录优先、这里兜底」的双份正文，改错地方不生效；误关某条说明还会把工具静默禁用。
 *
 * 新增工具只需在 [ToolRunner] 里描述，并在 `ToolRunner.execute` 里分发执行即可。
 */
class Y30Tool internal constructor(
    val name: String,
    val displayName: String,
    val description: String,
    val params: List<Pair<String, String>> = emptyList(),
    private val required: List<String> = params.map { it.first }
) {
    /** 生成 OpenAI-compatible function 声明的 JSON-schema。 */
    fun functionSchema(): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", name)
            put("description", description)
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    params.forEach { (argName, argDesc) ->
                        put(argName, buildJsonObject {
                            put("type", "string")
                            put("description", argDesc)
                        })
                    }
                })
                if (required.isNotEmpty()) {
                    put("required", buildJsonArray { required.forEach { add(it) } })
                }
            })
        })
    }
}