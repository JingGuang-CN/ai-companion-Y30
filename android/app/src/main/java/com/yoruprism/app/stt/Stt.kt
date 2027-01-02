package com.yoruprism.app.stt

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
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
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

object Stt {

    private const val TAG = "YoruPrismStt"
    private const val MODEL_DIR = "sherpa-asr-zh_en"
    private const val SAMPLE_RATE = 16000
    private const val ENCODER = "encoder-epoch-99-avg-1.int8.onnx"
    private const val DECODER = "decoder-epoch-99-avg-1.onnx"
    private const val JOINER = "joiner-epoch-99-avg-1.int8.onnx"

    private val _status = MutableStateFlow("")
    val status: StateFlow<String> = _status.asStateFlow()

    private val _partial = MutableStateFlow("")
    val partial: StateFlow<String> = _partial.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    @Volatile private var recognizer: OnlineRecognizer? = null
    @Volatile private var loadFailed = false
    @Volatile private var loadedSilenceSec = -1f
    private val loadLock = Any()

    @Volatile private var session: Job? = null
    @Volatile private var stopping = false

    val busy: Boolean get() = session?.isActive == true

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
                val maxMs = YoruPrismParams.int(ctx, YoruPrismParams.STT_MAX_SEC) * 1000L
                val buf = ShortArray(1600)          // 100ms @16kHz
                var peak = 0f
                while (!stopping && System.currentTimeMillis() - t0 < maxMs) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n <= 0) continue
                    val chunk = FloatArray(n)
                    for (i in 0 until n) {
                        val v = buf[i] / 32768f
                        chunk[i] = v
                        val a = if (v < 0f) -v else v
                        if (a > peak) peak = a
                    }
                    stream.acceptWaveform(chunk, SAMPLE_RATE)
                    while (engine.isReady(stream)) engine.decode(stream)
                    val text = engine.getResult(stream).text.trim()
                    if (text != _partial.value) _partial.value = text
                    if (text.isNotEmpty() && engine.isEndpoint(stream)) break
                }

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

    fun stop() {
        if (!busy) return
        stopping = true
        _status.value = "正在识别…"
    }

    fun cancel() {
        if (!busy) return
        stopping = true
        session?.cancel()
        session = null
        _status.value = ""
        _partial.value = ""
    }


    private fun ensureRecognizer(ctx: Context): OnlineRecognizer? {
        val sil = YoruPrismParams.float(ctx, YoruPrismParams.STT_SILENCE_SEC)
        recognizer?.let { if (loadedSilenceSec == sil) return it }
        synchronized(loadLock) {
            recognizer?.let { if (loadedSilenceSec == sil) return it }
            if (loadFailed) return null
            return try {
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


    suspend fun recognizeWav(context: Context, path: String): String? = withContext(Dispatchers.IO) {
        val engine = ensureRecognizer(context.applicationContext) ?: return@withContext null
        val samples = readWav16kMono(path) ?: return@withContext null
        val stream = engine.createStream()
        try {
            stream.acceptWaveform(samples, SAMPLE_RATE)
            stream.inputFinished()
            while (engine.isReady(stream)) engine.decode(stream)
            engine.getResult(stream).text.trim()
        } finally {
            runCatching { stream.release() }
        }
    }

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
                pos = body + sz + (sz and 1)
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
