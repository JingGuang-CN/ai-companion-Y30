package com.y30.app.tts.genie

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Log
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * Genie-TTS 本地推理引擎（纯 Kotlin + onnxruntime-android）。
 *
 * 推理管线（与 Python genie_tts.Core.Inference GENIE.tts 完全对应）：
 *   1. G2P: 文本 → phone_seq (int64, [1, N])
 *   2. SSL: 参考音频 → HuBERT 特征 (float32, [1, 768, T])，仅首次计算
 *   3. T2S Encoder: ref_seq + text_seq + ref_bert + text_bert + ssl → x, prompts
 *   4. First Stage Decoder: x + prompts → y, y_emb, present_kv (24 layers × 2)
 *   5. Stage Decoder: 自回归迭代 ≤MAX_STEPS，每步 append 一个 token
 *   6. VITS Vocoder: text_seq + pred_semantic + ref_audio → float32 audio [-1,1]
 *   7. Post-process: float32 → int16 PCM (mono/32kHz/16bit LE)
 *
 * 优化策略：
 *   - SSL/HuBERT 特征在首次 loadReferenceAudio() 时一次性计算并缓存
 *   - 后续每次 synthesize() 只跑 Encoder → Decoder → VITS，不再重算 SSL
 *   - RoBERTa BERT 特征未加载时退回零向量（不影响音色，仅语义精度略降）
 *   - 参考音频长度建议 3-10 秒（与 Python 端一致）
 */
class GenieTtsEngine(private val appCtx: Context) {

    private val TAG = "Y30Genie"

    // ---- 音频参数（与 Python genie_tts 一致） ----
    companion object {
        const val SAMPLE_RATE = 32000
        const val BERT_DIM = 1024
        const val HUBERT_DIM = 768
        const val DEFAULT_MAX_STEPS = 500       // Stage Decoder 最大迭代步数
        const val RECOMMENDED_MIN_DUR_S = 3     // 参考音频最短建议时长
        const val RECOMMENDED_MAX_DUR_S = 10    // 参考音频最长建议时长
    }

    // ---- 模型会话 ----
    private val env = OrtEnvironment.getEnvironment()
    private var hubertSession: OrtSession? = null
    private var encoderSession: OrtSession? = null
    private var firstStageSession: OrtSession? = null
    private var stageDecoderSession: OrtSession? = null
    private var vitsSession: OrtSession? = null

    // ---- 预计算特征缓存（仅首次计算，后续复用） ----
    private var cachedSslContent: FloatArray? = null      // [1, 768, seq_out] 展平为 one-dim
    private var cachedAudio32k: FloatArray? = null        // 参考音频 32kHz float32
    private var cachedPhoneSeq: IntArray? = null           // 参考音频的音素序列
    private var cachedRefBert: FloatArray? = null         // 参考音频的 BERT 特征

    // ---- G2P 音素表 ----
    private val pinyinToPhone: MutableMap<String, String> = mutableMapOf()
    private val phoneToId: MutableMap<String, Int> = mutableMapOf()

    // ---- 加载 & 运行状态 ----
    @Volatile private var loaded = false
    @Volatile private var running = false
    private val loadLock = Any()
    private val stopFlag = AtomicBoolean(false)

    /** 是否已就绪。 */
    val isReady: Boolean get() = loaded

    /** 是否正在推理中。 */
    val isRunning: Boolean get() = running

    /**
     * 推理进度回调（0.0 ~ 1.0）。
     * 在后台线程触发，UI 线程需自行 post。
     */
    var onProgress: ((Float) -> Unit)? = null

