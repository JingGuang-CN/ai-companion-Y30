package com.y30.app.ui.phone

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.util.Log
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.Message
import com.y30.app.data.llmText
import com.y30.app.data.PromptPrefs
import com.y30.app.data.Y30Database
import com.y30.app.data.Y30Params
import com.y30.app.domain.character.EmotionInjectGate
import com.y30.app.domain.character.CharacterHolder
import com.y30.app.domain.heartbeat.HeartbeatEngine
import com.y30.app.memory.MemoryDraft
import com.y30.app.memory.MemoryPrefs
import com.y30.app.memory.MemoryStore
import com.y30.app.memory.MemorySummarizer
import com.y30.app.net.GenerationHandle
import com.y30.app.net.LlmChatMessage
import com.y30.app.net.PhoneLlm
import com.y30.app.stt.Stt
import com.y30.app.tts.Tts
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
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

/**
 * 打电话的通话引擎：一个「句级流水线」的实时语音对话状态机。
 *
 * 链路（每个用户轮次）：
 * ```
 * 麦克风 → 本地流式 STT（实时出字）→ 说完（端点判定）→ 落库
 *        → 主模型【流式】生成 → 按句切分 → 逐句本地神经 TTS → 长驻 AudioTrack 连续播放
 * ```
 * 为什么按句切：模型整段生成要好几秒，等整段说完再合成，电话里就是干等。
 * 第一句一合成完就开始出声，后面的句子边合成边接上，才有通话感。
 *
 * 打断（barge-in）：AI 出声期间麦克风不关，用 [Stt.partial]（实时识别结果）当作插话信号 ——
 * 认出「打断门槛」那么多个字就立刻掐断 AI 的语音、作废本轮回复，用户接着说的话题成为新一轮。
 * 采集走 `VOICE_COMMUNICATION` + 播放走 `USAGE_VOICE_COMMUNICATION`，可启用平台回声消除（AEC），
 * 否则 AI 自己的声音会被麦克风收回去、自己打断自己（见 [Y30Params.PHONE_BARGE_MIN_CHARS] 的说明）。
 *
 * 关于"通话内容"：用户要求通话界面只显示时长，不逐句显示文本；
 * 但每一句仍然如实落库（同一段会话、记忆共享），挂断后回聊天页可以看到。
 * 挂断时再把整通电话概括成记忆写入向量库。
 *
 * 生命周期：由 [PhoneScreen] 的 `remember` 创建、`onDispose` 调用 [hangup]。
 */
class PhoneEngine(context: Context) {

    enum class Phase { CONNECTING, LISTENING, THINKING, SPEAKING, ENDED }

    private val app = context.applicationContext
    private val dao = Y30Database.get(app).messageDao()
    private val convDao = Y30Database.get(app).conversationDao()
    private val promptDao = Y30Database.get(app).promptDao()

    /** 通话与打字共享「当前对话」：落库和取历史都用同一个会话 id。 */
    private fun cid(): String = ConversationPrefs.currentId(app)
    private suspend fun touchCurrent(cid: String) = convDao.touch(cid, System.currentTimeMillis())
    private val memStore = MemoryStore(app)
    private val character = CharacterHolder.get(app)
    private val heartbeat = HeartbeatEngine(app)
    private val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    // ------- 对外状态（通话界面只订阅这些，不显示任何对话文本）-------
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

    /** 通话内的工作协程（计时 / 合成 / 播放 / 打断监听）——挂断时整体取消。 */
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    /** 挂断后的收尾（写记忆）专用：不能随通话结束被取消，否则记忆就丢了。 */
    private val bgScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // ------- 流水线 -------
    /** AI 决定要说的话（尚未合成），由流式回调按句塞进来。 */
    private val sentenceQueue = Channel<Seg>(Channel.UNLIMITED)

    /** 合成好的音频片段，交给播放器。 */
    private val clipQueue = Channel<Clip>(Channel.UNLIMITED)

    /** 音频代次：每次新一轮对话或被"打断"都会 +1，让在途的旧音频全部作废。 */
    private val gen = AtomicInteger(0)

    /** 本轮还有几句没播完；归零即代表"这一轮说完了"。 */
    private val pending = AtomicInteger(0)
    private var turnDone: CompletableDeferred<Unit>? = null

    private var track: AudioTrack? = null
    private var trackRate = 0

    @Volatile private var turnJob: Job? = null

