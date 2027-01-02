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
import com.y30.app.data.ImageWindow
import com.y30.app.data.refs
import java.io.File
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

/**
 * 聊天 ViewModel。
 *
 * - 消息流直接订阅 Room（真实持久化，重启仍在）。
 * - 所有协程都在 [viewModelScope] 中，随 ViewModel 销毁自动取消，避免内存泄漏。
 * - AI 回复通过对 [Llm.current] 的调用产生；本期为未配置占位实现。
 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(app: Application) : AndroidViewModel(app) {

    private val dao = Y30Database.get(app).messageDao()
    private val convDao = Y30Database.get(app).conversationDao()

    private val promptDao = Y30Database.get(app).promptDao()

    private val memStore = MemoryStore(app)

    // ── 多对话状态 ───────────────────────────────────────────────
    // currentId 持久化在 SharedPreferences：冷启动回到上次那个对话，
    // 常驻心跳服务与电话引擎也读同一个 key，保证主动消息落在用户正在看的会话里。
    private val _currentId = MutableStateFlow(ConversationPrefs.currentId(app))
    val currentId: StateFlow<String> = _currentId.asStateFlow()

    val conversations: StateFlow<List<com.y30.app.data.ConversationSummary>> = convDao.observeSummaries()
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    val currentTitle: StateFlow<String> = combine(conversations, _currentId) { list, id ->
        list.find { it.id == id }?.title ?: "主对话"
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), "主对话")

    /** 切换会话即换数据源：每个对话只看到自己的时间线。 */
    val messages: StateFlow<List<Message>> = _currentId
        .flatMapLatest { cid -> dao.observeByConversation(cid) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    // 按会话各自记账：A 对话还在等回复时，切到 B 仍可正常发消息（真正互不打搅）。
    private val _sendingIds = MutableStateFlow<Set<String>>(emptySet())
    val isSending: StateFlow<Boolean> = combine(_sendingIds, _currentId) { set, id -> set.contains(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    private fun isBusy(cid: String) = _sendingIds.value.contains(cid)
    private fun markSending(cid: String, busy: Boolean) {
        _sendingIds.value = if (busy) _sendingIds.value + cid else _sendingIds.value - cid
    }
    private suspend fun touch(cid: String) = convDao.touch(cid, System.currentTimeMillis())

    // ── 待发送图片（多选暂存）─────────────────────────────────────
    // 旧版选中即发：用户没机会补文字，也没机会多选。现在选中后只把图复制进私有目录暂存，
    // 输入框里的草稿原样保留；点发送时才连同文字一起成为一条消息。
    private val _stagedImages = MutableStateFlow<List<String>>(emptyList())
    val stagedImages: StateFlow<List<String>> = _stagedImages.asStateFlow()

    /** 仍被消息引用（或正在待发区）的图片，淘汰旧图时不能碰。只能在 IO 线程调用。 */
    private fun protectedImagePaths(): Set<String> = runCatching {
        (dao.getAllSync().flatMap { it.allImagePaths() } + _stagedImages.value).toSet()
    }.getOrDefault(_stagedImages.value.toSet())

    /** 选择结果先落盘：Photo Picker 给的 URI 读取权限可能随 Activity 销毁而失效，不能一直捏在手里。 */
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

    /** 从待发区移除一张（文件一并回收）。 */
    fun removeStagedImage(path: String) {
        if (path !in _stagedImages.value) return
        _stagedImages.value = _stagedImages.value - path
        viewModelScope.launch(Dispatchers.IO) { ImageStore.deleteImage(path) }
    }

    /** 切对话 / 页面销毁时丢弃暂存，避免把 A 对话的图带到 B，或留下孤儿文件。 */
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

    // ── 生成中的停止 / 暂停 ────────────────────────────────────────
    // 旧版 viewModelScope.launch 不保存 Job，且 HttpURLConnection 的 readLine() 是阻塞读，
    // 协程取消信号进不去 —— 这就是「按了停止 AI 还在继续」的根因。
    // 现在每轮生成都持有 Job + GenerationHandle：停止直接 disconnect 读流。
    private data class ActiveGeneration(val job: Job, val control: GenerationHandle)
    private val activeGenerations = java.util.concurrent.ConcurrentHashMap<String, ActiveGeneration>()

    private val _pausedIds = MutableStateFlow<Set<String>>(emptySet())
    val isPaused: StateFlow<Boolean> = combine(_pausedIds, _currentId) { set, id -> set.contains(id) }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), false)

    /** 启动一轮受控生成，并按 cid 记账（切到别的对话不影响本轮停止/暂停）。 */
    private fun startGeneration(cid: String, body: suspend (GenerationHandle) -> Unit) {
        val control = GenerationHandle()
        val job = viewModelScope.launch { body(control) }
        activeGenerations[cid] = ActiveGeneration(job, control)
        job.invokeOnCompletion {
            if (activeGenerations[cid]?.job === job) {
                activeGenerations.remove(cid)
                _pausedIds.value = _pausedIds.value - cid
                markSending(cid, false)   // 兜底：异常/取消路径也必须解锁输入
            }
        }
    }

    /** 停止：断开当前连接 + 取消协程。已生成但未落库的半截内容一律丢弃。 */
    fun stopGenerating() {
        val cid = currentId.value
        val g = activeGenerations[cid] ?: return
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户停止生成：断开请求 · 会话$cid")
        g.control.cancel()
        g.job.cancel()
        _pausedIds.value = _pausedIds.value - cid
        markSending(cid, false)
    }

    /** 暂停：冻结后续解析与工具轮次，socket 仍持续排空以免误判超时。 */
    fun pauseGenerating() {
        val cid = currentId.value
        activeGenerations[cid]?.control?.pause() ?: return
        _pausedIds.value = _pausedIds.value + cid
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户暂停生成 · 会话$cid")
    }

    /** 继续：把暂停期间缓存的数据按顺序补回。 */
    fun resumeGenerating() {
        val cid = currentId.value
        activeGenerations[cid]?.control?.resume() ?: return
        _pausedIds.value = _pausedIds.value - cid
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户继续生成 · 会话$cid")
    }

    private val engine = HeartbeatEngine(getApplication())

    /** 角色黑盒状态引擎（单例持有，L3 通道与 K/M 折算都走它）。 */
    private val character = CharacterHolder.get(getApplication())

    init {
        // 心跳循环已迁到常驻前台服务（domain/heartbeat/HeartbeatRunner），
        // 不再挂在界面 ViewModel 上 —— 否则退后台/界面被回收时循环停转，主动消息与通知都会断。
        character.openBox = character.openBoxPref // 开盒态从持久化恢复
        // 用进程级作用域初始化（内部幂等）：引擎是应用级单例，不该让「读库恢复 26 变量」
        // 这一步随 ViewModel 被回收而取消 —— 取消后 initialized 已置位，状态会永久停在默认值。
        CharacterHolder.ensureInitialized(getApplication())
        viewModelScope.launch {
            // 兜底：异常升级/外部改库导致主对话缺失时补回来；当前 id 指向已删会话则回主对话。
            if (convDao.getById(ConversationPrefs.DEFAULT_ID) == null) {
                runCatching {
                    convDao.insert(Conversation(id = ConversationPrefs.DEFAULT_ID, title = "主对话"))
                }
            }
            if (convDao.getById(_currentId.value) == null) selectConversation(ConversationPrefs.DEFAULT_ID)
            // 通知点开的对话（P3：心跳会给任意对话发消息）。
            // 冷启动时 Activity 先于 ViewModel 创建，所以先取一次 pending，再订阅运行中的请求。
            ConversationRouter.consumePending().takeIf { it.isNotBlank() }?.let { cid ->
                if (convDao.getById(cid) != null) selectConversation(cid)
            }
            ConversationRouter.requests.collect { cid ->
                if (convDao.getById(cid) != null) selectConversation(cid)
            }
        }
    }

    // ── 抽屉里的会话操作 ──────────────────────────────────────────
    fun selectConversation(id: String) {
        if (id == _currentId.value) return
        clearStaged()   // 待发的图属于旧对话，切走就丢掉
        val from = _currentId.value
        // 先结算旧对话（SHA-256 + 数值落档）再切 id、载入新对话的独立数值。
        // 顺序不能反：否则新对话的数值会被记到旧对话头上。
        ConversationScope.onSwitch(getApplication(), from, id)
        _currentId.value = id
        ConversationPrefs.setCurrentId(getApplication(), id)
    }

    /**
     * 新建对话。
     *
     * v2：**创建即写满档案**（默认「普通对话」预设）。这是「每个对话都有自己的参数记录」
     * 唯一能保证的地方 —— 旧实现只往 Room 插一行标题，档案要等你手动进档案页点保存才出现，
     * 于是所有新对话都在悄悄继承全局，改来改去互相牵连。
     */
    fun newConversation(preset: String = ProfileV2.PRESET_COMPANION) = viewModelScope.launch {
        val now = System.currentTimeMillis()
        val id = ConversationPrefs.newId()
        convDao.insert(
            Conversation(id = id, title = ConversationPrefs.NEW_TITLE, createdAt = now, updatedAt = now)
        )
        selectConversation(id)
        // 必须在切完 current_id 之后再写：预设里的参数快照取自全局层，
        // 但情感/记忆/心跳开关的读写都按当前对话走，顺序反了会写到旧对话上。
        ProfileV2.applyPreset(getApplication(), id, preset)
    }

    fun renameConversation(id: String, raw: String) {
        val t = raw.trim().replace(Regex("\\s+"), " ").take(30)
        if (t.isBlank()) return
        viewModelScope.launch { convDao.rename(id, t, System.currentTimeMillis()) }
    }

    /** 主对话不可删除（只能清空），因为历史消息与心跳/通话都挂在它上面。 */
    fun deleteConversation(id: String) {
        if (id == ConversationPrefs.DEFAULT_ID) return
        viewModelScope.launch {
            dropMessages(id)
            dao.clearByConversation(id)
            convDao.deleteById(id)
            if (_currentId.value == id) selectConversation(ConversationPrefs.DEFAULT_ID)
            // onSwitch 可能刚为这个已删对话重建了档案，最后清掉孤儿记录
            ConversationProfile.delete(getApplication(), id)
        }
    }

    /**
     * 只清空指定对话的聊天记录（含图片/语音文件），**保留对话本身和它的档案设置**。
     * 侧边栏 ⋮ → 「清空聊天记录」走这里；主对话不能删，所以清空只能走这条路。
     */
    fun clearConversation(id: String) {
        viewModelScope.launch {
            dropMessages(id)
            dao.clearByConversation(id)
            touch(id)
        }
    }

    /** 只清空当前对话，其它会话不受影响。 */
    fun clearCurrentConversation() = clearConversation(_currentId.value)

    private suspend fun dropMessages(cid: String) {
        dao.getByConversation(cid).forEach {
            // 一条消息可能挂多张图：逐张回收，不能只删旧版的首图字段。
            it.allImagePaths().forEach { p -> ImageStore.deleteImage(p) }
            it.audioPath?.let { p -> AudioStore.deleteAudio(p) }
        }
    }

    /** 新对话的第一条消息自动取个标题，省得抽屉里全是「新对话」。 */
    private suspend fun maybeAutoTitle(cid: String, text: String) {
        val c = convDao.getById(cid) ?: return
        if (c.title != ConversationPrefs.NEW_TITLE) return
        if (dao.countByConversation(cid) > 1) return
        val title = text.trim().replace(Regex("\\s+"), " ").take(14)
        if (title.isNotBlank()) convDao.rename(cid, title, System.currentTimeMillis())
    }

    /**
     * 统一发送入口：文字与图片可以任意组合（0~N 张图 + 0/1 段文字），整合成**一条**消息、
     * 只触发**一次** AI 回复。两者都空则不发。
     */
    fun sendDraft(raw: String) {
        val text = raw.trim()
        val cid = currentId.value
        val paths = _stagedImages.value
        if ((text.isEmpty() && paths.isEmpty()) || isBusy(cid)) return
        _stagedImages.value = emptyList()   // 先摘掉，防连点重复发送
        engine.onUserMessage(cid, if (paths.isEmpty()) "用户发文字" else "用户发图文")
        DebugLogger.log(DebugLevel.INFO, "CHAT", "用户发送(${text.length}字 / ${paths.size}图) · 会话$cid")
        startGeneration(cid) { control ->
            character.onUserInput()
            // cid 在发出这一刻固定：中途切到别的对话，回复仍写回原会话，绝不串台。
            sendMessage(paths, text, cid, control)
        }
    }

    /** 兼容纯文字调用点。 */
    fun sendText(raw: String) = sendDraft(raw)

    /** 兼容单图直发调用点：复制后走同一条发送链。 */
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
        // 1) 发号：编号按对话持久递增，删图不回收，AI 引用的「图 #N」永远指向同一张
        val all = dao.getByConversation(cid)
        val firstNo = ImageSeq.next(getApplication(), cid, paths.size, ImageSeq.currentMax(all))
        var refs = paths.mapIndexed { i, p -> ImageRef(firstNo + i, p) }

        // 2) 立刻落库让时间线先出现。text 只放用户自己打的字；
        //    图片的编号/路径/速览/复查结论都进 imageRefs，不再霸占 text。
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
        // F3 只用这一条消息独立判断日型；纯图片没有文字可判，直接跳过。
        if (text.isNotBlank()) maybeRunF3(text)

        // 3) 首看速览：视觉模型通道。直通模式（主模型多模态）下跳过——
        //    模型当场看图作答，图注由 <cap> 解析回填（见 respond），不再烧视觉额度。
        if (refs.isNotEmpty() && !ApiConfig.load(getApplication()).mainMultimodal()) {
            if (ApiConfig.load(getApplication()).visionUsable()) {
                // 3 张一批并发：9 张图串行会等太久，一次全发又容易打满连接。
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
                    // 逐批落盘：中途进程被杀，已完成的速览不会全丢。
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

    /**
     * F3 日型判定（每轮独立、上下文仅本轮，≤2048 token）。
     *
     * 为什么放在这里：F3 判断的是「用户刚说的话里有没有提到放假/调休」，与 AI 怎么回无关；
     * 先判完再让主模型回复，日型当天立刻生效，心跳随后就能用上。
     * 失败一律静默（F3 是增强，不是必需），不写任何日型覆盖。
     */
    private suspend fun maybeRunF3(userText: String) {
        val app = getApplication<Application>()
        if (!com.y30.app.domain.heartbeat.F3Prefs.enabled(app)) return
        // F3 唯一用途是给心跳判日型；本对话关了主动消息（codex 预设），每轮再花一次 API 纯浪费。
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

    /** 剥离模型自产的"推理/思考"包裹标签：<thinking>/<reasoning>/<思考>/<天p> 等成对闭合标签。
     * 体系只定义 <tts> 一个标签；其它一律视为模型思考过程，剔除避免渗入展示/语音。不区分大小写。 */
    private fun stripReasoning(s: String): String {
        var r = s
        for (t in REASONING_TAGS) {
            r = reasoningBlockRegex(t).replace(r, "")
        }
        return r.trim()
    }

    /**
     * 取出正文里被包裹标签包住的思考内容（某些模型/中转不返回 reasoning_content，
     * 直接把思考写在 `<think>…</think>` 里）。旧实现 stripReasoning 把这些剥掉就丢了，
     * 现在改存进 thought，聊天页仍能「展开思考」。
     */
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

    /**
     * 让模型基于最近若干条对话生成本轮回复并落库（条数可在 设置 → 参数调整 修改，默认 20）。
     * 调用点已就绪：未来把真实 LlmClient 注入 Llm.set() 后这里无需改动。
     *
     * 记忆：每轮把高相关记忆(Sim≥0.55)注入最近一条用户消息；回复里的 %W^...^W% 意图刻录写入记忆。
     */
    private suspend fun respond(cid: String, control: GenerationHandle? = null) {
        // 只取当前会话的历史（旧→新）；别的对话不会渗进来。
        // 图片消息发给模型的是「用户原话 + 每张图的编号/速览/复查结论」，不是旧版那种
        // 把识别简介写死在 text 里、用户自己打的字反而被覆盖的形态。
        val allMessages = dao.getByConversation(cid)
        // 图片直通：多模态开关开启时，带图用户消息按活跃窗口决定「内联原图」还是「撤场占位」。
        // 逐张判定（同一条消息可能一部分内联、一部分已撤）；窗口规则见 ImageWindow（3 轮）。
        // 注意：TokenScheduler 的 token 估算按文本算，不含图片本体——发图当轮的上下文
        // 实际占用会比估算大一截，仪表盘的 prompt_tokens 是准确值。
        val multimodal = ApiConfig.load(getApplication()).mainMultimodal()
        val userTotal = allMessages.count { it.isUser }
        val lastUserId = allMessages.lastOrNull { it.isUser }?.id
        var userSeen = 0
        val convo = allMessages.map { m ->
            if (!m.isUser) return@map LlmChatMessage(m.role, m.llmText())
            userSeen++
            val refs = m.refs()
            if (!multimodal || refs.isEmpty()) return@map LlmChatMessage(m.role, m.llmText())
            val after = userTotal - userSeen
            val inline = refs.filter { r ->
                r.no > 0 && File(r.path).exists() &&
                    ImageWindow.isInline(after, ImageWindow.recallAt(getApplication(), cid, r.no), userTotal)
            }
            val evicted = refs.filter { it !in inline }
            val sb = StringBuilder(m.text)
            inline.forEach { sb.append('\n').append(ImageWindow.inlineMark(it.no)) }
            evicted.forEach { sb.append('\n').append(ImageWindow.evictedMark(it.no)) }
            val imgs = inline.mapNotNull { r ->
                ImageStore.toJpegBase64(r.path)?.let { b64 -> "data:image/jpeg;base64,$b64" }
            }
            // 图注指令只挂在「本轮刚发出、且仍有内联图」的用户消息上；不入库，
            // 随图片内联/撤场一起出现/消失，前缀断点与撤场重合，不产生额外缓存失效。
            if (m.id == lastUserId && imgs.isNotEmpty()) sb.append(ImageWindow.CAP_INSTRUCTION)
            LlmChatMessage(m.role, sb.toString(), imgs)
        }
        // token 调度：锚定窗口（见 TokenScheduler）。旧实现每轮 takeLast(N)：对话一过 N 条，
        // 窗口头每轮挪一条 → 请求前缀每轮从头变一次 → 服务端前缀缓存整段作废（未命中单价约
        // 为命中的 10 倍），用量图才会一轮一轮地起伏。现在窗口只在真正超限时才成块腾挪。
        val maxCount = Y30Params.int(getApplication(), Y30Params.HISTORY_MESSAGES)
        val maxTokens = Y30Params.int(getApplication(), Y30Params.CONTEXT_BUDGET_TOKENS)
        val picked = TokenScheduler.pickStart(convo, maxCount, maxTokens)
        val history = convo.subList(picked.start, convo.size).toMutableList()
        DebugLogger.log(
            DebugLevel.CALC, "CHAT",
            "上下文调度：带 ${picked.count}/${convo.size} 条（起点 #${picked.start}），" +
                "估算 ${picked.tokens} token（条数上限 $maxCount，预算 $maxTokens）"
        )

        // 系统提示分层注入(L1+L2)，合成单一 system 消息置于会话最前。
        // L1 = 系统/内容调用层：语音能力说明、工具/记忆调用说明。
        // L2 = 角色扮演层：用户在设置页写好的提示词。
        // 两者合并成一条 system —— 很多 LLM 服务端对多条 system 只认第一条/最后一条，拆两条会漏掉能力说明。
        // 要放 system 的只有**对话期间不会变**的内容；逐轮会变的（情绪状态、通知摘要、
        // 图片索引、当前时间）全部下沉到本轮尾部状态块，见下方 finalSystem / runtimeParts。
        // （L3 情感裁决用独立不可改提示词 CharacterJudge，不灌入此处。）
        // 固定触发词 <tts>…</tts>：高亮存在，模型据此判断何时发语音，App 解析同款标记（含变体）。
        // 全文可在「设置 → 提示词 → 内置提示词 → 主聊天」改写。
        val voiceHint = BuiltinPrompts.text("chat.voice_hint")

        // L2 提示词层：用户决策 —— **存在于提示词页的全部提示词都发送**，
        // 除非用户在卡片上单独关掉那条开关。多条并存是有意的：「角色设定」与「行为约束」天然是两条，
        // 旧版只能单选一个、装不下。顺序按 updatedAt 升序（旧→新），最近编辑的排最后、对模型最具约束力。
        //
        // v2：两个开关按对话生效，且**彼此独立**。
        // - `prompts.custom_enabled = 0` → 才关掉整层自撰提示词（用户可在档案页手动关）。
        //   `character.inject` 只管情感/人格文本（见 EmotionInjectGate），不再连带砍掉用户写的内容：
        //   codex 预设关的是「陪伴人格」，不是用户明确写过的 system prompt。
        // - 单条开关用**正文 SHA** 而不是 Room 自增 id：删了重写 id 会变、开关会丢；
        //   内容 SHA 天然跟着内容走（改了内容 = 另一条提示词，重新打开是合理的）。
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
        // L1(voiceHint 系统/内容调用) + L2(activeText 用户提示词/角色扮演)
        val systemContent0 = if (activeText.isNullOrBlank()) voiceHint else "$voiceHint\n\n$activeText"
        // 单轮语音概率闸（开发实验）：每轮抽签，命中则强制本条必须带一条语音，内容由 AI 自选。
        val appCtx = getApplication<Application>()
        val settingsPrefs = appCtx.getSharedPreferences("y30_settings", Context.MODE_PRIVATE)
        // 语音朗读总闸：关闭时概率置 0，不抽签、不合成，也不做本地语音提取。
        val ttsEnabled = ProfileOverrides.ttsBool(
            appCtx, "tts_enabled", settingsPrefs.getBoolean("tts_enabled", true)
        )
        val prob = if (ttsEnabled) ProfileOverrides.ttsFloat(
            appCtx, "tts_voice_prob", settingsPrefs.getFloat("tts_voice_prob", 0.3f)
        ) else 0f
        val forcedVoice = prob > 0f && Random.nextFloat() < prob

        // 行为指示注入（纯文本、零 API）：把当前 26 变量折算成"当前心理状态"文字拼进系统提示，
        // 作为 LLM 消费角色变量的统一入口。注入仅追加文本，不改变可见语气之外的任何调用形态。
        // 情感注入统一走门控：按本会话档案决定是否注入、以及放行哪些 behavior.* 提示词。
        // 用 respond(cid) 的 cid 而不是 current_id —— 切对话时上一轮可能仍在回复。
        val behaviorText = EmotionInjectGate.describe(getApplication(), cid, character)
        // 把折算结果落一行日志：这段文本此前生成完就进了系统提示，出问题时无法核对
        // （"它说累"到底是状态真累，还是模型自己演的？）。截断到 200 字，够看出档位与是否睡眠段。
        if (behaviorText.isNotBlank()) {
            DebugLogger.log(
                DebugLevel.CALC, "CHAT",
                "行为注入：${behaviorText.replace('\n', ' ').take(200)}"
            )
        }
        // 图片索引：从**全部**历史（不是最近 N 条）汇总编号 + 100 字速览，进本轮尾部状态块。
        // 这样即便某张图的消息已经滚出上下文窗口，AI 仍知道「图 #7 是发票」，
        // 可以指名复查；索引是纯文字、有上限，不会为找图把原图塞进来。
        val imageIndex = ImageRefs.indexLines(allMessages)
        val imagePrompt = if (imageIndex.isBlank()) ""
            else BuiltinPrompts.render("chat.image_index", "list" to imageIndex)

        // ── 稳定前缀 / 本轮易变状态，彻底分开 ──────────────────────────────
        // 请求最前面的 system 只放「整个对话期间一字不变」的内容：语音说明 + 用户提示词
        //（工具 system 由 ApiClient 拼进同一条 system，也是静态的）。只有前缀稳定，服务端的
        // 上下文缓存才能逐轮命中。
        // 旧实现把情绪状态（整数百分比每几分钟跳一次）、通知摘要（滚动 2 小时窗口）、
        // 图片索引（发新图就变）、强制语音（每轮随机抽签）都塞进 system —— 任何一项一变，
        // 后面整段历史的前缀缓存全部作废；这就是"优化过还是命中不起来"的另一半原因。
        // 现在这些逐轮会变的东西统一下沉到「本轮状态块」，附在最后一条 user 消息末尾，
        // 只影响请求尾巴那一小段。
        val finalSystem = systemContent0
        val runtimeParts = ArrayList<String>()
        // 「本条强制语音」提示词已删：概率闸只负责决定「这一轮要不要附一条语音」，
        // 不再往请求里塞任何指令（模型看不到强制要求，靠标签自愿或本地补选）。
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

        // 记忆注入：把相关记忆拼进最近一条用户消息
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
                        // 模板被禁用/改空时 render 返回空串：绝不能拿它覆盖用户原话
                        // （旧实现会把用户消息清空，既丢内容又让记忆确认落空）。
                        DebugLogger.log(
                            DebugLevel.WARN, "MEM",
                            "命中 ${hits.size} 条记忆但注入模板为空（chat.memory_inject 被禁用/清空），本轮不注入"
                        )
                    } else {
                        history[lastUser] = history[lastUser].copy(content = rendered)
                        // 反馈更新：这些记忆**真的进了提示词**，此刻才确认命中。
                        // 不在这里确认的话，imp 永远停在写入时的那个值（这就是旧实现"权重写完就死"的原因）。
                        memStore.confirmHits(hits.map { it.id })
                        DebugLogger.log(
                            DebugLevel.INFO, "MEM",
                            "命中 ${hits.size} 条记忆（已加权 +0.02/条）：${hits.joinToString("、") { it.content.take(12) }}"
                        )
                    }
                }
            }
        }

        // 本轮状态块 + 精确当前时间，一律拼在本轮最后一条 user 消息的**最末尾**：
        // 请求前缀（system + 之前的历史）保持一字不动，只有尾部这几十上百字每轮在变，
        // 服务端前缀缓存照样命中；时间也不再进 system（开头时间戳每次变会让整段前缀失效）。
        // 日期由 system 开头（天粒度）提供。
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

        // 占住共享闸门：这轮用户回复期间，常驻服务里的主动消息不会来抢话（用户优先）
        SendGate.acquireForUser()
        markSending(cid, true)
        try {
            // 带上思考过程取回：正文照常解析，思考内容随后随消息一起落库，
            // 让聊天页能像网页端那样提供「展开思考」。
            val llmReply = Llm.current().chatWithThought(history, control, cid)
            // 停止：连接已断、半截结果作废，直接走 finally 解锁，不落库、不朗读、不跑记忆。
            if (control?.isCancelled == true) {
                DebugLogger.log(DebugLevel.INFO, "CHAT", "已停止生成：本轮回复丢弃")
                return
            }
            val machineReply = llmReply.content
            // 思考过程来源有两个：优先 API 返回的 reasoning_content（llmReply.thought）；
            // 某些模型/中转不返回该字段，而是把思考写进正文的 <think>…</think> 等包裹标签里——
            // 旧实现只剥离丢弃，导致这些轮次「思考过程丢失」。这里一并收进 thought。
            val inlineThinking = inlineReasoning(machineReply)
            val reasoning = listOf(llmReply.thought.trim(), inlineThinking)
                .filter { it.isNotBlank() }
                .joinToString("\n\n")

            // 剥离模型自产的"推理/思考"包裹标签（<thinking>/<reasoning>/<思考> 等），防止思考过程渗入展示/语音。
            val replyNoThink = stripReasoning(machineReply)

            // 直通模式图注：<cap> 解析 → 存图片索引 → 从正文剥离。不渲染、不进历史
            // （图片本体已在历史里，图注只负责喂图片索引，见 ImageWindow 设计说明）。
            // 解析发生在语音提取之前：图注不该被念出来。
            var replyForVoice = replyNoThink
            if (ApiConfig.load(getApplication()).mainMultimodal()) {
                val (stripped, caps) = ImageWindow.extractCaps(replyNoThink)
                if (caps.isNotEmpty()) {
                    replyForVoice = stripped
                    // 归属：本轮带图的最新一条用户消息；no 缺省（或对不上号）时应用到该消息全部图片
                    val target = dao.getByConversation(cid)
                        .lastOrNull { it.isUser && !it.imageRefs.isNullOrBlank() }
                    if (target != null) {
                        val nos = target.refs().map { it.no }.toSet()
                        var refs = target.refs()
                        for ((no0, cap) in caps) {
                            val targets = if (no0 in nos) listOf(no0) else nos
                            for (no1 in targets) refs = ImageRefs.withCaption(refs, no1, cap)
                        }
                        dao.updateImageRefs(target.id, ImageRefs.encode(refs))
                        DebugLogger.log(
                            DebugLevel.INFO, "VISION",
                            "图注已存（${caps.size} 条，正文已剥离）：" +
                                caps.joinToString("；") { "图#${it.first} ${it.second.take(30)}" }
                        )
                    }
                }
            }

            // 语音标签：兼容 <tts>…</tts> 及其变体（[tts]、【语音】、<voice> 等，大小写不敏感、
            // 漏写闭合也算），由 SpokenPhrase 统一认领并从展示正文剥离，不再只认一种写法。
            val (reply, ttsContents) = SpokenPhrase.extract(replyForVoice)

            // 意图刻录：%W^陈述^W% → 写入记忆并从展示中剔除
            val anchors = MemorySummarizer.findAnchors(reply)
            val displayReply = MemorySummarizer.stripAnchors(reply)
            if (anchors.isNotEmpty() && MemoryPrefs.enabled(getApplication())) {
                for (a in anchors) memStore.write(a, 1, 0.7f) // 默认按"偏好"定性
            }

            // 合成语音消息（成功则附带 audioPath；失败降级为纯文本，不阻塞对话）
            var audioPath: String? = null
            var audioSpoken: String? = null // 语音实际内容，独立语音消息里作文字标注
            var spokenFromReply = false     // 语音内容是从正文里本地截出来的（文字里已有，不再重复标注）
            if (!ttsEnabled) {
                // 总闸关闭：本轮不合成、不补选语音内容（<tts> 标记仍已从展示文本剥离）。
                DebugLogger.log(DebugLevel.INFO, "CHAT", "语音朗读已关闭：跳过本轮语音合成")
            } else if (ttsContents.isNotEmpty()) {
                // 模型自己标了语音（<tts> 或变体）→ 直接用标注内容
                val spoken = ttsContents.joinToString("，")
                audioSpoken = spoken
                DebugLogger.log(DebugLevel.INFO, "CHAT", "AI 决定用语音发送：${spoken.take(40)}${if (spoken.length > 40) "…" else ""}")
                audioPath = speakToFile(spoken)
            } else if (forcedVoice) {
                // 概率闸命中但回复里没写语音标签 → 本地从正文挑一句可念的，不再额外发一次补选请求。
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

            // 语音作为【独立一条消息】发送，不跟随文字合并（类似微信的独立语音气泡）。
            // 先插文字，再插语音，按 id 增序在时间线上先后展示。
            if (audioPath != null) {
                dao.insert(
                    Message(
                        role = "assistant",
                        // 本地提取的句子本来就在文字气泡里，语音气泡不再重复写一遍标注文字
                        text = if (spokenFromReply) "" else audioSpoken ?: "",
                        audioPath = audioPath,
                        // 正文为空（只发了语音）时，思考过程挂在这条语音消息上，否则会整段丢失
                        thought = if (displayReply.isBlank()) reasoning.ifBlank { null } else null,
                        conversationId = cid
                    )
                )
                touch(cid)
            }
            if (displayReply.isNotBlank()) {
                // 思考过程跟正文一起落库：写在这条消息上（不单开一条，避免时间线多出「思考」气泡）
                dao.insert(
                    Message(
                        role = "assistant",
                        text = displayReply,
                        thought = reasoning.ifBlank { null },
                        conversationId = cid
                    )
                )
                touch(cid)
                // AI 每发出一条消息即推送一条通知，通知正文就是消息内容（用户可能在别的应用里）
                com.y30.app.notify.Notifier.notifyMessage(getApplication(), displayReply)
            }
            DebugLogger.log(
                DebugLevel.API, "CHAT",
                "回复完成，${displayReply.length} 字" + if (audioPath != null) " + 语音消息(独立)" else ""
            )
            // L3 通道：L2 文字一落库（用户已看到回复）就立即独立协程启动情感变量裁决，
            // 与后续 TTS/记忆提取（extractImmediateMemory/maybeSummarize）并行，不再排在最后串行等收尾。
            if (character.l3Enabled) {
                viewModelScope.launch { runCharacterL3(cid) }
            }
        } catch (e: CancellationException) {
            // 用户点停止 / 页面销毁：不要把它当「出错了」写成一条助手消息。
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

    /**
     * 「谁来找我了」的会话上下文：把最近 2 小时内捕获到的他人消息，以纯文本追加进系统提示。
     *
     * 设计取舍（对齐用户决策：「让 AI 知道有人来找用户，同时允许主动翻历史，联动向量记忆」）：
     * - 这只是**让 AI 知道**，不是主动打扰：不弹通知、不改聊天时间线，只有你主动说话时它才带着这层认知回你；
     * - 条数/字数走「设置 → 参数调整」的同一套上限，不额外膨胀上下文；
     * - 未开通知监听 / 无记录时返回空串，零成本。
     */
    private suspend fun notifContext(): String {
        val app = getApplication<Application>()
        if (!com.y30.app.notify.NotifCapturePrefs.enabled(app)) return ""
        val brief = runCatching { com.y30.app.tools.NotifTools.brief(app, 120) }.getOrDefault("")
        if (brief.isBlank()) return ""
        // 回来的是纯正文（拼进本轮状态块，由调用方决定换行）；不再自带前导空行。
        return BuiltinPrompts.render("chat.notif_context", "brief" to brief)
    }

    /**
     * L3 通道：L2 主回复文字落库的同时，独立协程让 LLM 裁决本轮情感变量增减，写入黑盒状态。
     * 由 respond() 在 displayReply 落库后以 viewModelScope.launch 并行启动，不阻塞 TTS/记忆提取。
     * 仅在 [CharacterStateEngine.l3Enabled] 打开时执行；失败静默跳过，不编造数据。
     * 派生变量、范围钳制、基线折算、病娇标签覆盖都由引擎在 [CharacterStateEngine.applyDelta] 强制。
     */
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
        // 聊了这一轮：困意小幅上升（聊越久越困，深夜翻倍）
        character.onChatTurn()
        DebugLogger.log(
            DebugLevel.INFO, "CHAR",
            "L3 应用：增量${verdict.delta.size}项 重要=${verdict.important} 吃了=${verdict.ate} " +
                "标签=${verdict.label.name} ${verdict.reason}"
        )
    }

    /**
     * 即时记忆提取：每次用户消息后，单独把最新一条用户消息交给 LLM，
     * 判断是否含值得长期记住的稳定事实/偏好（如真实住址、常居地、职业等），有则立即写入向量记忆。
     * 这样「我跟 AI 说我住在上海」这类一经说出就在当场记住，不再依赖每 N 轮总结。
     */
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

    /** 把一句话合成到 wav，失败返回 null（日志里已记录原因）。 */
    private suspend fun speakToFile(text: String): String? = try {
        com.y30.app.tts.Tts.synthesizeToFile(getApplication(), text)
    } catch (e: Exception) {
        DebugLogger.log(DebugLevel.ERROR, "CHAT", "语音合成异常：${e.message}")
        null
    }

    /**
     * 每 [MemoryPrefs.summaryEvery] 轮用户消息，把最近若干条对话交给 LLM 总结成记忆并写入副包。
     * 总结失败/副包未装都静默跳过。
     */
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