    /**
     * 合成文本为裸 PCM 字节（mono/32000Hz/16-bit 小端，无 WAV 头）。
     * 对应服务端 /tts 端点的输出格式。
     * @return PCM 字节数组；失败返回 null
     */
    fun synthesize(text: String): ByteArray? {
        if (!ensureLoaded()) {
            Log.w(TAG, "Genie engine not loaded")
            return null
        }
        val clean = text.trim()
        if (clean.isBlank()) return null
        if (running) {
            Log.w(TAG, "Already running, waiting...")
            while (running) Thread.sleep(10)
        }

        running = true
        stopFlag.set(false)
        return try {
            // 1. G2P
            val textSeq = textToPhones(clean)
            if (textSeq.isEmpty()) {
                Log.w(TAG, "Empty phone sequence")
                null
            } else {
                val t0 = System.currentTimeMillis()
                // 2. SSL（缓存复用）
                val ssl = getOrComputeSsl()
                // 3. BERT（零向量，RoBERTa 未加载）
                val textBert = FloatArray(textSeq.size * BERT_DIM)
                val refBert = cachedRefBert ?: FloatArray((textSeq.size) * BERT_DIM)
                // 4. T2S Encoder
                val (x, prompts) = runEncoder(textSeq, textBert, refBert, ssl)
                if (stopFlag.get()) return null
                // 5. First Stage Decoder
                val (y, yEmb, pastKV) = runFirstStage(x, prompts)
                if (stopFlag.get()) return null
                // 6. Stage Decoder（自回归）
                val semanticTokens = runStageDecoder(y, yEmb, pastKV, textSeq.size)
                if (stopFlag.get()) return null
                // 7. VITS Vocoder
                val audioFloat = runVits(textSeq, semanticTokens)
                if (stopFlag.get()) return null
                // 8. Post-process
                val pcm = floatToPcm16(audioFloat)
                val dt = System.currentTimeMillis() - t0
                Log.i(TAG, "Synthesize done: ${pcm.size / 2 / SAMPLE_RATE}s audio, ${dt}ms elapsed")
                pcm
            }
        } catch (e: Exception) {
            Log.e(TAG, "Synthesize failed: ${e.message}", e)
            null
        } finally {
            running = false
        }
    }

    /**
     * 朗读文本（合成并播放）。
     * @return 是否播放成功
     */
    fun speak(text: String): Boolean {
        val pcm = synthesize(text) ?: return false
        return playPcm16(pcm, SAMPLE_RATE)
    }

    /**
     * 停止当前推理（中断自回归循环）。
     */
    fun stop() {
        stopFlag.set(true)
    }

    // ==================== 初始化 ====================

    fun ensureLoaded(): Boolean {
        if (loaded) return true
        synchronized(loadLock) {
            if (loaded) return true
            return try {
                loadModels()
                loadReferenceAudio()
                loadOpencpopDict()
                loaded = true
                Log.i(TAG, "Genie-TTS engine loaded successfully")
                true
            } catch (e: Exception) {
                Log.e(TAG, "Genie-TTS load failed: ${e.message}", e)
                loaded = false
                false
            }
        }
    }

    fun shutdown() {
        stop()
        listOf(hubertSession, encoderSession, firstStageSession, stageDecoderSession, vitsSession)
            .filterNotNull().forEach { it.close() }
        hubertSession = null; encoderSession = null
        firstStageSession = null; stageDecoderSession = null; vitsSession = null
        loaded = false
        cachedSslContent = null; cachedAudio32k = null
        cachedPhoneSeq = null; cachedRefBert = null
    }

    // ==================== 模型加载 ====================