    /** 本轮 SSE 连接的控制柄：挂断/插话时直接断流，而不是只 cancel 一个卡在 readLine 的协程。 */
    @Volatile private var turnControl: GenerationHandle? = null

    /** 是否有一轮 AI 回复正在进行（用于打断判定与状态收尾）。 */
    @Volatile private var turnActive = false

    @Volatile private var mutedFlag = false

    /** AI 开始出声的时刻：开头一小段不判打断（等回声消除收敛，也避免刚开口就被切）。 */
    @Volatile private var speakStartedAt = 0L

    /** 本轮"用户说完"的时刻与首句是否已出声 —— 只用于记录实时性（说完→出声）耗时。 */
    @Volatile private var turnStartAt = 0L
    @Volatile private var firstAudioLogged = false

    private var startedAt = 0L
    private var turnCount = 0
    private var spokenChars = 0

    /** 通话逐句记录（挂断后概括写记忆用）。用户明确要求界面不显示，但内容要留下来。 */
    private val callLines = mutableListOf<String>()
    private val lineLock = Any()

    private data class Seg(val gen: Int, val sentence: String)
    private data class Clip(val gen: Int, val bytes: ByteArray, val rate: Int)

    // ==================== 通话生命周期 ====================

    fun start() {
        if (_phase.value != Phase.CONNECTING) return
        startedAt = System.currentTimeMillis()
        turnCount = 0
        spokenChars = 0
        synchronized(lineLock) { callLines.clear() }

        // 聊天页的语音输入可能还占着麦克风：先让出来，否则通话开不了麦
        if (Stt.busy) Stt.cancel()

        _speakerOn.value = Y30Params.bool(app, Y30Params.PHONE_SPEAKER_DEFAULT)
        applyAudioRoute()
        DebugLogger.log(
            DebugLevel.INFO, "PHONE",
            "通话开始（${if (_speakerOn.value) "免提" else "听筒"}，" +
                "允许打断=${Y30Params.bool(app, Y30Params.PHONE_BARGE_ENABLED)}，" +
                "打断门槛=${Y30Params.int(app, Y30Params.PHONE_BARGE_MIN_CHARS)}字，" +
                "模型思考=${if (Y30Params.bool(app, Y30Params.PHONE_DISABLE_THINKING)) "关（开口更快）" else "默认开（先想后说）"}，" +
                "每轮≤${Y30Params.int(app, Y30Params.PHONE_REPLY_MAX_CHARS)}字）"
        )

        startWorkers()
        scope.launch { timerLoop() }
        scope.launch { bargeLoop() }

        _phase.value = Phase.LISTENING
        _statusText.value = "正在聆听…"
        ensureListening()
    }

