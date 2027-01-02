package com.yoruprism.app.ui.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.yoruprism.app.data.BuiltinPrompts
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.Message
import com.yoruprism.app.data.llmText
import com.yoruprism.app.data.PromptPrefs
import com.yoruprism.app.data.YoruPrismDatabase
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.domain.character.EmotionInjectGate
import com.yoruprism.app.domain.character.CharacterHolder
import com.yoruprism.app.domain.heartbeat.HeartbeatEngine
import com.yoruprism.app.memory.MemoryDraft
import com.yoruprism.app.memory.MemoryPrefs
import com.yoruprism.app.memory.MemoryStore
import com.yoruprism.app.memory.MemorySummarizer
import com.yoruprism.app.net.GenerationHandle
import com.yoruprism.app.net.LlmChatMessage
import com.yoruprism.app.net.PhoneLlm
import com.yoruprism.app.stt.Stt
import com.yoruprism.app.tts.Tts
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicInteger

class PhoneEngine(context: Context) {

    enum class Phase { CONNECTING, LISTENING, THINKING, SPEAKING, ENDED }

    private val app = context.applicationContext
    private val dao = YoruPrismDatabase.get(app).messageDao()
    private val convDao = YoruPrismDatabase.get(app).conversationDao()
    private val promptDao = YoruPrismDatabase.get(app).promptDao()

    private fun cid(): String = ConversationPrefs.currentId(app)
    private suspend fun touchCurrent(cid: String) = convDao.touch(cid, System.currentTimeMillis())
    private val memStore = MemoryStore(app)
    private val character = CharacterHolder.get(app)
    private val heartbeat = HeartbeatEngine(app)
    private val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    private val _phase = MutableStateFlow(Phase.CONNECTING)
    val phase: StateFlow<Phase> = _phase.asStateFlow()

    private val _seconds = MutableStateFlow(0)
    val seconds: StateFlow<Int> = _seconds.asStateFlow()

    private val _statusText = MutableStateFlow("正在接通…")
    val statusText: StateFlow<String> = _statusText.asStateFlow()

    private val _speakerOn = MutableStateFlow(false)
    val speakerOn: StateFlow<Boolean> = _speakerOn.asStateFlow()

    private val _muted = MutableStateFlow(false)
    val muted: StateFlow<Boolean> = _muted.asStateFlow()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val sentenceQueue = Channel<Seg>(Channel.UNLIMITED)

    private val clipQueue = Channel<Clip>(Channel.UNLIMITED)

    private val gen = AtomicInteger(0)

    private val pending = AtomicInteger(0)
    private var turnDone: CompletableDeferred<Unit>? = null

    private var track: AudioTrack? = null
    private var trackRate = 0

    @Volatile private var turnJob: Job? = null

    @Volatile private var turnControl: GenerationHandle? = null

    @Volatile private var turnActive = false

    @Volatile private var mutedFlag = false

    @Volatile private var speakStartedAt = 0L

    @Volatile private var turnStartAt = 0L
    @Volatile private var firstAudioLogged = false

    private var startedAt = 0L
    private var turnCount = 0
    private var spokenChars = 0

    private val callLines = mutableListOf<String>()
    private val lineLock = Any()

    private data class Seg(val gen: Int, val sentence: String)
    private data class Clip(val gen: Int, val bytes: ByteArray, val rate: Int)


    fun start() {
        if (_phase.value != Phase.CONNECTING) return
        startedAt = System.currentTimeMillis()
        turnCount = 0
        spokenChars = 0
        synchronized(lineLock) { callLines.clear() }

        if (Stt.busy) Stt.cancel()

        _speakerOn.value = YoruPrismParams.bool(app, YoruPrismParams.PHONE_SPEAKER_DEFAULT)
        applyAudioRoute()
        DebugLogger.log(
            DebugLevel.INFO, "PHONE",
            "通话开始（${if (_speakerOn.value) "免提" else "听筒"}，" +
                "允许打断=${YoruPrismParams.bool(app, YoruPrismParams.PHONE_BARGE_ENABLED)}，" +
                "打断门槛=${YoruPrismParams.int(app, YoruPrismParams.PHONE_BARGE_MIN_CHARS)}字，" +
                "模型思考=${if (YoruPrismParams.bool(app, YoruPrismParams.PHONE_DISABLE_THINKING)) "关（开口更快）" else "默认开（先想后说）"}，" +
                "每轮≤${YoruPrismParams.int(app, YoruPrismParams.PHONE_REPLY_MAX_CHARS)}字）"
        )

        startWorkers()
        scope.launch { timerLoop() }
        scope.launch { bargeLoop() }

        _phase.value = Phase.LISTENING
        _statusText.value = "正在聆听…"
        ensureListening()
    }

