package com.yoruprism.app.tts

import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

object KukiTtsClient {

    private const val TAG = "YoruPrismKuki"

    private fun rec(level: DebugLevel, msg: String) = DebugLogger.log(level, TAG, msg)

    private const val CHARACTER = "YUKI"
    private const val LANGUAGE = "Hybrid-Chinese-English"
    private const val SERVER_MODEL_DIR = "D:\\ai-companion-k70\\ai-companion-k70\\src-tauri\\assets\\genie-tts\\yuki"
    private const val REF_AUDIO_PATH =
        "D:\\ai-companion-Y10\\app\\src-tauri\\assets\\plugins\\genie-tts\\assets\\reference\\yuki_high.wav"
    private const val REF_AUDIO_TEXT = "娜塔莎姐姐说，克拉拉也是医生呢，是机器伙伴的医生"

    val sampleRate = 32000
    val channels = 1

    @Volatile
    private var refReady = false

    fun synthesize(serverUrl: String, text: String): ByteArray? {
        val base = serverUrl.trim().trimEnd('/')
        if (base.isEmpty()) return null
        val clean = text.trim()
        if (clean.isEmpty()) return null

        val t0 = System.currentTimeMillis()
        rec(DebugLevel.INFO, "Kuki 合成请求 → $base/tts（${clean.length} 字）")
        try {
            if (!refReady && !prepare(base)) return null

            var out = ttsOnce(base, clean) ?: return null
            if (out.code == 404) {
                rec(DebugLevel.WARN, "tts 404（参考音频状态丢失），重置并重试一次")
                refReady = false
                if (!prepare(base)) return null
                out = ttsOnce(base, clean) ?: return null
            }
            if (out.pcm == null) {
                rec(DebugLevel.WARN, "Kuki 结果(HTTP ${out.code}) 无 PCM，回退本地 TTS")
                return null
            }
            rec(DebugLevel.INFO,
                "Kuki 合成成功：${out.pcm!!.size / 1024}KB（${(System.currentTimeMillis() - t0)}ms）")
            return out.pcm
        } catch (e: Throwable) {
            rec(DebugLevel.ERROR, "Kuki synthesize 异常：${e.message}")
            return null
        }
    }

    private class TtsOutcome(val code: Int, val pcm: ByteArray?)

    private fun ttsOnce(base: String, clean: String): TtsOutcome? {
        val conn = post(base + "/tts", buildJson(
            "character_name" to CHARACTER,
            "text" to clean,
            "split_sentence" to false,
        )) ?: return null
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                rec(DebugLevel.WARN, "Kuki /tts http=$code")
                return TtsOutcome(code, null)
            }
            val out = ByteArrayOutputStream()
            conn.inputStream.buffered().use { ins ->
                val buf = ByteArray(8192)
                while (true) {
                    val n = ins.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            val pcm = out.toByteArray()
            return TtsOutcome(code, if (pcm.isNotEmpty()) pcm else null)
        } finally {
            conn.disconnect()
        }
    }

    private fun prepare(base: String): Boolean {
        try {
            val c1 = post(base + "/load_character", buildJson(
                "character_name" to CHARACTER,
                "onnx_model_dir" to SERVER_MODEL_DIR,
                "language" to LANGUAGE,
            ))
            if (c1 == null) return false
            val ok1 = c1.responseCode in 200..299
            c1.disconnect()
            if (!ok1) {
                rec(DebugLevel.WARN, "Kuki load_character http=${c1.responseCode}")
                return false
            }

            val c2 = post(base + "/set_reference_audio", buildJson(
                "character_name" to CHARACTER,
                "audio_path" to REF_AUDIO_PATH,
                "audio_text" to REF_AUDIO_TEXT,
                "language" to LANGUAGE,
            ))
            if (c2 == null) return false
            val ok2 = c2.responseCode in 200..299
            c2.disconnect()
            if (!ok2) {
                rec(DebugLevel.WARN, "Kuki set_reference_audio http=${c2.responseCode}")
                return false
            }

            refReady = true
            rec(DebugLevel.INFO, "Kuki prepare 完成（角色 + 参考音频就绪）")
            return true
        } catch (e: Throwable) {
            rec(DebugLevel.ERROR, "Kuki prepare 异常：${e.message}")
            return false
        }
    }

    private fun post(url: String, jsonBody: String): HttpURLConnection? = try {
        (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("Accept", "*/*")
            connectTimeout = 4000
            readTimeout = 120_000
            outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
        }
    } catch (e: Throwable) {
        rec(DebugLevel.WARN, "POST $url 失败：${e.message}")
        null
    }

    private fun buildJson(vararg pairs: Pair<String, Any>): String =
        pairs.joinToString(",", "{", "}") { (k, v) ->
            val vs = when (v) {
                is String -> "\"${escape(v)}\""
                is Boolean -> v.toString()
                is Number -> v.toString()
                else -> "\"$v\""
            }
            "\"$k\":$vs"
        }

    private fun escape(s: String): String = buildString {
        for (c in s) {
            when (c) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                '\b' -> append("\\b")
                '\u000C' -> append("\\f")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (c.code < 0x20) append("\\u%04x".format(c.code)) else append(c)
            }
        }
    }
}