    /** 挂断：停一切音频、恢复系统音频模式、如实记录时长、后台把通话内容概括进记忆。 */
    fun hangup(reason: String = "未知") {
        if (_phase.value == Phase.ENDED) return
        _phase.value = Phase.ENDED
        turnActive = false
        turnControl?.cancel()      // 断开正在跑的 SSE，避免挂断后模型还在生成
        turnJob?.cancel()
        turnJob = null
        interruptAudio()
        if (Stt.busy) Stt.cancel()

        // 恢复系统音频：不恢复会让整机音频行为异常（听筒/免提卡在通话模式）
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
        // 路由变了：丢掉当前音轨，下一句按新路由重建（否则声音还可能从旧设备出）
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

    /**
     * 刚拿到麦克风权限（或用户主动要求重新开麦）时调用：
     * 权限被拒时 [Stt.start] 只会回一句错误、不会自动重试，得由界面在授权成功后明确喊一声。
     */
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

    // ==================== 听：麦克风 ====================

    private fun ensureListening() {
        if (mutedFlag || _phase.value == Phase.ENDED) return
        if (Stt.busy) return
        // callMode=true → VOICE_COMMUNICATION 采集源（回声消除），通话专用；
        // 聊天页的语音输入仍走原来的 VOICE_RECOGNITION，不受影响。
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

    /** STT 说完一句（或到达录音上限）后的回调。主线程回调。 */
    private fun onUserFinal(text: String) {
        if (_phase.value == Phase.ENDED) return
        val t = text.trim()
        if (t.isBlank()) {
            // 没听清 / 只是静音：继续听，不打断通话
            ensureListening()
            return
        }
        // 用户抢话后 STT 才出最终结果，或用户在 AI 思考期间插话 → 都在这里作废上一轮
        turnControl?.cancel()
        turnJob?.cancel()
        interruptAudio()
        val job = scope.launch { runTurn(t) }
        turnJob = job
    }

    /**
     * 打断监听：AI 出声期间，只要实时识别结果达到门槛字数，就判定用户插话。
     * 只在 [Phase.SPEAKING] 阶段生效 —— 没在出声时无需打断，用户的话会照常走完整流程。
     */
    private suspend fun bargeLoop() {
        Stt.partial.collect { p ->
            if (!turnActive || _phase.value != Phase.SPEAKING) return@collect
            if (!Y30Params.bool(app, Y30Params.PHONE_BARGE_ENABLED)) return@collect
            // 刚开口的前 700ms 不判：等 AEC 收敛，也避免 AI 第一个字的爆音被当成插话
            if (System.currentTimeMillis() - speakStartedAt < 700) return@collect
            val need = Y30Params.int(app, Y30Params.PHONE_BARGE_MIN_CHARS)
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

    // ==================== 一轮对话 ====================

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
            character.onUserInput() // 通话里说完一句也算用户输入一轮 → 孤独 -10
            heartbeat.onUserMessage(turnCid, "打电话时用户说话")
            synchronized(lineLock) { callLines.add("用户：$userText") }
            DebugLogger.log(
                DebugLevel.INFO, "PHONE",
                "第 ${turnCount} 轮 · 用户(${userText.length}字)：${userText.take(24)}"
            )
            // 麦克风立刻交还给"听"：AI 说话期间用户也能随时抢话（打断的前提）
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
                // 挂断/插话：连接已由控制柄断开，不当成模型失败，也不往时间线写「通话中断」。
                DebugLogger.log(DebugLevel.INFO, "PHONE", "本轮已停止：SSE 连接已断开")
                saveSpoken(spoken)
                return
            }
            if (pending.get() == 0) done.complete(Unit)   // 没有可说的句子 → 不必等音频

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
                    // 一句都没说出口：如实落库，别让用户以为通话正常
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
                // 已被打断：说出去的那部分仍然如实落库
                saveSpoken(spoken)
            }
        } catch (e: CancellationException) {
            // 被打断：用 NonCancellable 保证"已经说出去的话"一定写进会话
            withContext(NonCancellable) { saveSpoken(spoken) }
            throw e
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, "PHONE", "本轮异常：${e.message}")
            _statusText.value = "出错了：${e.message}"
        }
    }

    /** AI 说过的话落库（同一段会话 → 与打字聊天共享记忆与上下文）。 */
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

    /**
     * 拼装本轮上下文：与聊天页**同一套**来源 —— 最近 N 条历史 + 同一条 system
     * （电话版行为说明 + 提示词页里全部未关闭的提示词 + 角色行为指示）+ 相关记忆注入。
     * 只有这样电话里和打字时才是同一个人格、同一份记忆。
     */
    private suspend fun buildHistory(): List<LlmChatMessage> {
        val history = dao.getByConversation(cid())
            .takeLast(Y30Params.int(app, Y30Params.HISTORY_MESSAGES).coerceAtLeast(2))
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
                    // 模板被禁用/改空时 render 返回空串：不能覆盖用户原话（同 ChatViewModel）
                    if (rendered.isNotBlank()) history[lastUser] = history[lastUser].copy(content = rendered)
                }
            }
        }
        return history
    }

    private suspend fun buildSystemPrompt(): String {
        // 每轮字数上限来自参数：直接决定"你多久能听到它开口"，所以要求写在最前面
        val maxChars = Y30Params.int(app, Y30Params.PHONE_REPLY_MAX_CHARS)
        // 全文可在「设置 → 提示词 → 内置提示词 → 主聊天」改写；{{maxChars}} 由上面的参数填入。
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

    // ==================== 合成 + 播放 ====================

    private fun startWorkers() {
        // 合成工人：逐句合成（顺序执行，避免并发抢 sherpa 引擎）
        scope.launch(Dispatchers.IO) {
            val preferLocal = Y30Params.bool(app, Y30Params.PHONE_LOCAL_TTS_FIRST)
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
                // 合成耗时探针：慢到底慢在模型还是慢在语音合成，靠这行日志才分得清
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
        // 播放工人：长驻音轨连续写，句与句之间不断流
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
                // 实时性探针：从"用户说完"到"AI 第一句真的出声"隔了多久。打电话最看这个数字。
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
            Log.e("Y30Phone", "播放失败：${e.message}", e)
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
                        // 通话语音通道：配合 VOICE_COMMUNICATION 采集，平台才会启用回声消除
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
            Log.e("Y30Phone", "音轨创建失败：${e.message}", e)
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

    /** 一句播完（或这一句已被作废）；全部播完则通知本轮结束。 */
    private fun finishOne() {
        if (pending.decrementAndGet() <= 0) {
            pending.set(0)
            turnDone?.complete(Unit)
        }
    }

    /** 立即掐断 AI 的语音并作废在途音频，同时结束本轮的"等音频"等待。 */
    private fun interruptAudio() {
        gen.incrementAndGet()
        turnActive = false
        while (sentenceQueue.tryReceive().isSuccess) { /* 丢掉还没合成的句子 */ }
        while (clipQueue.tryReceive().isSuccess) { /* 丢掉还没播的音频 */ }
        pending.set(0)
        turnDone?.complete(Unit)
        releaseTrack()
    }

    // ==================== 挂断后：写记忆 ====================

    /**
     * 把整通电话里"用户提到的内容"概括进向量记忆 + 提炼稳定事实。
     * 用的是与聊天页同一套提炼器；失败只记日志，不编造记忆。
     */
    private suspend fun writeCallMemory() {
        if (!MemoryPrefs.enabled(app)) {
            DebugLogger.log(DebugLevel.INFO, "PHONE", "向量记忆未启用 → 通话内容不写记忆")
            return
        }
        val lines = synchronized(lineLock) { callLines.toList() }
        if (lines.isEmpty()) return
        val transcript = lines.takeLast(40).joinToString("\n")
        val drafts = mutableListOf<MemoryDraft>()

        // ① 逐条提炼用户说过的稳定信息（住址/职业/偏好这类），只看最后若干句，避免刷 API
        val userTexts = lines.asSequence()
            .filter { it.startsWith("用户：") }
            .map { it.removePrefix("用户：") }
            .toList()
        for (t in userTexts.takeLast(6)) {
            drafts += runCatching { MemorySummarizer.extractFact(app, t) }
                .getOrDefault(emptyList())
        }
        // ② 整通电话再概括一次（事件/话题），即使没有稳定事实也留下"聊过什么"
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

/**
 * 按句切分模型流式输出的正文，让 TTS 能"边到边合成"。
 *
 * 切点：句末标点（。！？；!?;… 与换行）优先；一直没标点且已过长时，退而在最近的逗号处切；
 * 只能硬切时也不会让一句拖过 [SOFT_MAX] 字 —— 否则电话会长时间没声。
 * 切出来的片**保留标点**，TTS 的停顿听起来更像人说话。
 */
private class SentenceSplitter(private val onSentence: (String) -> Unit) {

    private companion object {
        val BREAKS = charArrayOf('。', '！', '？', '；', '!', '?', ';', '…', '\n')
        val SOFT_BREAKS = charArrayOf('，', ',', '、', '：', ':')
        const val SOFT_MAX = 40

        /**
         * 首句的两个提前量：电话最怕"半天不出声"，所以第一片不等句号 ——
         * 只要凑够 [FIRST_MIN_CLAUSE] 个字又碰到逗号/顿号，就先合成先出声；
         * 连逗号都没有就一直攒到 [FIRST_MAX] 个字硬切（宁可语气断一下，也别让用户干等）。
         * 之后的句子恢复常规切法（等句末标点），语气更完整。
         *
         * 实测（2026-09-25，见 trae.log）：模型的逗号常落在首句句尾（如"刚在窗边晒太阳呢，"9 字），
         * 这种情况下两个提前量都够不着，首句仍是 9 字 → 合成仍是 2~3 秒。
         * 所以这两条只是兜底；真正让首句变短的是 system 提示词里那条"第一句要短"的要求。
         */
        const val FIRST_MIN_CLAUSE = 4
        const val FIRST_MAX = 10
    }

    private val buf = StringBuilder()

    /** 是否还没吐出过第一片（决定要不要"抢着先出声"）。 */
    private var first = true

    fun feed(delta: String) {
        buf.append(delta)
        drain(force = false)
    }

    /** 流结束：把剩下的半句也说出去，不要憋着。 */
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
            // 首片抢时间：凑够 FIRST_MIN_CLAUSE 个字后遇到逗号就先出声，不等句号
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