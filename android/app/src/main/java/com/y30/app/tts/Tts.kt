package com.y30.app.tts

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
import com.y30.app.data.AudioStore
import com.y30.app.data.ProfileOverrides
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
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

/**
 * 应用级 TTS 引擎。
 *
 * 主引擎：sherpa-onnx 离线神经语音（MeloTTS 中英模型，assets 直接推理，无需联网/Python）。
 * 兜底引擎：系统 TextToSpeech（当模型缺失或推理失败时自动降级，保证永远能响）。
 * - 语速：sherpa 的 generate(speed) 直接映射设置里的 rate；系统兜底用 setSpeechRate。
 * - 音调：sherpa VITS 不支持 pitch，仅系统兜底时应用。
 *
 * 注：Genie-TTS 本地引擎因设备内存不足已暂时禁用，如需启用请在 GenieTtsEngine.kt 中手动激活。
 */
object Tts {

    private const val PREFS = "y30_settings"
    private const val TAG = "Y30Tts"
    private const val MODEL_DIR = "sherpa-tts-zh_en"     // 旧 VITS（本地神经引擎）

    private var appCtx: Context? = null

    /**
     * 语音总闸。**所有**合成入口（朗读 / 聊天语音消息 / 通话 PCM）都必须先过这里。
     *
     * 修复前的坑：只有 [speak] 检查 `tts_enabled`，而 [speak] 全项目没有调用者，
     * 真正在跑的 [synthesizeToFile] / [synthesizePcm] 都不检查 —— 关掉朗读照样合成。
     * 读取统一走 [ProfileOverrides]，保证设置页显示值与运行时生效值在同一层。
     */
    private fun ttsOn(context: Context): Boolean {
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        return ProfileOverrides.ttsBool(context, "tts_enabled", prefs.getBoolean("tts_enabled", true))
    }

    /** 云端音源开关/地址也走按对话覆盖层，避免「设置页关了、运行时仍读全局 true」。 */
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

    // sherpa 引擎字段跨线程读写（后台加载 / IO 播放 / 设置页展示），用 @Volatile 保证可见性
    @Volatile
    private var sherpa: OfflineTts? = null
    @Volatile
    private var sherpaOk = false
    private var playerTrack: AudioTrack? = null

    /**
     * 本地引擎是否已经热过一次合成。
     * 用来把"冷启动（含 162MB 模型加载）"和"热态纯推理"分开计时 ——
     * 通话提速排查时必须分清这两者：若冷启动吃掉几秒，那是一次性成本；若热态推理本身就慢，
     * 那缩短句子、减少字数才有意义。仅用于日志，不参与任何逻辑分支。
     */
    @Volatile
    private var warmDone = false

    // 神经引擎只加载一次：单飞锁 + 后台 Job，避免首次点播在主线程加载 162MB 模型导致 ANR
    private val loadLock = Any()
    private var loadJob: Job? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ------ 系统兜底 ------
    private var sysEngine: TextToSpeech? = null
    private var sysReady = false

    /** 当前是否走神经网络引擎（供设置页展示）。 */
    val usingNeural: Boolean get() = sherpaOk

    fun init(context: Context) {
        if (appCtx != null) return
        appCtx = context.applicationContext
        // 后台预载神经引擎：首句朗读更顺滑，且绝不阻塞主线程
        ensureStarted()
    }

    /** 真正加载 sherpa（旧 VITS，只允许在后台协程/IO 线程调用，绝不可触碰主线程）。 */
    private fun buildSherpa(): Boolean {
        val ctx = appCtx ?: return false
        return buildVits(ctx)
    }

