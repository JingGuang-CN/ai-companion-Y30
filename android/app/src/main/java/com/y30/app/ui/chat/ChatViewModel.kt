package com.y30.app.ui.chat

import android.app.Application
import android.content.Context
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.y30.app.data.ImageStore
import com.y30.app.data.AudioStore
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.Conversation
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ConversationProfile
import com.y30.app.data.ImageRef
import com.y30.app.data.ImageRefs
import com.y30.app.data.ImageSeq
import com.y30.app.data.Message
import com.y30.app.data.Y30Database
import com.y30.app.data.allImagePaths
import com.y30.app.data.llmText
import com.y30.app.memory.MemoryPrefs
import com.y30.app.memory.MemoryStore
import com.y30.app.data.PromptPrefs
import com.y30.app.data.ProfileOverrides
import com.y30.app.data.ProfileV2
import com.y30.app.data.Y30Params
import com.y30.app.data.ConversationRouter
import com.y30.app.memory.MemorySummarizer
import com.y30.app.net.ApiConfig
import com.y30.app.net.Llm
import com.y30.app.net.GenerationHandle
import com.y30.app.net.LlmChatMessage
import com.y30.app.net.SpokenPhrase
import com.y30.app.net.TokenScheduler
import com.y30.app.net.VisionClient
import com.y30.app.domain.heartbeat.HeartbeatEngine
import com.y30.app.domain.heartbeat.SendGate
import com.y30.app.domain.character.ConversationScope
import com.y30.app.domain.character.EmotionInjectGate
import com.y30.app.domain.character.CharacterHolder
import com.y30.app.domain.character.CharacterJudge
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlin.random.Random

