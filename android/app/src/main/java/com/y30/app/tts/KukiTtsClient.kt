package com.y30.app.tts

import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Kuki 音源（Genie-TTS 服务端）客户端。
 *
 * 服务端 /tts 返回「裸 PCM：mono / 32000Hz / 16-bit 小端」，【无】RIFF/WAV 头，见 genie TTSPlayer：
 * sample_rate=32000, channels=1, bytes_per_sample=2，回调里 audio_int16.tobytes()。
 *
 * 播放前不需 WAV 头——直接按上述参数喂 AudioTrack 或补一个头即可。
 * 任何错误返回 null → 由 Tts 统一回退本地 sherpa/系统 TTS，绝不外泄异常。
 *
 * 对接 Server.py 端点：
 *   POST /load_character          {character_name, onnx_model_dir, language}
 *   POST /set_reference_audio     {character_name, audio_path, audio_text, language}（首个会话调用一次）
 *   POST /tts                     {character_name, text, split_sentence:false} → 流式 PCM 体
 *
 * 说明：server 侧的 onnx_model_dir / 参考音频路径是服务端内部路径（自建点对点服务，两端共用一份约定）。
 */
object KukiTtsClient {

    private const val TAG = "Y30Kuki"

    /** 统一记日志（写进「日志管理」页缓冲 + 双写 logcat）。 */
    private fun rec(level: DebugLevel, msg: String) = DebugLogger.log(level, TAG, msg)

    // ---- 与 start_genie_server.py 保持一致的服务端约定 ----
    private const val CHARACTER = "YUKI"
    private const val LANGUAGE = "Hybrid-Chinese-English"
    private const val SERVER_MODEL_DIR = "D:\\ai-companion-k70\\ai-companion-k70\\src-tauri\\assets\\genie-tts\\yuki"
    private const val REF_AUDIO_PATH =
        "D:\\ai-companion-Y10\\app\\src-tauri\\assets\\plugins\\genie-tts\\assets\\reference\\yuki_high.wav"
    private const val REF_AUDIO_TEXT = "娜塔莎姐姐说，克拉拉也是医生呢，是机器伙伴的医生"

    // 输出音频格式（与服务端 /tts 约定）
    val sampleRate = 32000
    val channels = 1

    // 角色 + 参考音频端点首次成功后缓存，避免每条朗读都重复 POST。
    // 服务端全局唯一、常驻，进程内无需按会话重建。
    @Volatile
    private var refReady = false

    /**
     * 阻塞式合成。必须在后台线程调用（Tts 已在 IO 协程内）。
     * @return 裸 PCM 字节（mono/32000Hz/16bit），失败返回 null。
     */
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
                // 服务端重启 / 参考音频丢失 → /tts 404：置回缓存并完整重试一次（只重试一次防死循环）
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

    /** /tts 单次请求结果：code 为 HTTP 状态码；pcm 为 200 时的裸 PCM，否则 null。 */
    private class TtsOutcome(val code: Int, val pcm: ByteArray?)

    /** 执行一次 /tts 请求并读取 PCM。200→(200,pcm)；404→(404,null)；其它/网络错→null。 */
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

    /** 首个会话：确保角色已加载 + 参考音频已设。任一失败返回 false（本次不播 Kuki）。 */
    private fun prepare(base: String): Boolean {
        try {
            // 1) 角色加载（服务端启动已 warmup，此调用幂等）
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

            // 2) 参考音频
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

    /** JSON 字符串转义。仅处理 \ 和 " 会漏掉 \n \r \t 等控制字符，
     *  导致 AI 回复含换行时服务端 json_invalid(422)。故全覆盖 toJSONString 规则。 */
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