    fun hangup(reason: String = "未知") {
        if (_phase.value == Phase.ENDED) return
        _phase.value = Phase.ENDED
        turnActive = false
        turnControl?.cancel()
        turnJob?.cancel()
        turnJob = null
        interruptAudio()
        if (Stt.busy) Stt.cancel()

        try {
            am.isSpeakerphoneOn = false
            am.mode = AudioManager.MODE_NORMAL
        } catch (_: Throwable) {
        }

        val secs = _seconds.value
        val minutes = secs / 60
        DebugLogger.log(
            DebugLevel.INFO, "PHONE",
            "通话结束（触发=$reason）：时长 ${minutes} 分 ${secs % 60} 秒，共 ${turnCount} 轮，AI 说出 ${spokenChars} 字"
        )
        bgScope.launch { writeCallMemory() }
        scope.cancel()
    }

    fun toggleSpeaker() {
        if (_phase.value == Phase.ENDED) return
        _speakerOn.value = !_speakerOn.value
        applyAudioRoute()
        releaseTrack()
        DebugLogger.log(DebugLevel.INFO, "PHONE", "切换为${if (_speakerOn.value) "免提（外放）" else "听筒"}")
    }

    fun toggleMute() {
        if (_phase.value == Phase.ENDED) return
        mutedFlag = !mutedFlag
        _muted.value = mutedFlag
        if (mutedFlag) {
            if (Stt.busy) Stt.cancel()
            _statusText.value = "已静音（麦克风已关闭）"
            DebugLogger.log(DebugLevel.INFO, "PHONE", "已静音：关闭麦克风")
        } else {
            _statusText.value = "正在聆听…"
            DebugLogger.log(DebugLevel.INFO, "PHONE", "取消静音：重新开麦")
            ensureListening()
        }
    }

    fun resumeListening() {
        if (_phase.value == Phase.ENDED) return
        _statusText.value = "正在聆听…"
        ensureListening()
    }

    private fun applyAudioRoute() {
        try {
            am.mode = AudioManager.MODE_IN_COMMUNICATION
            am.isSpeakerphoneOn = _speakerOn.value
        } catch (e: Throwable) {
            DebugLogger.log(DebugLevel.ERROR, "PHONE", "音频路由设置失败：${e.message}")
        }
    }

    private suspend fun timerLoop() {
        while (scope.isActive && _phase.value != Phase.ENDED) {
            delay(1000)
            _seconds.value = ((System.currentTimeMillis() - startedAt) / 1000).toInt()
        }
    }


    private fun ensureListening() {
        if (mutedFlag || _phase.value == Phase.ENDED) return
        if (Stt.busy) return
        Stt.start(
            app,
            onFinal = { text -> onUserFinal(text) },
            onError = { msg ->
                _statusText.value = msg
                DebugLogger.log(DebugLevel.ERROR, "PHONE", "麦克风/识别出错：$msg")
            },
            callMode = true
        )
    }

    private fun onUserFinal(text: String) {
        if (_phase.value == Phase.ENDED) return
        val t = text.trim()
        if (t.isBlank()) {
            ensureListening()
            return
        }
        turnControl?.cancel()
        turnJob?.cancel()
        interruptAudio()
        val job = scope.launch { runTurn(t) }
        turnJob = job
    }

    private suspend fun bargeLoop() {
        Stt.partial.collect { p ->
            if (!turnActive || _phase.value != Phase.SPEAKING) return@collect
            if (!YoruPrismParams.bool(app, YoruPrismParams.PHONE_BARGE_ENABLED)) return@collect
            if (System.currentTimeMillis() - speakStartedAt < 700) return@collect
            val need = YoruPrismParams.int(app, YoruPrismParams.PHONE_BARGE_MIN_CHARS)
            val t = p.trim()
            if (t.length < need) return@collect
            DebugLogger.log(
                DebugLevel.INFO, "PHONE",
                "检测到插话（已认出 ${t.length} 字 ≥ 门槛 $need：「${t.take(12)}」）→ 掐断 AI 语音"
            )
            turnControl?.cancel()
            turnJob?.cancel()
            interruptAudio()
            _phase.value = Phase.LISTENING
            _statusText.value = "正在聆听…"
        }
    }