    /** 加载 VITS（sherpa-tts-zh_en）。 */
    private fun buildVits(ctx: Context): Boolean {
        return try {
            val am = ctx.assets
            if (am.list(MODEL_DIR)?.contains("model.onnx") != true) return false
            val vitsConfig = OfflineTtsVitsModelConfig(
                "$MODEL_DIR/model.onnx",
                "$MODEL_DIR/lexicon.txt",
                "$MODEL_DIR/tokens.txt",
                "",                          // data_dir 留空：K70/本机复现均证明该模型 data_dir 置空 g2p 才正常
                "$MODEL_DIR/dict",           // dict_dir：jieba 词典目录，中文切词→拼音音素的关键
                0.667f, 1.0f, 0.8f           // noise_scale, length_scale, noise_scale_w（对齐已验证参数）
            )
            val modelConfig = OfflineTtsModelConfig(
                vitsConfig,
                OfflineTtsMatchaModelConfig(),
                OfflineTtsKokoroModelConfig(),   // 参数位置固定，占位（不启用）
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

    /** 单飞启动后台加载（只加载一次），不会阻塞调用线程。
     * App 启动时预载调用；朗读时也会调用以确保引擎已开始加载。
     */
    private fun ensureStarted() {
        if (sherpaOk) return
        synchronized(loadLock) {
            if (sherpaOk) return
            if (loadJob == null) {
                loadJob = scope.launch { sherpaOk = buildSherpa() }
            }
        }
    }

    /** 等神经引擎加载完成（在后台协程中调用，安全）。返回是否可用。 */
    private suspend fun awaitNeural(): Boolean {
        ensureStarted()
        loadJob?.join()
        return sherpaOk
    }

    /**
     * 朗读指定文本，受设置「启用 / 语速 / 音调」约束。
     * 优先神经网络引擎；不可用时降级到系统 TTS。
     */
    fun speak(context: Context, text: String) {
        if (!ttsOn(context)) return
        val clean = text.trim()
        if (clean.isBlank()) return
        val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val rate = ProfileOverrides.ttsFloat(context, "tts_rate", prefs.getFloat("tts_rate", 1.0f))
        val pitch = ProfileOverrides.ttsFloat(context, "tts_pitch", prefs.getFloat("tts_pitch", 1.0f))

        // 全程后台：加载与合成都在 IO 线程，绝不让主线程碰模型（避免首次点播 ANR 被杀）
        scope.launch {
            // Kuki 可选音源：开启并配置了服务器地址 → 先试 Kuki；任何失败回退本地 sherpa/系统
            val url = kukiUrl(context)
            if (kukiOn(context) && url.isNotBlank()) {
                if (playKuki(clean, url)) return@launch
                DebugLogger.log(DebugLevel.WARN, "Y30Tts", "Kuki 服务端不可用/失败，回退本地 TTS")
            }
            if (awaitNeural()) playNeural(clean, rate) else speakSystem(clean, rate, pitch)
        }
    }

    /**
     * 合成一段语音到 WAV 文件（AI 单方语音消息用），不直接播放。
     * 依序尝试：Kuki(Genie 服务端) → 本地 sherpa。返回完整 wav 路径；失败/文本空返回 null。
     * 必须挂起调用（内部切到 IO 线程做网络/神经合成）。
     */
    suspend fun synthesizeToFile(context: Context, text: String): String? = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        // 总闸：关掉「语音朗读」后不再调用任何 TTS 引擎（云端/本地都不试）
        if (!ttsOn(app)) {
            DebugLogger.log(DebugLevel.INFO, "Y30Tts", "[合成] 已跳过：语音朗读总闸关闭")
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
            DebugLevel.CALC, "Y30Tts",
            "[合成] 开始 文本${clean.length}字 引擎优先=${if (wantKuki) "Kuki($cloudUrl)" else "本地sherpa"} 目标=语音消息"
        )

        // 1) Kuki 优先（开启且配了服务器地址）——开盒：逐步记录请求/超时长/结果
        //    再次确认开关：合成期间用户可能刚把云端音源关掉，此刻不该再发那一次请求。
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
                                DebugLevel.INFO, "Y30Tts",
                                "[合成] 成功 引擎=$engineUsed 耗时${dt}ms 字节${pcm.size / 1024}KB 时长${sec}s → $path"
                            )
                            return@withContext path
                        }
                        DebugLogger.log(DebugLevel.ERROR, "Y30Tts", "[合成] Kuki 字节有效但写 wav 失败")
                    }
                } else {
                    DebugLogger.log(DebugLevel.WARN, "Y30Tts", "[合成] Kuki 返回空（${dt}ms），回退本地")
                }
            } catch (e: Throwable) {
                DebugLogger.log(DebugLevel.ERROR, "Y30Tts", "[合成] Kuki→wav 异常(${System.currentTimeMillis() - tk}ms)：${e.message}")
            }
        }

        // 2) 本地 sherpa（float → PCM16 → wav）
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
                                DebugLevel.INFO, "Y30Tts",
                                "[合成] 成功 引擎=$engineUsed 耗时${dt}ms 字节${bytes.remaining() / 1024}KB 时长${sec}s → $path"
                            )
                            return@withContext path
                        }
                        DebugLogger.log(DebugLevel.ERROR, "Y30Tts", "[合成] sherpa 字节有效但写 wav 失败")
                    }
                }
            } catch (e: Throwable) {
                DebugLogger.log(DebugLevel.ERROR, "Y30Tts", "[合成] sherpa→wav 异常(${System.currentTimeMillis() - ts}ms)：${e.message}")
            }
        }
        DebugLogger.log(DebugLevel.WARN, "Y30Tts", "[合成] 失败(总耗时${System.currentTimeMillis() - t0}ms) 无可用 TTS 引擎")
        null
    }

    /** 一段合成好的 16bit 单声道小端 PCM（通话用：只在内存里流转，**不落文件**）。 */
    data class Pcm(val bytes: ByteArray, val sampleRate: Int, val engine: String = "本地") {
        // data class 里带 ByteArray 需要显式实现，否则 equals/hashCode 走引用比较（lint 报错）
        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is Pcm) return false
            return sampleRate == other.sampleRate && bytes.contentEquals(other.bytes)
        }
        override fun hashCode(): Int = 31 * sampleRate + bytes.contentHashCode()
    }

    /**
     * 合成一段语音，**返回内存 PCM**（不写文件、不播放）。
     *
     * 用途：打电话功能需要逐句合成、边合成边播；落文件再读回来既慢又多一次磁盘往返。
     * 引擎顺序与 [synthesizeToFile] 一致：Kuki（开启且配了地址）→ 本地 sherpa。
     *
     * 注意：这里同样受 `tts_enabled` 总闸约束。旧实现刻意跳过开关（理由是「电话不该变哑巴」），
     * 但那正是「关掉语音朗读后仍然调用 TTS」的漏检点之一 —— 现在所有合成入口口径统一：
     * 关掉就不再合成，通话会如实提示无可用语音引擎，而不是偷偷继续跑模型。语速仍跟随 `tts_rate`。
     *
     * @param preferLocal 通话专用：true 时**跳过 Kuki**，直接用手机本地引擎。
     *   理由：Kuki 每句都要"发到服务器→等结果→取回来"，音色好但在电话里会明显慢一拍；
     *   通话最要紧的是出声快，所以默认走本地（见参数「通话优先用手机本地语音引擎」）。
     * @return 失败（无可用引擎 / 合成异常 / 文本空）返回 null，由调用方如实记日志，不假装成功。
     */
    suspend fun synthesizePcm(context: Context, text: String, preferLocal: Boolean = false): Pcm? =
        withContext(Dispatchers.IO) {
        val clean = text.trim()
        if (clean.isBlank()) return@withContext null
        val app = context.applicationContext
        // 总闸前置：关闭朗读后，云端与本地引擎一次都不调用。
        if (!ttsOn(app)) {
            DebugLogger.log(DebugLevel.INFO, "Y30Tts", "[通话PCM] 已跳过：语音朗读总闸关闭")
            return@withContext null
        }
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

        // 1) Kuki 服务端（可选音源；preferLocal 时跳过 → 通话出声更快）
        //    开关与地址统一走覆盖层：关掉云端音源后不再「先试一次再回退本地」。
        val cloudUrl = kukiUrl(app)
        if (!preferLocal && kukiOn(app) && cloudUrl.isNotBlank()) {
            val pcm = runCatching { KukiTtsClient.synthesize(cloudUrl, clean) }.getOrNull()
            if (pcm != null && pcm.isNotEmpty()) {
                return@withContext Pcm(pcm, KukiTtsClient.sampleRate, "Kuki服务端")
            }
        }

        // 2) 本地 sherpa：float 采样 → PCM16 小端字节
        //    冷/热对照探针：分别计时「等引擎加载」与「纯推理」，并算出实时比（推理耗时 ÷ 音频时长）。
        //    实时比 >1 表示合成比音频本身还慢，电话里就是干等；这是判断"该换模型还是该缩短句子"的依据。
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
                DebugLevel.CALC, "Y30Tts",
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

    /** 16bit 单声道 PCM 字节数 → 秒数（音频时长，便于日志审查）。 */
    private fun audioSeconds(pcmBytes: ByteArray, sampleRate: Int): Float? =
        if (sampleRate > 0 && pcmBytes.isNotEmpty()) pcmBytes.size / 2f / sampleRate else null

    // ------ Kuki(Genie 服务端) 播放 ------
    private fun playKuki(text: String, serverUrl: String): Boolean {
        return try {
            val pcm = KukiTtsClient.synthesize(serverUrl, text) ?: return false
            val ok = playPcm16(pcm, KukiTtsClient.sampleRate)
            if (ok) DebugLogger.log(DebugLevel.INFO, "Y30Tts", "Kuki 播放完成")
            else DebugLogger.log(DebugLevel.WARN, "Y30Tts", "Kuki PCM 播放失败，回退本地 TTS")
            ok
        } catch (e: Throwable) {
            DebugLogger.log(DebugLevel.ERROR, "Y30Tts", "Kuki 播放异常：${e.message}")
            false
        }
    }

    /** 将整段 16-bit 小端 PCM 写入 AudioTrack（Kuki 返回的裸 PCM，无 WAV 头）。 */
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

    // ------ 神经网络播放 ------
    private fun playNeural(text: String, rate: Float) {
        try {
            stopPlayback()
            val engine = sherpa ?: return
            val sid = 0
            // MeloTTS 语速范围约 0.3~1.5，clamp 到合理区间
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
            // float → PCM16（ShortArray 供 AudioTrack.WRITE_BLOCKING）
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

    // ------ 系统兜底 ------
    private fun speakSystem(text: String, rate: Float, pitch: Float) {
        ensureSys()
        val e = sysEngine ?: return
        if (!sysReady) return
        e.setSpeechRate(rate.coerceIn(0.5f, 2f))
        e.setPitch(pitch.coerceIn(0.5f, 2f))
        e.speak(text, TextToSpeech.QUEUE_FLUSH, null, "y30-sys")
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