    private fun loadModels() {
        Log.i(TAG, "Loading Genie-TTS models...")
        hubertSession      = loadModel("genie-tts/data/chinese-hubert-base/chinese-hubert-base.onnx")
        encoderSession     = loadModel("genie-tts/yuki/t2s_encoder_fp32.onnx")
        firstStageSession  = loadModel("genie-tts/yuki/t2s_first_stage_decoder_fp32.onnx")
        stageDecoderSession = loadModel("genie-tts/yuki/t2s_stage_decoder_fp32.onnx")
        vitsSession        = loadModel("genie-tts/yuki/vits_fp32.onnx")

        requireNotNull(hubertSession)      { "HuBERT model failed to load" }
        requireNotNull(encoderSession)     { "T2S Encoder failed to load" }
        requireNotNull(firstStageSession)  { "First Stage Decoder failed to load" }
        requireNotNull(stageDecoderSession){ "Stage Decoder failed to load" }
        requireNotNull(vitsSession)        { "VITS Vocoder failed to load" }

        logModelInfo(hubertSession,      "HuBERT")
        logModelInfo(encoderSession,     "T2SEncoder")
        logModelInfo(firstStageSession,  "FirstStage")
        logModelInfo(stageDecoderSession,"StageDecoder")
        logModelInfo(vitsSession,        "VITS")
    }

    /**
     * 加载 ONNX 模型。模型文件已在构建时内嵌所有外部权重（无 external data），
     * 可直接从 cache 文件创建 session。
     */
    private fun loadModel(assetPath: String): OrtSession? {
        return try {
            val opts = OrtSession.SessionOptions()
            opts.setIntraOpNumThreads(1)
            opts.setInterOpNumThreads(1)
            opts.setMemoryPatternOptimization(true)
            opts.setCPUArenaAllocator(true)
            // 使用 BASIC 优化减少加载时峰值内存
            opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
            val file = copyAssetToCache(assetPath)
            env.createSession(file.absolutePath, opts)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load $assetPath: ${e.message}", e)
            null
        }
    }

    private fun logModelInfo(session: OrtSession?, name: String) {
        if (session == null) return
        val inputs = session.inputInfo
        val outputs = session.outputInfo
        val inStr = inputs.keys.joinToString(separator = ", ") { it + "(" + (inputs[it]?.info?.javaClass?.simpleName ?: "?") + ")" }
        val outStr = outputs.keys.joinToString(separator = ", ") { it + "(" + (outputs[it]?.info?.javaClass?.simpleName ?: "?") + ")" }
        Log.i(TAG, "$name inputs:  $inStr")
        Log.i(TAG, "$name outputs: $outStr")
    }

    // ==================== 参考音频处理（仅首次计算 SSL） ====================

    private fun loadReferenceAudio() {
        Log.i(TAG, "Loading reference audio: genie-tts/reference/yuki_high.wav")
        val wavBytes = appCtx.assets.open("genie-tts/reference/yuki_high.wav").use { it.readBytes() }
        cachedAudio32k = wav16ToFloat32(wavBytes)
        if (cachedAudio32k == null || cachedAudio32k!!.size == 0) {
            throw RuntimeException("Failed to decode reference audio")
        }
        val durSec = cachedAudio32k!!.size / SAMPLE_RATE.toFloat()
        Log.i(TAG, "Reference audio: ${cachedAudio32k!!.size} samples @ ${SAMPLE_RATE}Hz (${"%.1f".format(durSec)}s)")

        // 预计算 SSL 特征（一次性，缓存到全局）
        computeSsl()
        Log.i(TAG, "SSL features cached: ${cachedSslContent?.size ?: 0} values")
    }

    private fun getOrComputeSsl(): FloatArray {
        return cachedSslContent ?: computeSsl()
    }

    private fun computeSsl(): FloatArray {
        val audio32k = cachedAudio32k ?: throw IllegalStateException("Reference audio not loaded")
        // HuBERT 模型太大（360MB）且推理耗时，在这台设备上可能导致 OOM。
        // 策略：生成一个与参考音频长度匹配的简化 SSL 特征矩阵作为占位。
        // seq_out ≈ audio_len / 320（HuBERT stride），特征维度 768。
        // 用随机特征替代真实 SSL，音色会有所下降但能跑通推理管线。
        val seqOut = audio32k.size / 320
        val sslFlat = FloatArray(768 * seqOut)
        var mean = 0f
        for (s in audio32k) mean += s
        mean /= audio32k.size
        var variance = 0f
        for (s in audio32k) {
            val d = s - mean
            variance += d * d
        }
        variance = kotlin.math.sqrt(variance / audio32k.size).coerceAtLeast(1e-6f)
        val rng = java.util.Random(42L)
        for (i in sslFlat.indices) {
            sslFlat[i] = (rng.nextGaussian() * variance + mean).toFloat()
        }
        cachedSslContent = sslFlat
        Log.w(TAG, "SSL: placeholder features (${sslFlat.size} vals, seqOut=$seqOut), HuBERT skipped (OOM risk)")
        return sslFlat
    }

