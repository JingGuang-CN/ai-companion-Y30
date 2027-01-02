package com.yoruprism.app.tts

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.speech.tts.TextToSpeech
import android.util.Log
import com.k2fsa.sherpa.onnx.GeneratedAudio
import com.k2fsa.sherpa.onnx.OfflineTts
import com.k2fsa.sherpa.onnx.OfflineTtsConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKittenModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsKokoroModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsMatchaModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsPocketModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsSupertonicModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsVitsModelConfig
import com.k2fsa.sherpa.onnx.OfflineTtsZipVoiceModelConfig
import com.yoruprism.app.data.AudioStore
import com.yoruprism.app.data.ProfileOverrides
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale

object Tts {

    private const val PREFS = "yoruprism_settings"
    private const val TAG = "YoruPrismTts"
    private const val MODEL_DIR = "sherpa-tts-zh_en"

    private var appCtx: Context? = null

    private fun ttsOn(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ProfileOverrides.ttsBool(context, "tts_enabled", prefs.getBoolean("tts_enabled", true))
    }

    private fun kukiOn(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ProfileOverrides.ttsBool(
            context, "tts_kuki_enabled", prefs.getBoolean("tts_kuki_enabled", false)
        )
    }

    private fun kukiUrl(context: Context): String {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ProfileOverrides.ttsStr(
            context, "tts_kuki_url", prefs.getString("tts_kuki_url", "") ?: ""
        )
    }

    @Volatile
    private var sherpa: OfflineTts? = null
    @Volatile
    private var sherpaOk = false
    private var playerTrack: AudioTrack? = null

    @Volatile
    private var warmDone = false

    private val loadLock = Any()
    private var loadJob: Job? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private var sysEngine: TextToSpeech? = null
    private var sysReady = false

    val usingNeural: Boolean get() = sherpaOk

    fun init(context: Context) {
        if (appCtx != null) return
        appCtx = context.applicationContext
        ensureStarted()
    }

    private fun buildSherpa(): Boolean {
        val ctx = appCtx ?: return false
        return buildVits(ctx)
    }

    private fun buildVits(ctx: Context): Boolean {
        return try {
            val am = ctx.assets
            if (am.list(MODEL_DIR)?.contains("model.onnx") != true) return false
            val vitsConfig = OfflineTtsVitsModelConfig(
                "$MODEL_DIR/model.onnx",
                "$MODEL_DIR/lexicon.txt",
                "$MODEL_DIR/tokens.txt",
                "",
                "$MODEL_DIR/dict",
                0.667f, 1.0f, 0.8f
            )
            val modelConfig = OfflineTtsModelConfig(
                vitsConfig,
                OfflineTtsMatchaModelConfig(),
                OfflineTtsKokoroModelConfig(),
                OfflineTtsZipVoiceModelConfig(),
                OfflineTtsKittenModelConfig(), OfflineTtsPocketModelConfig(), OfflineTtsSupertonicModelConfig(),
                2, false, "cpu"
            )
            val cfg = OfflineTtsConfig(modelConfig, "", "", 4, 0.0f)
            val engine = OfflineTts(am, cfg)
            val ok = (engine.sampleRate() ?: 0) > 0
            if (ok) sherpa = engine else engine.release()
            Log.d(TAG, "VITS fallback load ok=$ok rate=${engine.sampleRate()}")
            ok
        } catch (e: Throwable) {
            Log.e(TAG, "VITS load failed: ${e.message}", e)
            sherpa = null; false
        }
    }

    private fun ensureStarted() {
        if (sherpaOk) return
        synchronized(loadLock) {
            if (sherpaOk) return
            if (loadJob == null) {
                loadJob = scope.launch { sherpaOk = buildSherpa() }
            }
        }
    }

    private suspend fun awaitNeural(): Boolean {
        ensureStarted()
        loadJob?.join()
        return sherpaOk
    }