    private suspend fun runTurn(userText: String) {
        val control = GenerationHandle()
        turnControl = control
        turnCount++
        val myGen = gen.incrementAndGet()
        turnActive = true
        pending.set(0)
        firstAudioLogged = false
        turnStartAt = System.currentTimeMillis()
        val done = CompletableDeferred<Unit>()
        turnDone = done
        val spoken = StringBuilder()

        _phase.value = Phase.THINKING
        _statusText.value = "正在思考…"

        try {
            val turnCid = cid()
            dao.insert(Message(role = "user", text = userText, conversationId = turnCid))
            touchCurrent(turnCid)
            character.onUserInput()
            heartbeat.onUserMessage(turnCid, "打电话时用户说话")
            synchronized(lineLock) { callLines.add("用户：$userText") }
            DebugLogger.log(
                DebugLevel.INFO, "PHONE",
                "第 ${turnCount} 轮 · 用户(${userText.length}字)：${userText.take(24)}"
            )
            ensureListening()

            val splitter = SentenceSplitter { s ->
                spoken.append(s)
                pending.incrementAndGet()
                sentenceQueue.trySend(Seg(myGen, s))
            }
            val res = PhoneLlm.stream(
                app, buildHistory(),
                onDelta = { d -> splitter.feed(d) },
                control = control,
                cid = cid()
            )
            if (!res.stopped) splitter.flush()
            if (res.stopped) {
                DebugLogger.log(DebugLevel.INFO, "PHONE", "本轮已停止：SSE 连接已断开")
                saveSpoken(spoken)
                return
            }
            if (pending.get() == 0) done.complete(Unit)

            if (res.ok) {
                DebugLogger.log(
                    DebugLevel.CALC, "PHONE",
                    ("本轮模型流式完成：首块正文 %.1fs（含模型思考），全程 ${res.waitedSec}s，" +
                        "收到 ${res.chunks} 个数据块，${spoken.length} 字").format(res.firstDeltaMs / 1000f)
                )
            } else {
                DebugLogger.log(
                    DebugLevel.ERROR, "PHONE",
                    "本轮失败：${res.error}（收到 ${res.chunks} 块，${res.waitedSec}s）"
                )
                _statusText.value = res.error
                if (spoken.isBlank()) {
                    withContext(NonCancellable) {
                        dao.insert(
                            Message(
                                role = "assistant",
                                text = "（通话中断：${res.error}）",
                                conversationId = turnCid
                            )
                        )
                        touchCurrent(turnCid)
                    }
                }
            }

            if (myGen == gen.get()) withTimeoutOrNull(180_000) { done.await() }
            if (myGen == gen.get()) {
                DebugLogger.log(
                    DebugLevel.CALC, "PHONE",
                    "本轮播完：说完→播完共 %.1fs".format((System.currentTimeMillis() - turnStartAt) / 1000f)
                )
                saveSpoken(spoken)
                turnActive = false
                _phase.value = Phase.LISTENING
                _statusText.value = "正在聆听…"
                ensureListening()
            } else {
                saveSpoken(spoken)
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { saveSpoken(spoken) }
            throw e
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, "PHONE", "本轮异常：${e.message}")
            _statusText.value = "出错了：${e.message}"
        }
    }

    private suspend fun saveSpoken(spoken: StringBuilder) {
        val text = spoken.toString().trim()
        if (text.isBlank()) return
        spoken.setLength(0)
        val spokenCid = cid()
        dao.insert(Message(role = "assistant", text = text, conversationId = spokenCid))
        touchCurrent(spokenCid)
        synchronized(lineLock) { callLines.add("AI：$text") }
        spokenChars += text.length
        DebugLogger.log(DebugLevel.API, "PHONE", "AI 回复落库：${text.length} 字")
    }