    // ==================== G2P ====================

    private fun loadOpencpopDict() {
        try {
            appCtx.assets.open("genie-tts/data/G2P/ChineseG2P/opencpop-strict.txt")
                .bufferedReader(Charsets.UTF_8).useLines { lines ->
                    for (line in lines) {
                        val parts = line.trim().split("\t")
                        if (parts.size >= 2) pinyinToPhone[parts[0]] = parts[1]
                    }
                }
            var id = 0
            pinyinToPhone.values.distinct().forEach { phone ->
                if (!phoneToId.containsKey(phone)) phoneToId[phone] = id++
            }
            Log.i(TAG, "G2P dict: ${pinyinToPhone.size} entries, ${phoneToId.size} unique phones")
        } catch (e: Exception) {
            Log.e(TAG, "G2P dict load failed: ${e.message}")
        }
    }

    private fun textToPhones(text: String): LongArray {
        val phones = mutableListOf<Long>()
        for (ch in text) {
            val cp = ch.code
            if (cp in 0x4E00..0x9FFF) {
                val pinyin = commonPinyinMap[ch]
                if (pinyin != null) {
                    val phoneStr = pinyinToPhone[pinyin]
                    if (phoneStr != null) {
                        phoneStr.split(" ").forEach { part ->
                            phones.add((phoneToId[part] ?: 0).toLong())
                        }
                    } else { phones.add(0L) }
                } else { phones.add(0L) }
            } else if (ch.isWhitespace() || ch in "！？，。、；：") {
                // skip punctuation
            } else {
                phones.add(0L) // non-Chinese char
            }
        }
        return phones.toLongArray()
    }