@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val dao = Y30Database.get(app).messageDao()
    private val convDao = Y30Database.get(app).conversationDao()

    private val promptDao = Y30Database.get(app).promptDao()

    private val memStore = MemoryStore(app)

    private val _currentId = MutableStateFlow(ConversationPrefs.currentId(app))
    val currentId: StateFlow<String> = _currentId.asStateFlow()

    val conversations: StateFlow<List<com.y30.app.data.ConversationSummary>> = convDao.observeSummaries()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val currentTitle: StateFlow<String> = combine(conversations, _currentId) { list, id ->
        list.find { it.id == id }?.title ?: "主对话"
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "主对话")

    val messages: StateFlow<List<Message>> = _currentId
        .flatMapLatest { cid -> dao.observeByConversation(cid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    private val _sendingIds = MutableStateFlow<Set<String>>(emptySet())
    val isSending: StateFlow<Boolean> = combine(_sendingIds, _currentId) { set, id -> set.contains(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private fun isBusy(cid: String) = _sendingIds.value.contains(cid)
    private fun markSending(cid: String, busy: Boolean) {
        _sendingIds.value = if (busy) _sendingIds.value + cid else _sendingIds.value - cid
    }
    private suspend fun touch(cid: String) = convDao.touch(cid, System.currentTimeMillis())

    private val _stagedImages = MutableStateFlow<List<String>>(emptyList())
    val stagedImages: StateFlow<List<String>> = _stagedImages.asStateFlow()

    private fun protectedImagePaths(): Set<String> = runCatching {
        (dao.getAllSync().flatMap { it.allImagePaths() } + _stagedImages.value).toSet()
    }.getOrDefault(_stagedImages.value.toSet())

    fun stageImages(uris: List<Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) {
            val room = (ImageRefs.MAX_PER_MESSAGE - _stagedImages.value.size).coerceAtLeast(0)
            if (room == 0) return@launch
            val protected = protectedImagePaths()
            val paths = uris.take(room).mapNotNull { ImageStore.saveImage(getApplication(), it, protected) }
            if (paths.isNotEmpty()) _stagedImages.value = _stagedImages.value + paths
        }
    }

    fun removeStagedImage(path: String) {
        if (path !in _stagedImages.value) return
        _stagedImages.value = _stagedImages.value - path
        viewModelScope.launch(Dispatchers.IO) { ImageStore.deleteImage(path) }
    }

    private fun clearStaged() {
        val old = _stagedImages.value
        _stagedImages.value = emptyList()
        if (old.isEmpty()) return
        viewModelScope.launch(Dispatchers.IO) { old.forEach { ImageStore.deleteImage(it) } }
    }

    override fun onCleared() {
        clearStaged()
        super.onCleared()
    }

    private data class ActiveGeneration(val job: Job, val control: GenerationHandle)
    private val activeGenerations = java.util.concurrent.ConcurrentHashMap<String, ActiveGeneration>()

    private val _pausedIds = MutableStateFlow<Set<String>>(emptySet())
    val isPaused: StateFlow<Boolean> = combine(_pausedIds, _currentId) { set, id -> set.contains(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private fun startGeneration(cid: String, body: suspend (GenerationHandle) -> Unit) {
        val control = GenerationHandle()
        val job = viewModelScope.launch { body(control) }
        activeGenerations[cid] = ActiveGeneration(job, control)
        job.invokeOnCompletion {
            if (activeGenerations[cid]?.job === job) {
                activeGenerations.remove(cid)
                _pausedIds.value = _pausedIds.value - cid
                markSending(cid, false)
            }
        }
    }

    fun stopGenerating() {
        val cid = currentId.value
        val g = activeGenerations[cid] ?: return
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户停止生成：断开请求 · 会话$cid")
        g.control.cancel()
        g.job.cancel()
        _pausedIds.value = _pausedIds.value - cid
        markSending(cid, false)
    }

    fun pauseGenerating() {
        val cid = currentId.value
        activeGenerations[cid]?.control?.pause() ?: return
        _pausedIds.value = _pausedIds.value + cid
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户暂停生成 · 会话$cid")
    }

    fun resumeGenerating() {
        val cid = currentId.value
        activeGenerations[cid]?.control?.resume() ?: return
        _pausedIds.value = _pausedIds.value - cid
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户继续生成 · 会话$cid")
    }

    private val engine = HeartbeatEngine(getApplication())

    private val character = CharacterHolder.get(getApplication())

    init {
        character.openBox = character.openBoxPref
        CharacterHolder.ensureInitialized(getApplication())
        viewModelScope.launch {
            if (convDao.getById(ConversationPrefs.DEFAULT_ID) == null) {
                runCatching {
                    convDao.insert(Conversation(id = ConversationPrefs.DEFAULT_ID, title = "主对话"))
                }
            }
            if (convDao.getById(_currentId.value) == null) selectConversation(ConversationPrefs.DEFAULT_ID)
            ConversationRouter.consumePending().takeIf { it.isNotBlank() }?.let { cid ->
                if (convDao.getById(cid) != null) selectConversation(cid)
            }
            ConversationRouter.requests.collect { cid ->
                if (convDao.getById(cid) != null) selectConversation(cid)
            }
        }
    }

    fun selectConversation(id: String) {
        if (id == _currentId.value) return
        clearStaged()
        val from = _currentId.value
        ConversationScope.onSwitch(getApplication(), from, id)
        _currentId.value = id
        ConversationPrefs.setCurrentId(getApplication(), id)
    }

    fun newConversation(preset: String = ProfileV2.PRESET_COMPANION) = viewModelScope.launch {
        val now = System.currentTimeMillis()
        val id = ConversationPrefs.newId()
        convDao.insert(
            Conversation(id = id, title = ConversationPrefs.NEW_TITLE, createdAt = now, updatedAt = now)
        )
        selectConversation(id)
        ProfileV2.applyPreset(getApplication(), id, preset)
    }

    fun renameConversation(id: String, raw: String) {
        val t = raw.trim().replace(Regex("\\s+"), " ").take(30)
        if (t.isBlank()) return
        viewModelScope.launch { convDao.rename(id, t, System.currentTimeMillis()) }
    }

    fun deleteConversation(id: String) {
        if (id == ConversationPrefs.DEFAULT_ID) return
        viewModelScope.launch {
            dropMessages(id)
            dao.clearByConversation(id)
            convDao.deleteById(id)
            if (_currentId.value == id) selectConversation(ConversationPrefs.DEFAULT_ID)
            ConversationProfile.delete(getApplication(), id)
        }
    }

    fun clearConversation(id: String) {
        viewModelScope.launch {
            dropMessages(id)
            dao.clearByConversation(id)
            touch(id)
        }
    }

    fun clearCurrentConversation() = clearConversation(_currentId.value)

    private suspend fun dropMessages(cid: String) {
        dao.getByConversation(cid).forEach {
            it.allImagePaths().forEach { p -> ImageStore.deleteImage(p) }
            it.audioPath?.let { p -> AudioStore.deleteAudio(p) }
        }
    }

    private suspend fun maybeAutoTitle(cid: String, text: String) {
        val c = convDao.getById(cid) ?: return
        if (c.title != ConversationPrefs.NEW_TITLE) return
        if (dao.countByConversation(cid) > 1) return
        val title = text.trim().replace(Regex("\\s+"), " ").take(14)
        if (title.isNotBlank()) convDao.rename(cid, title, System.currentTimeMillis())
    }

    fun sendDraft(raw: String) {
        val text = raw.trim()
        val cid = currentId.value
        val paths = _stagedImages.value
        if ((text.isEmpty() && paths.isEmpty()) || isBusy(cid)) return
        _stagedImages.value = emptyList()
        engine.onUserMessage(cid, if (paths.isEmpty()) "用户发文字" else "用户发图文")
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户发送(${text.length}字 / ${paths.size}图) · 会话$cid")
        startGeneration(cid) { control ->
            character.onUserInput()
            sendMessage(paths, text, cid, control)
        }
    }

    fun sendText(raw: String) = sendDraft(raw)

    fun sendImage(uri: Uri) {
        val cid = currentId.value
        if (isBusy(cid)) return
        engine.onUserMessage(cid, "用户发图片")
        startGeneration(cid) { control ->
            character.onUserInput()
            val path = withContext(Dispatchers.IO) {
                ImageStore.saveImage(getApplication(), uri, protectedImagePaths())
            } ?: return@startGeneration
            sendMessage(listOf(path), "", cid, control)
        }
    }

    private suspend fun sendMessage(
        paths: List<String>,
        text: String,
        cid: String,
        control: GenerationHandle
    ) {
        val all = dao.getByConversation(cid)
        val firstNo = ImageSeq.next(getApplication(), cid, paths.size, ImageSeq.currentMax(all))
        var refs = paths.mapIndexed { i, p -> ImageRef(firstNo + i, p) }

        val id = dao.insert(
            Message(
                role = "user",
                text = text,
                imagePath = paths.firstOrNull(),
                imageRefs = if (refs.isEmpty()) null else ImageRefs.encode(refs),
                conversationId = cid
            )
        )
        touch(cid)
        maybeAutoTitle(cid, text.ifBlank { "图片消息" })
        if (text.isNotBlank()) maybeRunF3(text)

        if (refs.isNotEmpty()) {
            if (ApiConfig.load(getApplication()).visionUsable()) {
                for (batch in refs.chunked(3)) {
                    val answers = coroutineScope {
                        batch.map { r ->
                            async(Dispatchers.IO) {
                                r.no to VisionClient.describeImage(getApplication(), r.path)
                            }
                        }.awaitAll()
                    }
                    for ((no, result) in answers) {
                        val desc = result.getOrNull()?.trim()
                        if (!desc.isNullOrBlank()) {
                            refs = ImageRefs.withCaption(refs, no, desc)
                            DebugLogger.log(DebugLevel.INFO, "VISION", "图#$no 首看完成(${desc.length}字)：${desc.take(40)}")
                        } else {
                            DebugLogger.log(
                                DebugLevel.ERROR, "VISION",
                                "图#$no 首看失败：${result.exceptionOrNull()?.message}"
                            )
                        }
                    }
                    dao.updateImageRefs(id, ImageRefs.encode(refs))
                }
            } else {
                DebugLogger.log(
                    DebugLevel.WARN, "VISION",
                    "未配置图片识别模型 → 这批图没有速览索引（可在 设置 → API 配置 → 图片识别模型 补上）"
                )
            }
        }
        respond(cid, control)
    }

    private suspend fun maybeRunF3(userText: String) {
        val app = getApplication<Application>()
        if (!com.y30.app.domain.heartbeat.F3Prefs.enabled(app)) return
        if (!ProfileV2.proactive(app, ConversationPrefs.currentId(app))) return
        if (userText.isBlank()) return
        try {
            val v = com.y30.app.domain.heartbeat.F3.judge(app, userText)
            if (v.restDay != null) {
                com.y30.app.domain.heartbeat.F3.apply(app, v)
                com.y30.app.domain.heartbeat.F3Prefs.setLastSummary(
                    app,
                    (if (v.restDay) "休息日" else "工作日/补课") + "｜" + (v.dateKey ?: "今天") + "｜" + v.reason
                )
            } else if (!v.ok) {
                com.y30.app.domain.heartbeat.F3Prefs.setLastSummary(app, "本轮未判定成功：${v.reason}")
            }
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.WARN, "F3", "判定异常（已忽略）：${e.message}")
        }
    }

    private fun stripReasoning(s: String): String {
        var r = s
        for (t in REASONING_TAGS) {
            r = reasoningBlockRegex(t).replace(r, "")
        }
        return r.trim()
    }

    private fun inlineReasoning(s: String): String {
        val parts = ArrayList<String>()
        for (t in REASONING_TAGS) {
            for (m in reasoningBlockRegex(t).findAll(s)) {
                val txt = m.groupValues.getOrNull(1)?.trim().orEmpty()
                if (txt.isNotEmpty()) parts += txt
            }
        }
        return parts.joinToString("\n\n")
    }

    private fun reasoningBlockRegex(tag: String): Regex =
        Regex("""<\s*$tag[^>]*>([\s\S]*?)<\s*/\s*$tag\s*>""", RegexOption.IGNORE_CASE)

    private companion object {
        private val REASONING_TAGS = listOf(
            "thinking", "thought", "reasoning", "reason", "analysis", "reflect", "review",
            "思考和内部过程", "思考", "天p", "ten", "think"
        )
    }

    private suspend fun respond(cid: String, control: GenerationHandle? = null) {
        val allMessages = dao.getByConversation(cid)
        val convo = allMessages.map { LlmChatMessage(it.role, it.llmText()) }
        val maxCount = Y30Params.int(getApplication(), Y30Params.HISTORY_MESSAGES)
        val maxTokens = Y30Params.int(getApplication(), Y30Params.CONTEXT_BUDGET_TOKENS)
        val picked = TokenScheduler.pickStart(convo, maxCount, maxTokens)
        val history = convo.subList(picked.start, convo.size).toMutableList()
        DebugLogger.log(
            DebugLevel.CALC, "CHAT",
            "上下文调度：带 ${picked.count}/${convo.size} 条（起点 #${picked.start}），" +
                "估算 ${picked.tokens} token（条数上限 $maxCount，预算 $maxTokens）"
        )

        val voiceHint = BuiltinPrompts.text("chat.voice_hint")

        val customPromptsOn = ProfileV2.customPromptsEnabled(getApplication(), cid)
        val disabledPromptIds = PromptPrefs.disabledIds(getApplication())
        val enabledPrompts = if (!customPromptsOn) emptyList() else promptDao.getAllOnce()
            .filter { it.content.isNotBlank() }
            .filter { row ->
                val sha = ProfileV2.promptSha(row.content)
                ProfileV2.customPromptEnabled(getApplication(), cid, sha) { row.id !in disabledPromptIds }
            }
        val activeText = enabledPrompts.joinToString("\n\n") { it.content.trim() }.takeIf { it.isNotBlank() }
        if (activeText != null) {
            DebugLogger.log(DebugLevel.CALC, "CHAT", "提示词注入 ${activeText.length} 字（${enabledPrompts.size} 条生效）")
        }
        val systemContent0 = if (activeText.isNullOrBlank()) voiceHint else "$voiceHint\n\n$activeText"
        val appCtx = getApplication<Application>()
        val settingsPrefs = appCtx.getSharedPreferences("y30_settings", Context.MODE_PRIVATE)
        val ttsEnabled = ProfileOverrides.ttsBool(
            appCtx, "tts_enabled", settingsPrefs.getBoolean("tts_enabled", true)
        )
        val prob = if (ttsEnabled) ProfileOverrides.ttsFloat(
            appCtx, "tts_voice_prob", settingsPrefs.getFloat("tts_voice_prob", 0.3f)
        ) else 0f
        val forcedVoice = prob > 0f && Random.nextFloat() < prob

        val behaviorText = EmotionInjectGate.describe(getApplication(), cid, character)
        if (behaviorText.isNotBlank()) {
            DebugLogger.log(
                DebugLevel.CALC, "CHAT",
                "行为注入：${behaviorText.replace('\n', ' ').take(200)}"
            )
        }
        val imageIndex = ImageRefs.indexLines(allMessages)
        val imagePrompt = if (imageIndex.isBlank()) ""
            else BuiltinPrompts.render("chat.image_index", "list" to imageIndex)

        val finalSystem = systemContent0
        val runtimeParts = ArrayList<String>()
        if (behaviorText.isNotBlank()) runtimeParts += behaviorText.trim()
        notifContext().trim().takeIf { it.isNotBlank() }?.let { runtimeParts += it }
        if (imagePrompt.isNotBlank()) runtimeParts += imagePrompt.trim()
        if (forcedVoice) {
            DebugLogger.log(DebugLevel.CALC, "CHAT", "语音概率闸命中（P≈${(prob * 100).toInt()}%）→ 本条将附带语音")
        }
        if (history.isNotEmpty() && history[0].role == "system") {
            history[0] = history[0].copy(content = finalSystem)
        } else {
            history.add(0, LlmChatMessage("system", finalSystem))
        }

        if (MemoryPrefs.enabled(getApplication())) {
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
                    if (rendered.isBlank()) {
                        DebugLogger.log(
                            DebugLevel.WARN, "MEM",
                            "命中 ${hits.size} 条记忆但注入模板为空（chat.memory_inject 被禁用/清空），本轮不注入"
                        )
                    } else {
                        history[lastUser] = history[lastUser].copy(content = rendered)
                        memStore.confirmHits(hits.map { it.id })
                        DebugLogger.log(
                            DebugLevel.INFO, "MEM",
                            "命中 ${hits.size} 条记忆（已加权 +0.02/条）：${hits.joinToString("、") { it.content.take(12) }}"
                        )
                    }
                }
            }
        }

        run {
            val lastUser = history.indexOfLast { it.role == "user" }
            if (lastUser >= 0) {
                val now = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault())
                    .format(java.util.Date())
                val block = buildString {
                    val header = if (runtimeParts.isEmpty()) "" else BuiltinPrompts.text("chat.runtime_tail").trim()
                    if (header.isNotBlank()) append(header).append('\n')
                    runtimeParts.forEach { append(it).append('\n') }
                    append("（当前时间：$now）")
                }
                val old = history[lastUser].content
                history[lastUser] = history[lastUser].copy(
                    content = if (old.isBlank()) block else "$old\n\n$block"
                )
            }
        }

        SendGate.acquireForUser()
        markSending(cid, true)
        try {
            val llmReply = Llm.current().chatWithThought(history, control)
            if (control?.isCancelled == true) {
                DebugLogger.log(DebugLevel.INFO, "CHAT", "已停止生成：本轮回复丢弃")
                return
            }
            val machineReply = llmReply.content
            val inlineThinking = inlineReasoning(machineReply)
            val reasoning = listOf(llmReply.thought.trim(), inlineThinking)
                .filter { it.isNotBlank() }
                .joinToString("\n\n")

            val replyNoThink = stripReasoning(machineReply)

            val (reply, ttsContents) = SpokenPhrase.extract(replyNoThink)

            val anchors = MemorySummarizer.findAnchors(reply)
            val displayReply = MemorySummarizer.stripAnchors(reply)
            if (anchors.isNotEmpty() && MemoryPrefs.enabled(getApplication())) {
                for (a in anchors) memStore.write(a, 1, 0.7f)
            }

            var audioPath: String? = null
            var audioSpoken: String? = null
            var spokenFromReply = false
            if (!ttsEnabled) {
                DebugLogger.log(DebugLevel.INFO, "CHAT", "语音朗读已关闭：跳过本轮语音合成")
            } else if (ttsContents.isNotEmpty()) {
                val spoken = ttsContents.joinToString("，")
                audioSpoken = spoken
                DebugLogger.log(DebugLevel.INFO, "CHAT", "AI 决定用语音发送：${spoken.take(40)}${if (spoken.length > 40) "…" else ""}")
                audioPath = speakToFile(spoken)
            } else if (forcedVoice) {
                val phrase = SpokenPhrase.localPick(displayReply)
                if (phrase == null) {
                    DebugLogger.log(DebugLevel.WARN, "CHAT", "语音概率闸命中，但回复里没有可朗读的句子")
                } else {
                    audioSpoken = phrase
                    spokenFromReply = true
                    DebugLogger.log(DebugLevel.INFO, "CHAT", "AI 语音内容（本地提取）：${phrase.take(40)}${if (phrase.length > 40) "…" else ""}")
                    audioPath = speakToFile(phrase)
                }
            }

            if (audioPath != null) {
                dao.insert(
                    Message(
                        role = "assistant",
                        text = if (spokenFromReply) "" else audioSpoken ?: "",
                        audioPath = audioPath,
                        thought = if (displayReply.isBlank()) reasoning.ifBlank { null } else null,
                        conversationId = cid
                    )
                )
                touch(cid)
            }
            if (displayReply.isNotBlank()) {
                dao.insert(
                    Message(
                        role = "assistant",
                        text = displayReply,
                        thought = reasoning.ifBlank { null },
                        conversationId = cid
                    )
                )
                touch(cid)
                com.y30.app.notify.Notifier.notifyMessage(getApplication(), displayReply)
            }
            DebugLogger.log(
                DebugLevel.API, "CHAT",
                "回复完成，${displayReply.length} 字" + if (audioPath != null) " + 语音消息(独立)" else ""
            )
            if (character.l3Enabled) {
                viewModelScope.launch { runCharacterL3(cid) }
            }
        } catch (e: CancellationException) {
            DebugLogger.log(DebugLevel.INFO, "CHAT", "生成已取消：${e.message ?: "用户停止"}")
            return
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, "CHAT", "回复失败: ${e.message}")
            dao.insert(
                Message(
                    role = "assistant",
                    text = "（出错了：${e.message}）",
                    conversationId = cid
                )
            )
            touch(cid)
        } finally {
            markSending(cid, false)
            SendGate.release()
        }
        extractImmediateMemory(cid)
        maybeSummarize(cid)
    }

    private suspend fun notifContext(): String {
        val app = getApplication<Application>()
        if (!com.y30.app.notify.NotifCapturePrefs.enabled(app)) return ""
        val brief = runCatching { com.y30.app.tools.NotifTools.brief(app, 120) }.getOrDefault("")
        if (brief.isBlank()) return ""
        return BuiltinPrompts.render("chat.notif_context", "brief" to brief)
    }

    private suspend fun runCharacterL3(cid: String) {
        if (!character.l3Enabled) return
        val history = dao.getByConversation(cid)
        val lastUser = history.lastOrNull { it.role == "user" }?.text ?: return
        val lastAi = history.lastOrNull { it.role == "assistant" }?.text ?: return
        if (lastUser.isBlank() && lastAi.isBlank()) return
        val transcript = "用户：${lastUser.take(200)}\nAI：${lastAi.take(300)}"
        val verdict = try {
            CharacterJudge.judge(getApplication(), transcript, character.currentMap(), character.hungerHidden)
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, "CHAR", "L3 裁决失败: ${e.message}")
            return
        }
        if (verdict == null) {
            DebugLogger.log(DebugLevel.INFO, "CHAR", "L3 未返回有效增量，本轮跳过")
            return
        }
        character.applyDelta(
            verdict.delta, verdict.important, verdict.label, verdict.reason, ate = verdict.ate
        )
        character.onChatTurn()
        DebugLogger.log(
            DebugLevel.INFO, "CHAR",
            "L3 应用：增量${verdict.delta.size}项 重要=${verdict.important} 吃了=${verdict.ate} " +
                "标签=${verdict.label.name} ${verdict.reason}"
        )
    }

    private suspend fun extractImmediateMemory(cid: String) {
        val app: Application = getApplication()
        if (!MemoryPrefs.enabled(app)) return
        val lastUser = dao.getByConversation(cid).lastOrNull { it.role == "user" }?.text ?: return
        if (lastUser.isBlank()) return
        val drafts = MemorySummarizer.extractFact(app, lastUser)
        var wrote = 0
        for (d in drafts) {
            memStore.write(d.content, d.type, d.importance)
            wrote++
        }
        if (wrote > 0) {
            DebugLogger.log(
                DebugLevel.INFO, "MEM",
                "即时提取记忆 $wrote 条：${drafts.joinToString("；") { it.content }}"
            )
        }
    }

    private suspend fun speakToFile(text: String): String? = try {
        com.y30.app.tts.Tts.synthesizeToFile(getApplication(), text)
    } catch (e: Exception) {
        DebugLogger.log(DebugLevel.ERROR, "CHAT", "语音合成异常：${e.message}")
        null
    }

    private suspend fun maybeSummarize(cid: String) {
        val app: Application = getApplication()
        if (!MemoryPrefs.enabled(app)) return
        val every = MemoryPrefs.summaryEvery(app).coerceAtLeast(10)
        val all = dao.getByConversation(cid)
        val userCount = all.count { it.role == "user" }
        if (userCount == 0 || userCount % every != 0) return
        val transcript = all.takeLast(MemoryPrefs.summaryTop(app).coerceAtLeast(every))
            .joinToString("\n") { "${it.role}: ${it.text}" }
        val drafts = MemorySummarizer.summarize(app, transcript)
        for (d in drafts) {
            memStore.write(d.content, d.type, d.importance)
        }
    }

    fun deleteMessage(id: Long) {
        viewModelScope.launch {
            dao.getById(id)?.let { msg ->
                msg.allImagePaths().forEach { p -> ImageStore.deleteImage(p) }
                if (msg.isAudio && msg.audioPath != null) {
                    AudioStore.deleteAudio(msg.audioPath)
                }
                dao.deleteById(id)
            }
        }
    }

}