    private suspend fun buildHistory(): List<LlmChatMessage> {
        val history = dao.getByConversation(cid())
            .takeLast(YoruPrismParams.int(app, YoruPrismParams.HISTORY_MESSAGES).coerceAtLeast(2))
            .map { LlmChatMessage(it.role, it.llmText()) }
            .toMutableList()
        history.add(0, LlmChatMessage("system", buildSystemPrompt()))

        if (MemoryPrefs.enabled(app)) {
            val lastUser = history.indexOfLast { it.role == "user" }
            if (lastUser >= 0) {
                val hits = memStore.search(history[lastUser].content, 5)
                if (hits.isNotEmpty()) {
                    val inj = hits.joinToString("\n") { "- ${it.content}" }
                    val rendered = BuiltinPrompts.render(
                        "chat.memory_inject",
                        "memories" to inj,
                        "user_text" to history[lastUser].content
                    )
                    if (rendered.isNotBlank()) history[lastUser] = history[lastUser].copy(content = rendered)
                }
            }
        }
        return history
    }

    private suspend fun buildSystemPrompt(): String {
        val maxChars = YoruPrismParams.int(app, YoruPrismParams.PHONE_REPLY_MAX_CHARS)
        val phoneHint = BuiltinPrompts.render("phone.system", "maxChars" to maxChars)

        val disabled = PromptPrefs.disabledIds(app)
        val enabled = promptDao.getAllOnce().filter { it.id !in disabled && it.content.isNotBlank() }
        val active = enabled.joinToString("\n\n") { it.content.trim() }.takeIf { it.isNotBlank() }
        if (active != null) {
            DebugLogger.log(DebugLevel.CALC, "PHONE", "提示词注入 ${active.length} 字（${enabled.size} 条生效）")
        }
        var sys = if (active.isNullOrBlank()) phoneHint else "$phoneHint\n\n$active"
        val behaviorText = EmotionInjectGate.describeCurrent(app, character)
        if (behaviorText.isNotBlank()) sys += "\n\n" + behaviorText
        return sys
    }


    private fun startWorkers() {
        scope.launch(Dispatchers.IO) {
            val preferLocal = YoruPrismParams.bool(app, YoruPrismParams.PHONE_LOCAL_TTS_FIRST)
            for (seg in sentenceQueue) {
                if (seg.gen != gen.get()) {
                    finishOne()
                    continue
                }
                val t0 = System.currentTimeMillis()
                val pcm = Tts.synthesizePcm(app, seg.sentence, preferLocal)
                if (pcm == null) {
                    DebugLogger.log(
                        DebugLevel.ERROR, "PHONE",
                        "语音合成失败（这句跳过）：${seg.sentence.take(20)}"
                    )
                    finishOne()
                    continue
                }
                DebugLogger.log(
                    DebugLevel.CALC, "PHONE",
                    ("合成用时 ${System.currentTimeMillis() - t0}ms（${pcm.engine}，" +
                        "${seg.sentence.length}字 → %.1fs 音频）：${seg.sentence.take(16)}")
                        .format(pcm.bytes.size / 2f / pcm.sampleRate)
                )
                if (seg.gen != gen.get()) {
                    finishOne()
                    continue
                }
                clipQueue.trySend(Clip(seg.gen, pcm.bytes, pcm.sampleRate))
            }
        }
        scope.launch(Dispatchers.IO) {
            for (clip in clipQueue) handleClip(clip)
        }
    }

    private fun handleClip(clip: Clip) {
        if (clip.gen != gen.get()) {
            finishOne()
            return
        }
        try {
            val t = ensureTrack(clip.rate)
            if (t == null) {
                finishOne()
                return
            }
            if (_phase.value != Phase.SPEAKING) {
                _phase.value = Phase.SPEAKING
                _statusText.value = "说话中…"
                speakStartedAt = System.currentTimeMillis()
                if (!firstAudioLogged) {
                    firstAudioLogged = true
                    DebugLogger.log(
                        DebugLevel.CALC, "PHONE",
                        "首句出声：距用户说完 %.1fs".format((speakStartedAt - turnStartAt) / 1000f)
                    )
                }
            }
            var off = 0
            val step = 2048
            while (off < clip.bytes.size) {
                if (clip.gen != gen.get()) break
                val n = minOf(step, clip.bytes.size - off)
                val w = t.write(clip.bytes, off, n, AudioTrack.WRITE_BLOCKING)
                if (w <= 0) break
                off += w
            }
        } catch (e: Throwable) {
            Log.e("YoruPrismPhone", "播放失败：${e.message}", e)
            releaseTrack()
        } finally {
            finishOne()
        }
    }