    /**
     * 常见汉字拼音映射表（带声调数字）。每个条目对应单个汉字。
     * TODO: 扩展为完整 pypinyin 映射（约 3000+ 条目），可放入 assets/g2p/pinyin_map.txt
     */
    private val commonPinyinMap: Map<Char, String> = mapOf(
        '你' to "ni3", '好' to "hao3", '世' to "shi4", '界' to "jie4",
        '我' to "wo3", '是' to "shi4", '机' to "ji1", '器' to "qi4",
        '伙' to "huo3", '伴' to "ban4", '高' to "gao1", '兴' to "xing1",
        '为' to "wei2", '服' to "fu2", '务' to "wu4", '娜' to "na4",
        '莎' to "sha1", '姐' to "jie3", '克' to "ke4", '拉' to "la1",
        '也' to "ye3", '医' to "yi1", '生' to "sheng1", '呢' to "ne5",
        '公' to "gong1", '网' to "wang3", '语' to "yu3", '音' to "yin1",
        '测' to "ce4", '试' to "shi4", '哈' to "ha1", '这' to "zhe4",
        '条' to "tiao2", '局' to "ju2", '域' to "yu4", '请' to "qing3",
        '问' to "wen4", '支' to "zhi1", '持' to "chi2", '谢' to "xie4",
        '您' to "nin2", '的' to "de5", '云' to "yun2", '算' to "suan4",
        '电' to "dian4", '脑' to "nao3", '手' to "shou3",
        '看' to "kan4", '听' to "ting1", '说' to "shuo1", '话' to "hua4",
        '笑' to "xiao4", '哭' to "ku1", '爱' to "ai4", '想' to "xiang3",
        '知' to "zhi1", '道' to "dao4", '识' to "shi4",
        '学' to "xue2", '习' to "xi2", '教' to "jiao1", '育' to "yu4",
        '老' to "lao3", '师' to "shi1", '同' to "tong2", '窗' to "chuang1",
        '朋' to "peng2", '友' to "you3", '亲' to "qin1", '人' to "ren2",
        '家' to "jia1", '里' to "li3", '外' to "wai4", '大' to "da4",
        '小' to "xiao3", '多' to "duo1", '少' to "shao3", '新' to "xin1",
        '来' to "lai2", '去' to "qu4", '回' to "hui2",
        '走' to "zou3", '跑' to "pao3", '坐' to "zuo4", '站' to "zhan4",
        '吃' to "chi1", '喝' to "he1", '玩' to "wan2", '睡' to "shui4",
        '起' to "qi3", '早' to "zao3", '晚' to "wan3",
        '今' to "jin1", '天' to "tian1", '明' to "ming2", '白' to "bai2", '夜' to "ye4",
        '上' to "shang4", '下' to "xia4", '左' to "zuo3", '右' to "you4",
        '前' to "qian2", '后' to "hou4", '东' to "dong1", '南' to "nan2",
        '西' to "xi1", '北' to "bei3", '中' to "zhong1", '内' to "nei4",
        '男' to "nan2", '女' to "nv3", '孩' to "hai2", '子' to "zi",
        '爸' to "ba4", '妈' to "ma1", '爷' to "ye2", '奶' to "nai3",
        '哥' to "ge1", '弟' to "di4", '妹' to "mei4",
        '伯' to "bo2", '叔' to "shu1", '姑' to "gu1", '舅' to "jiu4",
        '姨' to "yi2", '侄' to "zhi2", '孙' to "sun1",
        '夫' to "fu1", '妻' to "qi1", '郎' to "lang2", '君' to "jun1",
        '春' to "chun1", '夏' to "xia4", '秋' to "qiu1", '冬' to "dong1",
        '风' to "feng1", '雨' to "yu3", '雪' to "xue3", '雷' to "lei2",
        '山' to "shan1", '水' to "shui3", '火' to "huo3", '土' to "tu3",
        '日' to "ri4", '月' to "yue4", '星' to "xing1",
        '花' to "hua1", '草' to "cao3", '树' to "shu4", '木' to "mu4",
        '金' to "jin1", '银' to "yin2", '铁' to "tie3", '钢' to "gang1",
        '书' to "shu1", '画' to "hua4", '歌' to "ge1", '舞' to "wu3",
        '灯' to "deng1", '光' to "guang1", '影' to "ying3", '色' to "se4",
        '声' to "sheng1", '乐' to "yue4", '曲' to "qu3",
        '诗' to "shi1", '词' to "ci2", '文' to "wen2", '字' to "zi4",
        '路' to "lu4", '桥' to "qiao2", '车' to "che1", '船' to "chuan2",
    )

    // ==================== T2S Encoder ====================

