package com.y30.app.stt

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import androidx.core.content.ContextCompat
import com.k2fsa.sherpa.onnx.EndpointConfig
import com.k2fsa.sherpa.onnx.EndpointRule
import com.k2fsa.sherpa.onnx.FeatureConfig
import com.k2fsa.sherpa.onnx.OnlineModelConfig
import com.k2fsa.sherpa.onnx.OnlineRecognizer
import com.k2fsa.sherpa.onnx.OnlineRecognizerConfig
import com.k2fsa.sherpa.onnx.OnlineStream
import com.k2fsa.sherpa.onnx.OnlineTransducerModelConfig
import com.y30.app.data.Y30Params
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

/**
 * 本地语音转文字（STT）。
 *
 * 引擎：sherpa-onnx **流式** zipformer（中英双语），模型随 APK 打包在 assets 里 ——
 * **全程离线、不联网、不上传录音**，也不依赖系统语音服务或搜狗/讯飞之类的第三方输入法。
 *
 * 流程：AudioRecord 采 16kHz 单声道 PCM → 边说边喂给流式识别器 → 实时出字；
 * 模型自己判断「这句话说完了」（端点检测）或到达「单次录音上限」就自动收尾，交给调用方。
 *
 * 音频只存在于内存的一块小缓冲里：不写文件、不留存、不发送。
 */
object Stt {

    private const val TAG = "Y30Stt"
    private const val MODEL_DIR = "sherpa-asr-zh_en"
    private const val SAMPLE_RATE = 16000
    private const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
    private const val DECODER = "decoder-epoch-99-avg-1.onnx"
    private const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"

    private val _status = MutableStateFlow("")
    /** 状态文案；**空串 = 空闲**，非空即表示正在加载模型 / 聆听 / 收尾。UI 以它判断是否在录音。 */
    val status: StateFlow<String> = _status.asStateFlow()

    private val _partial = MutableStateFlow("")
    /** 实时识别到的文字（会不断刷新，供输入框边听边显示）。 */
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var recognizer: OnlineRecognizer? = null
    @Volatile private var loadFailed = false
    @Volatile private var loadedSilenceSec = -1f
    private val loadLock = Any()

    @Volatile private var session: Job? = null
    @Volatile private var stopping = false

    val busy: Boolean get() = session?.isActive == true