    private fun ensureTrack(rate: Int): AudioTrack? {
        track?.let { if (trackRate == rate) return it }
        releaseTrack()
        return try {
            val minBuf = AudioTrack.getMinBufferSize(
                rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            val t = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .build()
                )
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(maxOf(minBuf, 8192))
                .build()
            t.play()
            track = t
            trackRate = rate
            t
        } catch (e: Throwable) {
            Log.e("YoruPrismPhone", "音轨创建失败：${e.message}", e)
            null
        }
    }

    private fun releaseTrack() {
        try {
            track?.pause()
            track?.flush()
        } catch (_: Throwable) {
        }
        try {
            track?.stop()
        } catch (_: Throwable) {
        }
        try {
            track?.release()
        } catch (_: Throwable) {
        }
        track = null
        trackRate = 0
    }

    private fun finishOne() {
        if (pending.decrementAndGet() <= 0) {
            pending.set(0)
            turnDone?.complete(Unit)
        }
    }

    private fun interruptAudio() {
        gen.incrementAndGet()
        turnActive = false
        while (sentenceQueue.tryReceive().isSuccess) {   }
        while (clipQueue.tryReceive().isSuccess) {   }
        pending.set(0)
        turnDone?.complete(Unit)
        releaseTrack()
    }


    private suspend fun writeCallMemory() {
        if (!MemoryPrefs.enabled(app)) {
            DebugLogger.log(DebugLevel.INFO, "PHONE", "向量记忆未启用 → 通话内容不写记忆")
            return
        }
        val lines = synchronized(lineLock) { callLines.toList() }
        if (lines.isEmpty()) return
        val transcript = lines.takeLast(40).joinToString("\n")
        val drafts = mutableListOf<MemoryDraft>()

        val userTexts = lines.asSequence()
            .filter { it.startsWith("用户：") }
            .map { it.removePrefix("用户：") }
            .toList()
        for (t in userTexts.takeLast(6)) {
            drafts += runCatching { MemorySummarizer.extractFact(app, t) }
                .getOrDefault(emptyList())
        }
        if (lines.size >= 2) {
            drafts += runCatching { MemorySummarizer.summarize(app, transcript) }
                .getOrDefault(emptyList())
        }

        var wrote = 0
        for (d in drafts) {
            val ok = runCatching { memStore.write(d.content, d.type, d.importance) }.isSuccess
            if (ok) wrote++
        }
        DebugLogger.log(
            DebugLevel.INFO, "PHONE",
            "通话记忆写入 $wrote 条（用户发言 ${userTexts.size} 句，素材 ${lines.size} 行）" +
                if (wrote > 0) "：${drafts.joinToString("；") { it.content }.take(120)}" else ""
        )
    }
}

private class SentenceSplitter(private val onSentence: (String) -> Unit) {

    private companion object {
        val BREAKS = charArrayOf('。', '！', '？', '；', '!', '?', ';', '…', '\n')
        val SOFT_BREAKS = charArrayOf('，', ',', '、', '：', ':')
        const val SOFT_MAX = 40

        const val FIRST_MIN_CLAUSE = 4
        const val FIRST_MAX = 10
    }

    private val buf = StringBuilder()

    private var first = true

    fun feed(delta: String) {
        buf.append(delta)
        drain(force = false)
    }

    fun flush() = drain(force = true)

    private fun drain(force: Boolean) {
        var f = force
        while (true) {
            val s = cut(f) ?: return
            if (s.isNotBlank()) onSentence(s)
            f = false
        }
    }

    private fun cut(force: Boolean): String? {
        if (buf.isEmpty()) return null
        val text = buf.toString()
        for (i in text.indices) {
            if (text[i] in BREAKS) {
                val s = text.substring(0, i + 1).trim()
                buf.delete(0, i + 1)
                first = false
                return s
            }
            if (first && i + 1 >= FIRST_MIN_CLAUSE && text[i] in SOFT_BREAKS) {
                val s = text.substring(0, i + 1).trim()
                buf.delete(0, i + 1)
                first = false
                return s
            }
        }
        if (first && text.length >= FIRST_MAX) {
            buf.delete(0, text.length)
            first = false
            return text.trim()
        }
        if (text.length >= SOFT_MAX) {
            var at = -1
            for (i in text.indices.reversed()) {
                if (text[i] in SOFT_BREAKS) {
                    at = i
                    break
                }
            }
            val cutAt = if (at > 0) at + 1 else text.length
            val s = text.substring(0, cutAt).trim()
            buf.delete(0, cutAt)
            return s
        }
        if (force) {
            buf.setLength(0)
            return text.trim()
        }
        return null
    }
}