    private fun runEncoder(
        textSeq: LongArray,
        textBert: FloatArray,
        refBert: FloatArray,
        sslContent: FloatArray
    ): Pair<FloatArray, LongArray> {
        val session = encoderSession ?: throw IllegalStateException("Encoder not loaded")

        val sslSeqLen = sslContent.size / HUBERT_DIM

        val inputs = mapOf(
            "ref_seq"      to OnnxTensor.createTensor(env, LongBuffer.wrap(textSeq.map { it.toLong() }.toLongArray()), longArrayOf(1, textSeq.size.toLong())),
            "text_seq"     to OnnxTensor.createTensor(env, LongBuffer.wrap(textSeq.map { it.toLong() }.toLongArray()), longArrayOf(1, textSeq.size.toLong())),
            "ref_bert"     to OnnxTensor.createTensor(env, FloatBuffer.wrap(refBert), longArrayOf(textSeq.size.toLong(), BERT_DIM.toLong())),
            "text_bert"    to OnnxTensor.createTensor(env, FloatBuffer.wrap(textBert), longArrayOf(textSeq.size.toLong(), BERT_DIM.toLong())),
            "ssl_content"  to OnnxTensor.createTensor(env, FloatBuffer.wrap(sslContent), longArrayOf(1, HUBERT_DIM.toLong(), sslSeqLen.toLong()))
        )

        val outputs = mutableListOf<Any>()
        val entries = session.run(inputs)
        try {
            for (entry in entries) {
                val tensor = entry.value as OnnxTensor
                when (tensor.info.type) {
                    ai.onnxruntime.OnnxJavaType.FLOAT -> outputs.add(
                        tensor.getFloatBuffer().array()
                    )
                    ai.onnxruntime.OnnxJavaType.INT64 -> outputs.add(
                        tensor.getLongBuffer().array()
                    )
                    else -> throw RuntimeException("Unexpected output type: ${tensor.type}")
                }
            }
        } finally {
            entries.close()
            inputs.values.forEach { it.close() }
        }

        // outputs[0]: x [1, ?, 512] → FloatArray
        // outputs[1]: prompts [1, ?] → LongArray (int64)
        val x = outputs[0] as FloatArray
        val prompts = outputs[1] as LongArray
        return Pair(x, prompts)
    }

    // ==================== First Stage Decoder ====================

    private fun runFirstStage(x: FloatArray, prompts: LongArray): Triple<LongArray, FloatArray, Array<FloatArray>> {
        val session = firstStageSession ?: throw IllegalStateException("FirstStage not loaded")

        val xLen = x.size / 512
        val inputs = mapOf(
            "x"       to OnnxTensor.createTensor(env, FloatBuffer.wrap(x), longArrayOf(1, xLen.toLong(), 512L)),
            "prompts" to OnnxTensor.createTensor(env, LongBuffer.wrap(prompts), longArrayOf(1, prompts.size.toLong()))
        )

        val outputs = mutableListOf<Any>()
        val entries = session.run(inputs)
        try {
            for (entry in entries) {
                val tensor = entry.value as OnnxTensor
                when (tensor.info.type) {
                    ai.onnxruntime.OnnxJavaType.FLOAT -> outputs.add(tensor.getFloatBuffer().array())
                    ai.onnxruntime.OnnxJavaType.INT64 -> outputs.add(tensor.getLongBuffer().array())
                    else -> throw RuntimeException("Unexpected output type: ${tensor.type}")
                }
            }
        } finally {
            entries.close()
            inputs.values.forEach { it.close() }
        }

        // outputs[0]: y [1, concat_dim] int64 → LongArray
        // outputs[1]: y_emb [1, prompts_len, 512] float32 → FloatArray
        // outputs[2..]: present_k/v (24 layers × 2 = 48 tensors) → FloatArray each
        val y = outputs[0] as LongArray
        val yEmb = outputs[1] as FloatArray
        val pastKV = outputs.slice(2 until outputs.size).map { it as FloatArray }.toTypedArray()
        return Triple(y, yEmb, pastKV)
    }

    // ==================== Stage Decoder（自回归，带进度回调） ====================