    /**
     * 开始一次语音输入。
     * @param onFinal 识别结束（正常收尾）时回调最终文字，空串表示没听清。回调在主线程。
     * @param onError 出错时回调一句人话（无权限 / 模型缺失 / 麦克风被占用等）。回调在主线程。
     * @param callMode 打电话专用：改用 `VOICE_COMMUNICATION` 采集源，配合通话的语音通道播放
     *   可启用平台的**回声消除（AEC）**，避免把 AI 自己的声音识别成用户插话。
     *   聊天语音输入保持默认（`VOICE_RECOGNITION`，不做 AEC，音质更原始）。
     */
    fun start(
        context: Context,
        onFinal: (String) -> Unit,
        onError: (String) -> Unit = {},
        callMode: Boolean = false
    ) {
        if (busy) return
        val ctx = context.applicationContext
        if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            onError("没有麦克风权限，无法语音输入")
            return
        }
        stopping = false
        _partial.value = ""
        _status.value = "正在加载语音模型…"
        session = scope.launch {
            var rec: AudioRecord? = null
            var stream: OnlineStream? = null
            try {
                val engine = ensureRecognizer(ctx)
                if (engine == null) {
                    _status.value = ""
                    withContext(Dispatchers.Main) { onError("本地语音模型不可用（模型文件缺失或加载失败）") }
                    return@launch
                }
                val minBuf = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                // 缓冲给足 400ms：太小会欠载丢音，识别就会断断续续
                val bufBytes = maxOf(minBuf * 2, SAMPLE_RATE / 5 * 2)
                rec = try {
                    AudioRecord(
                        if (callMode) MediaRecorder.AudioSource.VOICE_COMMUNICATION
                        else MediaRecorder.AudioSource.VOICE_RECOGNITION,
                        SAMPLE_RATE,
                        AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufBytes
                    )
                } catch (_: Throwable) {
                    null
                }
                if (rec == null || rec.state != AudioRecord.STATE_INITIALIZED) {
                    runCatching { rec?.release() }
                    _status.value = ""
                    withContext(Dispatchers.Main) { onError("无法打开麦克风（可能被其他应用占用）") }
                    return@launch
                }
                stream = engine.createStream()
                rec.startRecording()
                _status.value = "正在聆听…"
                DebugLogger.log(
                    DebugLevel.INFO, "STT",
                    "开始录音（本地流式模型，音频不出本机，采集源=${if (callMode) "通话(含AEC)" else "语音识别"}）"
                )

                val t0 = System.currentTimeMillis()
                val maxMs = Y30Params.int(ctx, Y30Params.STT_MAX_SEC) * 1000L
                val buf = ShortArray(1600)          // 100ms @16kHz
                var peak = 0f                       // 本段录音的峰值振幅，用于区分「麦克风没收到声」与「模型没出字」
                while (!stopping && System.currentTimeMillis() - t0 < maxMs) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    // 只把真正读到的 n 个点转成 float 喂进去（不能整块传，尾部补零会被当成额外的静音）。
                    val chunk = FloatArray(n)
                    for (i in 0 until n) {
                        val v = buf[i] / 32768f
                        chunk[i] = v
                        val a = if (v < 0f) -v else v
                        if (a > peak) peak = a
                    }
                    // ⚠ 第二个参数是**采样率**，不是采样点数！
                    // 之前传的是 n(=1600)，sherpa 便按「1600Hz 输入」建了个 1600→16000 的重采样器，
                    // 等于把语音拉长 10 倍再识别，结果永远是空字（logcat 里 `in_sample_rate: 1600` 即此证据）。
                    stream.acceptWaveform(chunk, SAMPLE_RATE)
                    while (engine.isReady(stream)) engine.decode(stream)
                    val text = engine.getResult(stream).text.trim()
                    if (text != _partial.value) _partial.value = text
                    // 模型判定「这句话说完了」且已出字 → 自动结束，用户不必再点一次
                    if (text.isNotEmpty() && engine.isEndpoint(stream)) break
                }

                // 收尾：把最后一段音频解完，取最终结果
                _status.value = "正在识别…"
                stream.inputFinished()
                while (engine.isReady(stream)) engine.decode(stream)
                val finalText = engine.getResult(stream).text.trim()
                _partial.value = finalText
                val why = when {
                    stopping -> "用户手动结束"
                    System.currentTimeMillis() - t0 >= maxMs -> "到达单次录音上限"
                    else -> "检测到说话结束"
                }
                DebugLogger.log(
                    DebugLevel.INFO, "STT",
                    "识别结束（$why）：${finalText.length} 字" +
                        "，麦克风峰值 ${"%.3f".format(peak)}" +
                        if (finalText.isBlank()) "（没听清）" else "：${finalText.take(30)}"
                )
                withContext(Dispatchers.Main) { onFinal(finalText) }
            } catch (e: Throwable) {
                // 主动取消（cancel/stop/hangup 打断）不是故障，别报成 ERROR —— 否则日志里天天一条假异常
                if (e !is kotlinx.coroutines.CancellationException && e.message?.contains("cancelled") != true) {
                    DebugLogger.log(DebugLevel.ERROR, "STT", "语音识别异常：${e.message}")
                    withContext(Dispatchers.Main) { onError("语音识别出错：${e.message}") }
                } else {
                    DebugLogger.log(DebugLevel.INFO, "STT", "识别被主动取消")
                }
            } finally {
                runCatching { stream?.release() }
                runCatching { rec?.stop() }
                runCatching { rec?.release() }
                _status.value = ""
            }
        }
    }

    /** 手动结束（把剩余音频解完再出字）。 */
    fun stop() {
        if (!busy) return
        stopping = true
        _status.value = "正在识别…"
    }

    /** 放弃本次识别：立即中断，不回调最终文字。 */
    fun cancel() {
        if (!busy) return
        stopping = true
        session?.cancel()
        session = null
        _status.value = ""
        _partial.value = ""
    }

    // ==================== 模型加载（单飞，只加载一次）====================

    /**
     * 取（必要时加载）识别器。阻塞式，**只允许在 IO 线程调用**。
     * 105MB 的 int8 编码器加载要几秒，所以第一次点麦克风会先显示「正在加载语音模型…」。
     */
    private fun ensureRecognizer(ctx: Context): OnlineRecognizer? {
        val sil = Y30Params.float(ctx, Y30Params.STT_SILENCE_SEC)
        recognizer?.let { if (loadedSilenceSec == sil) return it }
        synchronized(loadLock) {
            recognizer?.let { if (loadedSilenceSec == sil) return it }
            if (loadFailed) return null
            return try {
                // 「说完停顿多久」是烘焙进识别器配置的，用户改过就得重建
                recognizer?.release()
                recognizer = null
                val am = ctx.assets
                if (am.list(MODEL_DIR)?.contains(ENCODER) != true) {
                    loadFailed = true
                    DebugLogger.log(DebugLevel.ERROR, "STT", "assets/$MODEL_DIR 里找不到 $ENCODER")
                    return null
                }
                val r = OnlineRecognizer(am, buildConfig(sil))
                recognizer = r
                loadedSilenceSec = sil
                DebugLogger.log(DebugLevel.INFO, "STT", "语音模型已加载（静音断句 ${sil}s）")
                r
            } catch (e: Throwable) {
                loadFailed = true
                recognizer = null
                DebugLogger.log(DebugLevel.ERROR, "STT", "语音模型加载失败：${e.message}")
                null
            }
        }
    }

    /** 组装识别器配置：zipformer 流式 + 端点检测（端点规则即「静音断句」）。 */
    private fun buildConfig(silenceSec: Float): OnlineRecognizerConfig {
        val featConfig = FeatureConfig(sampleRate = SAMPLE_RATE, featureDim = 80, dither = 0f)
        val transducer = OnlineTransducerModelConfig(
            encoder = "$MODEL_DIR/$ENCODER",
            decoder = "$MODEL_DIR/$DECODER",
            joiner = "$MODEL_DIR/$JOINER"
        )
        val modelConfig = OnlineModelConfig(
            transducer = transducer,
            tokens = "$MODEL_DIR/tokens.txt",
            numThreads = 2,
            debug = false,
            provider = "cpu",
            modelType = "zipformer"
        )
        val endpointConfig = EndpointConfig(
            // rule1/rule2 都严格用用户设定的秒数，不做折半 ——
            // 否则「说完停顿多久结束」填 2.4 秒实际 1.2 秒就断句，参数说明就成了假话。
            rule1 = EndpointRule(false, silenceSec, 0f),
            rule2 = EndpointRule(true, silenceSec, 0f),
            rule3 = EndpointRule(false, 0f, 20f)
        )
        return OnlineRecognizerConfig(
            featConfig = featConfig,
            modelConfig = modelConfig,
            endpointConfig = endpointConfig,
            enableEndpoint = true,
            decodingMethod = "greedy_search"
        )
    }

    // ==================== 自检（不走麦克风，直接喂 WAV）====================

    /**
     * 自检用：把一段 **16kHz / 单声道 / 16bit** 的 WAV 直接喂进同一个识别器，返回识别文本。
     * 用的是与麦克风路径完全相同的模型与配置，所以"这里能出字"就证明模型与配置是对的；
     * 若麦克风路径仍无字，问题就只可能在采集侧（配合日志里的峰值振幅判断）。
     * 失败（模型不可用 / WAV 格式不符）返回 null。
     */
    suspend fun recognizeWav(context: Context, path: String): String? = withContext(Dispatchers.IO) {
        val engine = ensureRecognizer(context.applicationContext) ?: return@withContext null
        val samples = readWav16kMono(path) ?: return@withContext null
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)   // 第二个参数是采样率
            stream.inputFinished()
            while (engine.isReady(stream)) engine.decode(stream)
            engine.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

    /** 极简 WAV 解析：只接受 16kHz/单声道/16bit，其余返回 null（避免拿错文件得出错误结论）。 */
    private fun readWav16kMono(path: String): FloatArray? {
        return try {
            val f = File(path)
            if (!f.exists()) return null
            val b = f.readBytes()
            if (b.size < 44) return null
            if (String(b, 0, 4, Charsets.US_ASCII) != "RIFF" ||
                String(b, 8, 4, Charsets.US_ASCII) != "WAVE"
            ) return null

            var pos = 12
            var dataOff = -1
            var dataLen = 0
            var channels = -1
            var rate = -1
            var bits = -1
            while (pos + 8 <= b.size) {
                val id = String(b, pos, 4, Charsets.US_ASCII)
                val sz = le32(b, pos + 4)
                val body = pos + 8
                when (id) {
                    "fmt " -> {
                        if (body + 16 > b.size) return null
                        channels = le16(b, body + 2)
                        rate = le32(b, body + 4)
                        bits = le16(b, body + 14)
                    }
                    "data" -> {
                        dataOff = body
                        dataLen = sz
                    }
                }
                pos = body + sz + (sz and 1)   // 块长为奇数时补 1 字节对齐
            }
            if (dataOff < 0 || channels != 1 || bits != 16 || rate != SAMPLE_RATE) return null
            val n = minOf(dataLen, b.size - dataOff) / 2
            if (n <= 0) return null
            val out = FloatArray(n)
            var o = dataOff
            for (i in 0 until n) {
                val s = ((b[o + 1].toInt() shl 8) or (b[o].toInt() and 0xFF)).toShort()
                out[i] = s / 32768f
                o += 2
            }
            out
        } catch (_: Exception) {
            null
        }
    }

    private fun le16(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8)

    private fun le32(b: ByteArray, i: Int): Int =
        (b[i].toInt() and 0xFF) or ((b[i + 1].toInt() and 0xFF) shl 8) or
            ((b[i + 2].toInt() and 0xFF) shl 16) or ((b[i + 3].toInt() and 0xFF) shl 24)
}
