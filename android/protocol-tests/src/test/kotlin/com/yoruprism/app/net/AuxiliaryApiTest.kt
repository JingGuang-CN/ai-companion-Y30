package com.yoruprism.app.net

import android.content.Context
import com.sun.net.httpserver.HttpServer
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.domain.heartbeat.F3
import com.yoruprism.app.domain.heartbeat.HeartbeatAudit
import com.yoruprism.app.domain.heartbeat.ProactiveGate
import java.net.InetSocketAddress
import java.util.Collections
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

/** Exercises production F3, GATE, PlainLlm, and parameter code against a loopback HTTP server. */
class AuxiliaryApiTest {
    private lateinit var context: Context
    private lateinit var server: HttpServer
    private val requests = Collections.synchronizedList(mutableListOf<JsonObject>())
    @Volatile private var reply = ""

    @Before fun start() {
        context = Context()
        HeartbeatAudit.events.clear()
        UsageStats.recorded.clear()
        server = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/model") { exchange ->
                requests += Json.parseToJsonElement(exchange.requestBody.bufferedReader().use { it.readText() }).jsonObject
                val bytes = reply.toByteArray(Charsets.UTF_8)
                exchange.responseHeaders.add("Content-Type", "application/json")
                exchange.sendResponseHeaders(200, bytes.size.toLong())
                exchange.responseBody.use { it.write(bytes) }
                exchange.close()
            }
            start()
        }
        configure(ApiFormat.RESPONSES)
    }

    @After fun stop() { server.stop(0) }

    private fun configure(format: ApiFormat) {
        ApiConfig.settings = ApiSettings("http://127.0.0.1:${server.address.port}/model", apiFormat = format)
    }

    private fun response(text: String, status: String = "completed", reason: String = ""): String =
        buildJsonObject {
            put("status", status)
            if (reason.isNotEmpty()) put("incomplete_details", buildJsonObject { put("reason", reason) })
            put("output", buildJsonArray {
                add(buildJsonObject {
                    put("type", "message")
                    put("content", buildJsonArray {
                        add(buildJsonObject { put("type", "output_text"); put("text", text) })
                    })
                })
            })
            put("usage", buildJsonObject { put("input_tokens", 20); put("output_tokens", 16) })
        }.toString()

    private fun chatResponse(text: String): String = buildJsonObject {
        put("choices", buildJsonArray {
            add(buildJsonObject { put("message", buildJsonObject { put("content", text) }) })
        })
    }.toString()

    private suspend fun gate(): ProactiveGate.Verdict =
        ProactiveGate.decide(context, "fixture-conversation", 0, 1.0, 0, 0.5f, 0f, emptyList())

    private fun assertBudget(expected: Int) {
        val request = requests.last()
        assertEquals(expected.toString(), request["max_output_tokens"]?.jsonPrimitive?.content)
        assertFalse("max_tokens" in request)
        assertFalse("thinking" in request)
        assertFalse("temperature" in request)
    }

    @Test fun responsesDefaultBudgetReachesF3GateAndOtherAuxiliaryCallers() = runBlocking {
        // The main conversation limit does not constrain auxiliary reasoning.
        YoruPrismParams.set(context, YoruPrismParams.MODEL_MAX_TOKENS, 60f)
        reply = response("{\"restday\":true,\"date\":\"2027-01-02\"}")
        assertEquals(true, F3.judge(context, "今天放假").restDay)
        assertBudget(4096)
        reply = response("是｜可以问候")
        assertTrue(gate().allowed)
        assertBudget(4096)
        assertEquals("是｜可以问候", PlainLlm.chat(context, listOf(LlmChatMessage("user", "test")), maxTokens = 1))
        assertBudget(4096)
        assertEquals(3, requests.size)
    }

    @Test fun f3SkipsIncompleteOutputAndRecoversAfterBudgetIncrease() = runBlocking {
        YoruPrismParams.set(context, YoruPrismParams.AUX_RESPONSES_MAX_TOKENS, 16f)
        // Even valid-looking partial JSON must never become a day-type override.
        val text = "{\"restday\":true,\"date\":\"2027-01-02\"}"
        reply = response(text, "incomplete", "max_output_tokens")
        val incomplete = F3.judge(context, "今天放假")
        assertFalse(incomplete.ok)
        assertNull(incomplete.restDay)
        assertTrue(incomplete.reason.contains("max_output_tokens"))
        assertBudget(16)
        assertEquals(listOf("F3"), UsageStats.recorded.map { it.first })
        assertEquals(1, requests.size)

        YoruPrismParams.set(context, YoruPrismParams.AUX_RESPONSES_MAX_TOKENS, 8192f)
        reply = response(text)
        val completed = F3.judge(context, "今天放假")
        assertTrue(completed.ok)
        assertEquals(true, completed.restDay)
        assertBudget(8192)
        assertEquals(2, requests.size)
    }

    @Test fun gateDeniesIncompleteOutputAndRecoversAfterBudgetIncrease() = runBlocking {
        YoruPrismParams.set(context, YoruPrismParams.AUX_RESPONSES_MAX_TOKENS, 16f)
        reply = response("是｜可以问候", "incomplete", "max_output_tokens")
        val incomplete = gate()
        assertFalse(incomplete.allowed)
        assertEquals("", incomplete.raw)
        assertTrue("GATE_CALL_FAIL" in HeartbeatAudit.events)
        assertFalse("GATE_RAW" in HeartbeatAudit.events)
        assertBudget(16)
        assertEquals(listOf("GATE"), UsageStats.recorded.map { it.first })
        assertEquals(1, requests.size)

        YoruPrismParams.set(context, YoruPrismParams.AUX_RESPONSES_MAX_TOKENS, 8192f)
        reply = response("是｜可以问候")
        assertTrue(gate().allowed)
        assertBudget(8192)
        assertEquals(2, requests.size)
    }

    @Test fun malformedAndOtherIncompleteResponsesNeverRetryOrProvideVerdicts() = runBlocking {
        for (body in listOf(
            "not json", "{\"error\":{\"message\":\"unavailable\"}}",
            response("是", "failed"), response("是", "in_progress"),
            response("是", "incomplete", "content_filter")
        )) {
            reply = body
            val before = requests.size
            assertFalse(F3.judge(context, "test").ok)
            assertFalse(gate().allowed)
            assertEquals(before + 2, requests.size)
        }
    }

    @Test fun chatCompletionsKeepsOriginalF3GateAndPlainLimits() = runBlocking {
        configure(ApiFormat.CHAT_COMPLETIONS)
        YoruPrismParams.set(context, YoruPrismParams.AUX_RESPONSES_MAX_TOKENS, 8192f)
        reply = chatResponse("{\"restday\":false}")
        assertEquals(false, F3.judge(context, "今天上课").restDay)
        assertEquals("60", requests.last()["max_tokens"]?.jsonPrimitive?.content)
        reply = chatResponse("是｜可以问候")
        assertTrue(gate().allowed)
        assertEquals("80", requests.last()["max_tokens"]?.jsonPrimitive?.content)
        PlainLlm.chat(context, listOf(LlmChatMessage("user", "test")), maxTokens = 240)
        assertEquals("240", requests.last()["max_tokens"]?.jsonPrimitive?.content)
        requests.forEach {
            assertTrue("thinking" in it)
            assertTrue("temperature" in it)
            assertFalse("max_output_tokens" in it)
        }
    }

    @Test fun auxiliaryParameterSupportsSavingResetAndSnapshots() {
        val spec = YoruPrismParams.AUX_RESPONSES_MAX_TOKENS
        assertTrue(spec in YoruPrismParams.all)
        assertEquals(4096, YoruPrismParams.int(context, spec))
        YoruPrismParams.set(context, spec, 8192f)
        assertEquals(8192, YoruPrismParams.int(context, spec))
        assertEquals("8192", YoruPrismParams.snapshot(context)[spec.key])
        assertEquals("8192", YoruPrismParams.snapshotGlobal(context)[spec.key])
        YoruPrismParams.set(context, spec, 0f)
        assertEquals(16, YoruPrismParams.int(context, spec))
        YoruPrismParams.set(context, spec, Float.MAX_VALUE)
        assertEquals(32000, YoruPrismParams.int(context, spec))
        YoruPrismParams.reset(context, spec)
        assertEquals(4096, YoruPrismParams.int(context, spec))
    }
}