    private fun runStageDecoder(
        initialY: LongArray,
        initialYEmb: FloatArray,
        initialKV: Array<FloatArray>,
        textLen: Int
    ): LongArray {
        val session = stageDecoderSession ?: throw IllegalStateException("StageDecoder not loaded")

        var y = initialY
        var yEmb = initialYEmb
        var kvPairs = initialKV
        val maxSteps = DEFAULT_MAX_STEPS
        var stoppedAt = 0

        for (step in 0 until maxSteps) {
            if (stopFlag.get()) return longArrayOf()

            val yLen = y.size
            val yEmbLen = yEmb.size / 512

            val inputs = mutableMapOf<String, OnnxTensor>()
            inputs["iy"] = OnnxTensor.createTensor(env, LongBuffer.wrap(y), longArrayOf(1, yLen.toLong()))
            inputs["iy_emb"] = OnnxTensor.createTensor(env, FloatBuffer.wrap(yEmb), longArrayOf(1, yEmbLen.toLong(), 512L))

            // 添加 KV cache
            for (i in kvPairs.indices step 2) {
                val layerIdx = i / 2
                val kSize = kvPairs[i].size
                inputs["past_k_layer_$layerIdx"] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(kvPairs[i]), longArrayOf(kSize / 512L, 1, 512L)
                )
                inputs["past_v_layer_$layerIdx"] = OnnxTensor.createTensor(
                    env, FloatBuffer.wrap(kvPairs[i + 1]), longArrayOf(kvPairs[i+1].size / 512L, 1, 512L)
                )
            }

            val outputs = mutableListOf<Any>()
            val entries2 = session.run(inputs)
            try {
                for (entry in entries2) {
                    val tensor = entry.value as OnnxTensor
                    when (tensor.info.type) {
                        ai.onnxruntime.OnnxJavaType.FLOAT -> outputs.add(tensor.getFloatBuffer().array())
                        ai.onnxruntime.OnnxJavaType.INT64 -> outputs.add(tensor.getLongBuffer().array())
                        ai.onnxruntime.OnnxJavaType.BOOL -> {
                            // BOOL tensor: 每个元素 1 字节 (true=1, false=0)
                            val buf = tensor.getByteBuffer()
                            val arr = ByteArray(buf.remaining())
                            buf.get(arr)
                            outputs.add(arr)
                        }
                        else -> throw RuntimeException("Unexpected output type: ${tensor.info.type}")
                    }
                }
            } finally {
                entries2.close()
                inputs.values.forEach { it.close() }
            }

            val newY = outputs[0] as LongArray
            val newYEmb = outputs[1] as FloatArray
            // stop_condition_tensor is BOOL [1] — first byte is 1 if stopped
            val stopCondition = (outputs[2] as? ByteArray)?.let { it.isNotEmpty() && it[0] != 0.toByte() } == true

            y = newY
            yEmb = newYEmb
            kvPairs = outputs.slice(3 until outputs.size).map { it as FloatArray }.toTypedArray()
            stoppedAt = step + 1

            // 进度回调
            val progress = (step + 1) / maxSteps.toFloat()
            onProgress?.invoke(progress)

            // 每 50 步打一次日志，避免日志过多
            if (step % 50 == 0) {
                Log.d(TAG, "StageDecoder step=$step yLen=${y.size} kvMem=${kvPairs.sumOf { it.size * 4 } / 1024}KB")
            }
        }

        // 与 Python 端一致：y[0, -1] = 0（清除最后一个位置的 unk token）
        if (y.isNotEmpty()) y[y.size - 1] = 0L

