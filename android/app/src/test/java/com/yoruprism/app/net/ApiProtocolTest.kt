package com.yoruprism.app.net

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class ApiProtocolTest {
    private fun obj(value: String): JsonObject = Json.parseToJsonElement(value).jsonObject

    private val toolOutput = """[
        {"type":"reasoning","id":"rs_1","summary":[],"encrypted_content":"opaque-test-value"},
        {"type":"function_call","id":"fc_1","call_id":"call_1","name":"lookup","arguments":"{}"},
        {"type":"function_call","id":"fc_2","call_id":"call_2","name":"lookup","arguments":"{}"}
    ]"""

    private fun completed(text: String = "hello"): JsonObject = obj(
        """{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"""" +
            text + """"}]}],"usage":{"input_tokens":20,"output_tokens":5,"input_tokens_details":{"cached_tokens":8}}}"""
    )

    @Test fun oldSettingsAndChatBodiesRemainCompatible() {
        assertEquals(ApiFormat.CHAT_COMPLETIONS, ApiFormat.from(null))
        assertEquals(ApiFormat.CHAT_COMPLETIONS, ApiFormat.from("unknown"))
        assertEquals(ApiFormat.RESPONSES, ApiFormat.from("responses"))
        val body = obj("""{"model":"test","messages":[{"role":"user","content":"hello"}],"temperature":0.3}""")
        assertSame(body, ApiProtocol.request(body, ApiFormat.CHAT_COMPLETIONS))
        assertEquals("hello", ApiProtocol.parse(obj("""{"choices":[{"message":{"content":"hello"}}]}"""), ApiFormat.CHAT_COMPLETIONS).content)
    }

    @Test fun responsesRequestConvertsImagesToolsAndTokenLimit() {
        val body = ApiProtocol.request(obj("""{
            "model":"test","temperature":0.3,"max_tokens":200,"thinking":{"type":"disabled"},
            "stream":true,"stream_options":{"include_usage":true},
            "messages":[{"role":"user","content":[{"type":"text","text":"look"},
                {"type":"image_url","image_url":{"url":"data:image/jpeg;base64,example","detail":"low"}}]}],
            "tools":[{"type":"function","function":{"name":"lookup","parameters":{"type":"object","properties":{}}}}]
        }"""), ApiFormat.RESPONSES)
        assertEquals("200", body["max_output_tokens"]?.jsonPrimitive?.content)
        assertEquals("false", body["store"]?.jsonPrimitive?.content)
        assertEquals("true", body["stream"]?.jsonPrimitive?.content)
        val content = body.getValue("input").jsonArray[0].jsonObject.getValue("content").jsonArray
        assertEquals("input_text", content[0].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("input_image", content[1].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("data:image/jpeg;base64,example", content[1].jsonObject["image_url"]?.jsonPrimitive?.content)
        assertEquals("low", content[1].jsonObject["detail"]?.jsonPrimitive?.content)
        val tool = body.getValue("tools").jsonArray[0].jsonObject
        assertEquals("lookup", tool["name"]?.jsonPrimitive?.content)
        assertEquals("false", tool["strict"]?.jsonPrimitive?.content)
        for (key in listOf("messages", "max_tokens", "thinking", "temperature", "stream_options", "previous_response_id")) {
            assertFalse(key, key in body)
        }
    }

    @Test fun toolResultsMatchCallIdsAndReplayOriginalOutput() {
        val message = ApiProtocol.parse(obj("""{"status":"completed","output":""" + toolOutput + "}"), ApiFormat.RESPONSES)
        assertEquals(listOf("call_1", "call_2"), message.toolCalls!!.map { it.jsonObject["id"]?.jsonPrimitive?.content })
        val body = ApiProtocol.request(obj("""{"messages":[
            {"role":"assistant","response_output":""" + toolOutput + """},
            {"role":"tool","tool_call_id":"call_1","content":"first"},
            {"role":"tool","tool_call_id":"call_2","content":"second"}
        ]}"""), ApiFormat.RESPONSES)
        val input = body.getValue("input").jsonArray
        assertEquals(message.responseOutput, JsonArray(input.take(3)))
        assertEquals("function_call_output", input[3].jsonObject["type"]?.jsonPrimitive?.content)
        assertEquals("call_1", input[3].jsonObject["call_id"]?.jsonPrimitive?.content)
        assertEquals("call_2", input[4].jsonObject["call_id"]?.jsonPrimitive?.content)
    }

    @Test fun allTextAndRefusalPartsAreRead() {
        val result = ApiProtocol.parse(obj("""{"status":"completed","output":[
            {"type":"message","content":[{"type":"output_text","text":"first"},{"type":"refusal","refusal":" declined"}]},
            {"type":"message","content":[{"type":"output_text","text":" second"}]}
        ]}"""), ApiFormat.RESPONSES)
        assertEquals("first declined second", result.content)
    }

    @Test fun failedIncompleteAndMalformedResponsesNeverExposeTools() {
        for (status in listOf("failed", "incomplete", "in_progress")) {
            assertThrows(IllegalStateException::class.java) {
                val root = JsonObject(mapOf("status" to JsonPrimitive(status), "output" to Json.parseToJsonElement(toolOutput)))
                ApiProtocol.parse(root, ApiFormat.RESPONSES)
            }
        }
        for (json in listOf("""{"status":"completed","output":[]}""", """{"error":{"message":"quota"}}""",
            """{"output":[{"type":"function_call","name":"lookup","arguments":"{}"}]}""")) {
            assertThrows(IllegalStateException::class.java) { ApiProtocol.parse(obj(json), ApiFormat.RESPONSES) }
        }
    }

    @Test fun streamEmitsEachTextDeltaOnceAndReadsFinalUsage() {
        val stream = ApiStream(ApiFormat.RESPONSES)
        assertEquals("hel", stream.feed(obj("""{"type":"response.output_text.delta","delta":"hel"}""")))
        assertEquals("lo", stream.feed(obj("""{"type":"response.output_text.delta","delta":"lo"}""")))
        assertEquals("", stream.feed(obj("""{"type":"response.completed","response":""" + completed() + "}")))
        assertEquals("hello", stream.result().content)
        assertEquals(LlmUsage(20, 5, 8, 12), stream.usage)
    }

    @Test fun completedEventCanSupplyTextMissingFromDeltas() {
        val stream = ApiStream(ApiFormat.RESPONSES)
        stream.feed(obj("""{"type":"response.output_text.delta","delta":"hel"}"""))
        assertEquals("lo", stream.feed(obj("""{"type":"response.completed","response":""" + completed() + "}")))
        assertEquals("hello", stream.result().content)
    }

    @Test fun toolArgumentDeltasDoNotExecuteBeforeCompletion() {
        val stream = ApiStream(ApiFormat.RESPONSES)
        stream.feed(obj("""{"type":"response.output_item.added","output_index":1,"item":{"type":"function_call","call_id":"call_1","name":"lookup","arguments":""}}"""))
        stream.feed(obj("""{"type":"response.function_call_arguments.delta","output_index":1,"delta":"{}"}"""))
        assertThrows(IllegalStateException::class.java) { stream.result() }
        stream.feed(obj("""{"type":"response.completed","response":{"status":"completed","output":""" + toolOutput + "}}"))
        assertEquals(2, stream.result().toolCalls!!.size)
        assertEquals(Json.parseToJsonElement(toolOutput), stream.result().responseOutput)
    }

    @Test fun truncatedFailedAndIncompleteStreamsFail() {
        val truncated = ApiStream(ApiFormat.RESPONSES)
        truncated.feed(obj("""{"type":"response.output_text.delta","delta":"partial"}"""))
        assertThrows(IllegalStateException::class.java) { truncated.result() }
        for (type in listOf("response.failed", "response.incomplete", "error")) {
            assertThrows(IllegalStateException::class.java) {
                ApiStream(ApiFormat.RESPONSES).feed(JsonObject(mapOf("type" to JsonPrimitive(type))))
            }
        }
    }

    @Test fun chatStreamStillMergesToolFragmentsByIndex() {
        val stream = ApiStream(ApiFormat.CHAT_COMPLETIONS)
        stream.feed(obj("""{"choices":[{"delta":{"reasoning_content":"thought","tool_calls":[
            {"index":1,"id":"call_2","function":{"name":"lookup","arguments":"{"}},
            {"index":0,"id":"call_1","function":{"name":"lookup","arguments":"{}"}}
        ]}}]}"""))
        stream.feed(obj("""{"choices":[{"delta":{"tool_calls":[{"index":1,"function":{"arguments":"}"}}]}}]}"""))
        val message = stream.result()
        assertEquals("thought", message.thought)
        assertEquals(listOf("call_1", "call_2"), message.toolCalls!!.map { it.jsonObject["id"]?.jsonPrimitive?.content })
        assertEquals(listOf("{}", "{}"), message.toolCalls.map { it.jsonObject.getValue("function").jsonObject["arguments"]?.jsonPrimitive?.content })
    }

    @Test fun usageHandlesBothDialectsAndZeroCacheHits() {
        assertEquals(LlmUsage(20, 5, 8, 12), LlmUsage.from(completed()))
        assertEquals(LlmUsage(20, 5, 0, 20), LlmUsage.from(obj("""{"usage":{"input_tokens":20,"output_tokens":5,"input_tokens_details":{"cached_tokens":0}}}""")))
        assertEquals(LlmUsage(20, 5, 8, 12), LlmUsage.from(obj("""{"usage":{"prompt_tokens":20,"completion_tokens":5,"prompt_cache_hit_tokens":8,"prompt_cache_miss_tokens":12}}""")))
        assertNull(LlmUsage.from(obj("""{"usage":null}""")))
        assertNull(LlmUsage.from(obj("""{"usage":{}}""")))
    }
}
