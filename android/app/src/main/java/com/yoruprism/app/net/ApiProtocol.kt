package com.yoruprism.app.net

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

enum class ApiFormat(val id: String, val label: String) {
    CHAT_COMPLETIONS("chat-completions", "Chat Completions"),
    RESPONSES("responses", "Responses");

    companion object {
        fun from(value: String?): ApiFormat = entries.firstOrNull { it.id == value } ?: CHAT_COMPLETIONS
    }
}

internal data class ApiMessage(
    val content: String = "",
    val toolCalls: JsonArray? = null,
    val thought: String = "",
    val responseOutput: JsonArray? = null
)

/** Converts internal chat history without changing Android's complete-endpoint URL contract. */
internal object ApiProtocol {
    fun request(body: JsonObject, format: ApiFormat): JsonObject {
        if (format == ApiFormat.CHAT_COMPLETIONS) return body
        return buildJsonObject {
            body.forEach { (key, value) ->
                when (key) {
                    "messages", "thinking", "temperature", "stream_options" -> Unit
                    "max_tokens" -> put("max_output_tokens", value)
                    "tools" -> put("tools", buildJsonArray {
                        (value as JsonArray).forEach { schema ->
                            val function = schema.jsonObject.getValue("function").jsonObject
                            add(buildJsonObject {
                                put("type", "function")
                                function.forEach { (name, field) -> put(name, field) }
                                // Existing tools permit optional arguments; Responses defaults to strict schemas.
                                put("strict", false)
                            })
                        }
                    })
                    else -> put(key, value)
                }
            }
            put("store", false)
            put("include", buildJsonArray { add(JsonPrimitive("reasoning.encrypted_content")) })
            put("input", buildJsonArray {
                (body["messages"] as? JsonArray)?.forEach { element ->
                    val message = element.jsonObject
                    val role = message.text("role")
                    val replay = message["response_output"] as? JsonArray
                    when {
                        role == "tool" -> add(buildJsonObject {
                            put("type", "function_call_output")
                            put("call_id", message.text("tool_call_id"))
                            put("output", message.text("content"))
                        })
                        replay != null -> replay.forEach { add(it) }
                        else -> {
                            val calls = message["tool_calls"] as? JsonArray
                            val content = message["content"] ?: JsonPrimitive("")
                            if (content is JsonArray || message.text("content").isNotEmpty() || calls.isNullOrEmpty()) {
                                add(buildJsonObject {
                                    put("role", role)
                                    put("content", responseContent(content, role))
                                })
                            }
                            calls?.forEach { call ->
                                val item = call.jsonObject
                                val function = item.getValue("function").jsonObject
                                add(buildJsonObject {
                                    put("type", "function_call")
                                    put("call_id", item.text("id"))
                                    put("name", function.text("name"))
                                    put("arguments", function.text("arguments"))
                                })
                            }
                        }
                    }
                }
            })
        }
    }

    private fun responseContent(content: JsonElement, role: String): JsonElement {
        if (content !is JsonArray) return content
        return buildJsonArray {
            content.forEach { element ->
                val part = element.jsonObject
                add(buildJsonObject {
                    when (part.text("type")) {
                        "text" -> {
                            put("type", if (role == "assistant") "output_text" else "input_text")
                            put("text", part.text("text"))
                        }
                        "image_url" -> {
                            val image = part.getValue("image_url").jsonObject
                            put("type", "input_image")
                            put("image_url", image.text("url"))
                            image["detail"]?.let { put("detail", it) }
                        }
                        else -> error("Unsupported message content: ${part.text("type")}")
                    }
                })
            }
        }
    }