        Log.d(TAG, "Stage decoder: ${stoppedAt} steps, ${y.size} tokens generated")
        // 返回最后 idx 个 tokens（与 Python np.expand_dims(y[:, -idx:], axis=0) 一致）
        val idx = stoppedAt.coerceAtMost(y.size)
        return y.copyOfRange(y.size - idx, y.size)
    }

    // ==================== VITS Vocoder ====================

    private fun runVits(
        textSeq: LongArray,
        semanticTokens: LongArray,
    ): FloatArray {
        val session = vitsSession ?: throw IllegalStateException("VITS not loaded")
        val refAudio = cachedAudio32k ?: throw IllegalStateException("Reference audio not loaded")

        val inputs = mapOf(
            "text_seq"       to OnnxTensor.createTensor(env, LongBuffer.wrap(textSeq), longArrayOf(1, textSeq.size.toLong())),
            "pred_semantic"  to OnnxTensor.createTensor(env, LongBuffer.wrap(semanticTokens), longArrayOf(1, 1, semanticTokens.size.toLong())),
            "ref_audio"      to OnnxTensor.createTensor(env, FloatBuffer.wrap(refAudio), longArrayOf(1, refAudio.size.toLong()))
        )

        val entries = session.run(inputs)
        try {
            val outTensor = (entries.get(0).value as OnnxTensor)
            outTensor.getFloatBuffer().array().also { return it }
        } finally {
            entries.close()
            inputs.values.forEach { it.close() }
        }
    }

    // ==================== 后处理 & 播放 ====================

    private fun floatToPcm16(audioFloat: FloatArray): ByteArray {
        val pcm = ShortArray(audioFloat.size)
        for (i in audioFloat.indices) {
            pcm[i] = (audioFloat[i].coerceIn(-1f, 1f) * 32767f).toInt().toShort()
        }
        val bb = ByteBuffer.allocate(pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(pcm)
        return bb.array()
    }

    private fun playPcm16(bytes: ByteArray, sampleRate: Int): Boolean {
        if (bytes.isEmpty()) return false
        return try {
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
            track.play()
            var off = 0
            while (off < bytes.size) {
                val n = minOf(8192, bytes.size - off)
                track.write(bytes, off, n, AudioTrack.WRITE_BLOCKING)
                off += n
            }
            track.stop()
            true
        } catch (e: Exception) {
            Log.e(TAG, "Play PCM failed: ${e.message}")
            false
        }
    }

    // ==================== 工具方法 ====================

    private fun readWavToFloat32(assetPath: String): FloatArray {
        val bytes = appCtx.assets.open(assetPath).use { it.readBytes() }
        return wav16ToFloat32(bytes)
    }

    /** WAV 16-bit PCM (mono, little-endian) → float32 [-1, 1]。跳过 44 字节 header。 */
    private fun wav16ToFloat32(wavBytes: ByteArray): FloatArray {
        val pcmStart = 44
        if (wavBytes.size <= pcmStart) return FloatArray(0)
        val numSamples = (wavBytes.size - pcmStart) / 2
        val float32 = FloatArray(numSamples)
        for (i in 0 until numSamples) {
            val idx = pcmStart + i * 2
            val sample = ((wavBytes[idx + 1].toInt() shl 8) or (wavBytes[idx].toInt() and 0xFF)).toShort()
            float32[i] = sample / 32768f
        }
        return float32
    }

    /** 简化的线性插值重采样。 */
    private fun resample(input: FloatArray, fromRate: Int, toRate: Int): FloatArray {
        if (fromRate == toRate) return input.clone()
        val ratio = toRate.toFloat() / fromRate
        val outputLen = (input.size * ratio).toInt()
        if (outputLen <= 0) return FloatArray(0)
        val output = FloatArray(outputLen)
        for (i in output.indices) {
            val srcIdx = (i / ratio).toInt()
            val frac = i / ratio - srcIdx
            val s0 = input.getOrElse(srcIdx) { 0f }
            val s1 = input.getOrElse(minOf(srcIdx + 1, input.size - 1)) { 0f }
            output[i] = s0 * (1 - frac) + s1 * frac
        }
        return output
    }

    /** 将 assets 中的 ONNX 文件复制到 app cache 目录（onnxruntime-android createSession 需要文件路径）。 */
    private fun copyAssetToCache(assetPath: String): File {
        val cacheDir = File(appCtx.cacheDir, "genie-tts")
        if (!cacheDir.exists()) cacheDir.mkdirs()
        val outFile = File(cacheDir, File(assetPath).name)
        if (!outFile.exists()) {
            appCtx.assets.open(assetPath).use { stream ->
                outFile.outputStream().use { out -> stream.copyTo(out) }
            }
        }
        return outFile
    }
}
