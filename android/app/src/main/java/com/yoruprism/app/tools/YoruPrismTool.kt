package com.yoruprism.app.tools

import com.yoruprism.app.data.BuiltinPrompts
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

class YoruPrismTool internal constructor(
    val name: String,
    val displayName: String,
    val description: String,
    val params: List<Pair<String, String>> = emptyList(),
    private val required: List<String> = params.map { it.first }
) {
    fun functionSchema(): JsonObject = buildJsonObject {
        put("type", "function")
        put("function", buildJsonObject {
            put("name", name)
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