    fun parse(root: JsonObject, format: ApiFormat): ApiMessage {
        checkError(root)
        if (format == ApiFormat.CHAT_COMPLETIONS) {
            val message = (root["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
                ?.get("message") as? JsonObject ?: error("Model API returned no choices[0].message")
            return ApiMessage(contentText(message["content"]), message["tool_calls"] as? JsonArray, reasoning(message))
        }
        val status = root.text("status")
        check(status.isBlank() || status == "completed") {
            "Responses API: $status (${(root["incomplete_details"] as? JsonObject)?.text("reason").orEmpty()})"
        }
        val output = root["output"] as? JsonArray ?: error("Responses API returned no output array")
        val content = StringBuilder()
        val thought = StringBuilder()
        val calls = buildJsonArray {
            output.forEach { element ->
                val item = element.jsonObject
                when (item.text("type")) {
                    "message" -> content.append(contentText(item["content"]))
                    "reasoning" -> thought.append(contentText(item["summary"]))
                    "function_call" -> {
                        check(item.text("call_id").isNotBlank() && item.text("name").isNotBlank() && item["arguments"] is JsonPrimitive) {
                            "Responses API returned an invalid function call"
                        }
                        add(functionCall(item.text("call_id"), item.text("name"), item.text("arguments")))
                    }
                }
            }
        }
        check(content.isNotEmpty() || calls.isNotEmpty()) { "Responses API returned no text or function calls" }
        return ApiMessage(content.toString(), calls.takeIf { it.isNotEmpty() }, thought.toString(), output)
    }

    fun contentText(content: JsonElement?): String = when (content) {
        is JsonPrimitive -> content.contentOrNull.orEmpty()
        is JsonArray -> content.joinToString("") {
            val part = it.jsonObject
            part.text("text").ifEmpty { part.text("refusal") }
        }
        else -> ""
    }

    fun reasoning(message: JsonObject): String = message.text("reasoning_content")
        .ifEmpty { message.text("reasoning") }
        .ifEmpty { contentText(message["reasoning_details"]) }

    fun checkError(root: JsonObject) {
        (root["error"] as? JsonObject)?.let { error(it.text("message").ifBlank { "Model API returned an error" }) }
    }
}

/** Accumulates both SSE dialects; Responses output is executable only after response.completed. */
internal class ApiStream(private val format: ApiFormat) {
    private val content = StringBuilder()
    private val thought = StringBuilder()
    private val calls = sortedMapOf<Int, JsonObject>()
    private var response: ApiMessage? = null
    private var completed = false
    var usage: LlmUsage? = null
        private set

    fun feed(root: JsonObject): String {
        ApiProtocol.checkError(root)
        if (format == ApiFormat.CHAT_COMPLETIONS) {
            LlmUsage.from(root)?.let { usage = it }
            val choice = (root["choices"] as? JsonArray)?.firstOrNull() as? JsonObject ?: return ""
            val piece = (choice["delta"] ?: choice["message"]) as? JsonObject ?: return ""
            val delta = ApiProtocol.contentText(piece["content"])
            content.append(delta)
            thought.append(ApiProtocol.reasoning(piece))
            (piece["tool_calls"] as? JsonArray)?.forEach { element ->
                val call = element.jsonObject
                val index = call.text("index").toIntOrNull() ?: 0
                val old = calls[index]
                val function = call["function"] as? JsonObject
                val previous = old?.get("function") as? JsonObject
                calls[index] = functionCall(
                    call.text("id").ifEmpty { old?.text("id").orEmpty() },
                    function?.text("name").orEmpty().ifEmpty { previous?.text("name").orEmpty() },
                    previous?.text("arguments").orEmpty() + function?.text("arguments").orEmpty()
                )
            }
            return delta
        }

        when (root.text("type")) {
            "response.output_text.delta", "response.refusal.delta" -> {
                val delta = root.text("delta")
                content.append(delta)
                return delta
            }
            "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> thought.append(root.text("delta"))
            "response.completed" -> {
                val body = root["response"] as? JsonObject ?: error("Responses API returned no response")
                val message = ApiProtocol.parse(body, format)
                val previous = content.toString()
                check(message.content.startsWith(previous)) { "Responses API returned inconsistent final text" }
                content.clear().append(message.content)
                response = message
                completed = true
                LlmUsage.from(body)?.let { usage = it }
                return message.content.removePrefix(previous)
            }
            "response.failed", "response.incomplete", "error" -> {
                val body = root["response"] as? JsonObject ?: root
                ApiProtocol.checkError(body)
                error("Responses API: ${root.text("type")} (${(body["incomplete_details"] as? JsonObject)?.text("reason").orEmpty()})")
            }
        }
        return ""
    }

    fun result(): ApiMessage {
        if (format == ApiFormat.RESPONSES) {
            check(completed) { "Responses stream ended before response.completed" }
            return response!!.let { if (it.thought.isBlank()) it.copy(thought = thought.toString()) else it }
        }
        val toolCalls = JsonArray(calls.values.toList()).takeIf { it.isNotEmpty() }
        return ApiMessage(content.toString(), toolCalls, thought.toString())
    }
}

private fun JsonObject.text(key: String): String = (this[key] as? JsonPrimitive)?.contentOrNull.orEmpty()

private fun functionCall(id: String, name: String, arguments: String): JsonObject = buildJsonObject {
    put("id", id)
    put("type", "function")
    put("function", buildJsonObject {
        put("name", name)
        put("arguments", arguments)
    })
}