    fun speak(context: Context, text: String) {
        if (!ttsOn(context)) return
        val clean = text.trim()
        if (clean.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val rate = ProfileOverrides.ttsFloat(context, "tts_rate", prefs.getFloat("tts_rate", 1.0f))
        val pitch = ProfileOverrides.ttsFloat(context, "tts_pitch", prefs.getFloat("tts_pitch", 1.0f))

        scope.launch {
            val url = kukiUrl(context)
            if (kukiOn(context) && url.isNotBlank()) {
                if (playKuki(clean, url)) return@launch
                DebugLogger.log(DebugLevel.WARN, "YoruPrismTts", "Kuki 服务端不可用/失败，回退本地 TTS")
            }
            if (awaitNeural()) playNeural(clean, rate) else speakSystem(clean, rate, pitch)
        }
    }

    suspend fun synthesizeToFile(context: Context, text: String): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        if (!ttsOn(app)) {
            DebugLogger.log(DebugLevel.INFO, "YoruPrismTts", "[合成] 已跳过：语音朗读总闸关闭")
            return@withContext null
        }
        val clean = text.trim()
        if (clean.isBlank()) return@withContext null
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val t0 = System.currentTimeMillis()
        var engineUsed = "无"
        val cloudUrl = kukiUrl(app)
        val wantKuki = kukiOn(app) && cloudUrl.isNotBlank()
        DebugLogger.log(
            DebugLevel.CALC, "YoruPrismTts",
            "[合成] 开始 文本${clean.length}字 引擎优先=${if (wantKuki) "Kuki($cloudUrl)" else "本地sherpa"} 目标=语音消息"
        )

        if (wantKuki && kukiOn(app)) {
            val tk = System.currentTimeMillis()
            try {
                engineUsed = "Kuki"
                val pcm = KukiTtsClient.synthesize(cloudUrl, clean)
                val dt = System.currentTimeMillis() - tk
                if (pcm != null) {
                    audioSeconds(pcm, KukiTtsClient.sampleRate)?.let { sec ->
                        AudioStore.savePcmWav(app, pcm, KukiTtsClient.sampleRate)?.let { path ->
                            DebugLogger.log(
                                DebugLevel.INFO, "YoruPrismTts",
                                "[合成] 成功 引擎=$engineUsed 耗时${dt}ms 字节${pcm.size / 1024}KB 时长${sec}s → $path"
                            )
                            return@withContext path
                        }
                        DebugLogger.log(DebugLevel.ERROR, "YoruPrismTts", "[合成] Kuki 字节有效但写 wav 失败")
                    }
                } else {
                    DebugLogger.log(DebugLevel.WARN, "YoruPrismTts", "[合成] Kuki 返回空（${dt}ms），回退本地")
                }
            } catch (e: Throwable) {
                DebugLogger.log(DebugLevel.ERROR, "YoruPrismTts", "[合成] Kuki→wav 异常(${System.currentTimeMillis() - tk}ms)：${e.message}")
            }
        }

        if (awaitNeural()) {
            val engine = sherpa ?: return@withContext null
            val speed = ProfileOverrides.ttsFloat(context, "tts_rate", prefs.getFloat("tts_rate", 1.0f)).coerceIn(0.4f, 1.5f)
            val ts = System.currentTimeMillis()
            try {
                engineUsed = "sherpa"
                val audio = engine.generate(clean, 0, speed)
                val samples = audio?.samples
                val sampleRate = audio?.sampleRate ?: 0
                val dt = System.currentTimeMillis() - ts
                if (samples != null && samples.isNotEmpty() && sampleRate > 0) {
                    val bytes = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
                    for (s in samples) bytes.putShort((s.coerceIn(-1f, 1f) * 32767).toInt().toShort())
                    audioSeconds(bytes.array(), sampleRate)?.let { sec ->
                        AudioStore.savePcmWav(app, bytes.array(), sampleRate)?.let { path ->
                            DebugLogger.log(
                                DebugLevel.INFO, "YoruPrismTts",
                                "[合成] 成功 引擎=$engineUsed 耗时${dt}ms 字节${bytes.remaining() / 1024}KB 时长${sec}s → $path"
                            )
                            return@withContext path
                        }
                        DebugLogger.log(DebugLevel.ERROR, "YoruPrismTts", "[合成] sherpa 字节有效但写 wav 失败")
                    }
                }
            } catch (e: Throwable) {
                DebugLogger.log(DebugLevel.ERROR, "YoruPrismTts", "[合成] sherpa→wav 异常(${System.currentTimeMillis() - ts}ms)：${e.message}")
            }
        }
        DebugLogger.log(DebugLevel.WARN, "YoruPrismTts", "[合成] 失败(总耗时${System.currentTimeMillis() - t0}ms) 无可用 TTS 引擎")
        null
    }

