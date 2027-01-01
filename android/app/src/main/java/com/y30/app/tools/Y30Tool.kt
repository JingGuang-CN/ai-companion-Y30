package com.y30.app.tools

import com.y30.app.data.BuiltinPrompts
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
 * 新增工具只需在此处描述 + 在 [ToolRunner.execute] 里分发执行即可。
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
            // 文案以「设置 → 提示词 → 内置提示词」为准；用户改过就用改过的，关掉就发空串。
            // 传入的 description 只是目录里没登记这个新工具时的兜底。
            put("description", BuiltinPrompts.text("tool.desc.$name", description))
            put("parameters", buildJsonObject {
                put("type", "object")
                put("properties", buildJsonObject {
                    params.forEach { (argName, argDesc) ->
                        put(argName, buildJsonObject {
                            put("type", "string")
                            put("description", BuiltinPrompts.text("tool.param.$name.$argName", argDesc))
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