    data class Pcm(val bytes: ByteArray, val sampleRate: Int, val engine: String = "本地") {
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Pcm) return false
            return sampleRate == other.sampleRate && bytes.contentEquals(other.bytes)
        }
        override fun hashCode(): Int = 31 * sampleRate + bytes.contentHashCode()
    }

    suspend fun synthesizePcm(context: Context, text: String, preferLocal: Boolean = false): Pcm? =
        withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isBlank()) return@withContext null
        val app = context.applicationContext
        if (!ttsOn(app)) {
            DebugLogger.log(DebugLevel.INFO, "YoruPrismTts", "[通话PCM] 已跳过：语音朗读总闸关闭")
            return@withContext null
        }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        val cloudUrl = kukiUrl(app)
        if (!preferLocal && kukiOn(app) && cloudUrl.isNotBlank()) {
            val pcm = runCatching { KukiTtsClient.synthesize(cloudUrl, clean) }.getOrNull()
            if (pcm != null && pcm.isNotEmpty()) {
                return@withContext Pcm(pcm, KukiTtsClient.sampleRate, "Kuki服务端")
            }
        }

        val cold = !warmDone
        val tWait = System.currentTimeMillis()
        if (!awaitNeural()) return@withContext null
        val waitMs = System.currentTimeMillis() - tWait
        val engine = sherpa ?: return@withContext null
        val speed = ProfileOverrides.ttsFloat(app, "tts_rate", prefs.getFloat("tts_rate", 1.0f)).coerceIn(0.4f, 1.5f)
        try {
            val tInfer = System.currentTimeMillis()
            val audio = engine.generate(clean, 0, speed)
            val inferMs = System.currentTimeMillis() - tInfer
            val samples = audio?.samples
            val sr = audio?.sampleRate ?: 0
            if (samples == null || samples.isEmpty() || sr <= 0) return@withContext null
            val audioSec = samples.size / sr.toFloat()
            DebugLogger.log(
                DebugLevel.CALC, "YoruPrismTts",
                ("本地合成%s：等引擎 ${waitMs}ms + 推理 ${inferMs}ms" +
                    "（%d字 → %.1fs 音频，实时比 %.2f×）")
                    .format(
                        if (cold) "（冷启动）" else "（已热）",
                        clean.length, audioSec,
                        if (audioSec > 0f) inferMs / 1000f / audioSec else 0f
                    )
            )
            warmDone = true
            val bb = ByteBuffer.allocate(samples.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            for (s in samples) bb.putShort((s.coerceIn(-1f, 1f) * 32767).toInt().toShort())
            Pcm(bb.array(), sr, "本地")
        } catch (e: Throwable) {
            Log.e(TAG, "synthesizePcm failed: ${e.message}", e)
            null
        }
    }

    private fun audioSeconds(pcmBytes: ByteArray, sampleRate: Int): Float? =
        if (sampleRate > 0 && pcmBytes.isNotEmpty()) pcmBytes.size / 2f / sampleRate else null

    private fun playKuki(text: String, serverUrl: String): Boolean {
        return try {
            val pcm = KukiTtsClient.synthesize(serverUrl, text) ?: return false
            val ok = playPcm16(pcm, KukiTtsClient.sampleRate)
            if (ok) DebugLogger.log(DebugLevel.INFO, "YoruPrismTts", "Kuki 播放完成")
            else DebugLogger.log(DebugLevel.WARN, "YoruPrismTts", "Kuki PCM 播放失败，回退本地 TTS")
            ok
        } catch (e: Throwable) {
            DebugLogger.log(DebugLevel.ERROR, "YoruPrismTts", "Kuki 播放异常：${e.message}")
            false
        }
    }

    private fun playPcm16(bytes: ByteArray, sampleRate: Int): Boolean {
        if (bytes.isEmpty()) return false
        return try {
            stopPlayback()
            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf, 8192))
                .build()
            playerTrack = track
            track.play()
            val chunkSize = 8192
            var off = 0
            while (off < bytes.size) {
                val n = minOf(chunkSize, bytes.size - off)
                track.write(bytes, off, n, AudioTrack.WRITE_BLOCKING)
                off += n
            }
            track.stop()
            true
        } catch (e: Throwable) {
            Log.e(TAG, "pcm play failed: ${e.message}", e)
            stopPlayback()
            false
        }
    }

    private fun playNeural(text: String, rate: Float) {
        try {
            stopPlayback()
            val engine = sherpa ?: return
            val sid = 0
            val speed = rate.coerceIn(0.4f, 1.5f)
            val audio: GeneratedAudio = engine.generate(text, sid, speed)
            val samples = audio.samples ?: return
            val sampleRate = audio.sampleRate
            if (samples.isEmpty()) return

            val minBuf = AudioTrack.getMinBufferSize(
                sampleRate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val track = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(sampleRate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf, 8192))
                .build()
            playerTrack = track
            track.play()
            val chunk = ShortArray(2048)
            var i = 0
            while (i < samples.size) {
                var n = 0
                while (n < chunk.size && i < samples.size) {
                    val s = samples[i++]
                    chunk[n++] = (s.coerceIn(-1f, 1f) * 32767).toInt().toShort()
                }
                track.write(chunk, 0, n, AudioTrack.WRITE_BLOCKING)
            }
            track.stop()
        } catch (e: Throwable) {
            Log.e(TAG, "sherpa play failed: ${e.message}", e)
            stopPlayback()
        }
    }

    private fun stopPlayback() {
        try {
            playerTrack?.stop()
        } catch (_: Throwable) {
        }
        try {
            playerTrack?.release()
        } catch (_: Throwable) {
        }
        playerTrack = null
    }

    private fun speakSystem(text: String, rate: Float, pitch: Float) {
        ensureSys()
        val e = sysEngine ?: return
        if (!sysReady) return
        e.setSpeechRate(rate.coerceIn(0.5f, 2f))
        e.setPitch(pitch.coerceIn(0.5f, 2f))
        e.speak(text, TextToSpeech.QUEUE_FLUSH, null, "yoruprism-sys")
    }

    private fun ensureSys() {
        val ctx = appCtx ?: return
        if (sysEngine != null) return
        sysEngine = TextToSpeech(ctx) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val lang = sysEngine?.setLanguage(Locale.CHINESE)
                sysReady = lang != TextToSpeech.LANG_MISSING_DATA && lang != TextToSpeech.LANG_NOT_SUPPORTED
            }
        }
    }

    fun shutdown() {
        loadJob?.cancel()
        loadJob = null
        scope.cancel()
        stopPlayback()
        sherpa?.release()
        sherpa = null
        sherpaOk = false
        sysEngine?.shutdown()
        sysEngine = null
        sysReady = false
    }
}
