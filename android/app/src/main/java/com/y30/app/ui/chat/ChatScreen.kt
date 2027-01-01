package com.y30.app.ui.chat

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.media.MediaPlayer
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.Call
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Menu
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Send
import androidx.compose.material.icons.rounded.Stop
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DrawerValue
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalNavigationDrawer
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.material3.rememberDrawerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ImageRefs
import com.y30.app.data.ImageStore
import com.y30.app.data.Message
import com.y30.app.data.refs
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import com.y30.app.ui.components.DebugLogOverlay
import kotlin.math.roundToInt

/** 首屏只渲染最近多少条消息（约 25 轮）。微信/QQ 同样只保留一屏多的窗口。 */
private const val INITIAL_WINDOW = 50

/** 每次上滑到顶再往前放宽多少条。 */
private const val PAGE_SIZE = 50

@Composable
fun ChatScreen(
    modifier: Modifier = Modifier,
    vm: ChatViewModel = androidx.lifecycle.viewmodel.compose.viewModel(),
    onCall: () -> Unit = {}
) {
    val messages by vm.messages.collectAsState()
    val isSending by vm.isSending.collectAsState()
    val isPaused by vm.isPaused.collectAsState()
    val conversations by vm.conversations.collectAsState()
    val currentId by vm.currentId.collectAsState()
    val currentTitle by vm.currentTitle.collectAsState()
    // 上报表层可见性：聊天页在屏幕上时置真，切走/离开即置假。
    // 通知层据此实现「正在看 → 不弹通知」（对齐微信/QQ）。
    // 离页同时做一次退出结算；先捕获 Context，onDispose 不是 composable 作用域。
    val profileCtx = LocalContext.current
    DisposableEffect(Unit) {
        com.y30.app.notify.AppVisibility.chatOnScreen = true
        onDispose {
            com.y30.app.notify.AppVisibility.chatOnScreen = false
            com.y30.app.domain.character.ConversationScope.onLeave(profileCtx, "离开聊天页")
        }
    }
    val drawerState = rememberDrawerState(initialValue = DrawerValue.Closed)
    val scope = rememberCoroutineScope()
    ModalNavigationDrawer(
        drawerState = drawerState,
        gesturesEnabled = true,
        drawerContent = {
            ConversationDrawerContent(
                conversations = conversations,
                currentId = currentId,
                onSelect = { id ->
                    vm.selectConversation(id)
                    scope.launch { drawerState.close() }
                },
                onCreate = { preset ->
                    vm.newConversation(preset)
                    scope.launch { drawerState.close() }
                },
                onRename = { id, title -> vm.renameConversation(id, title) },
                onDelete = { id -> vm.deleteConversation(id) },
                onClear = { id -> vm.clearConversation(id) }
            )
        }
    ) {
        ChatPane(
            messages, isSending, isPaused, vm, modifier, onCall,
            currentId = currentId,
            currentTitle = currentTitle,
            onOpenDrawer = { scope.launch { drawerState.open() } }
        )
    }
}

// ---------- 聊天主面板 ----------

@Composable
private fun ChatPane(
    messages: List<Message>,
    isSending: Boolean,
    isPaused: Boolean,
    vm: ChatViewModel,
    modifier: Modifier = Modifier,
    onCall: () -> Unit = {},
    currentId: String = ConversationPrefs.DEFAULT_ID,
    currentTitle: String = "主对话",
    onOpenDrawer: () -> Unit = {}
) {
    var previewPath by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<Message?>(null) }
    var draft by remember { mutableStateOf("") }
    val stagedImages by vm.stagedImages.collectAsState()
    val context = LocalContext.current

    // —— 语音转文字（本地 sherpa 流式识别，离线、不上传）——
    val sttStatus by com.y30.app.stt.Stt.status.collectAsState()
    val sttPartial by com.y30.app.stt.Stt.partial.collectAsState()
    // 开始录音前输入框里已有的字，识别结果接在它后面
    var sttBase by remember { mutableStateOf("") }
    // 边听边出字：识别到什么都实时填进输入框
    LaunchedEffect(sttPartial, sttStatus) {
        if (sttStatus.isNotEmpty()) draft = (sttBase + sttPartial).trim()
    }

    fun startStt() {
        com.y30.app.stt.Stt.start(
            context,
            onFinal = { final ->
                // 没听清就保留原有文字，不要把它清空
                draft = if (final.isBlank()) draft else (sttBase + final).trim()
                sttBase = ""
                if (final.isBlank()) Toast.makeText(context, "没听清，请再说一次", Toast.LENGTH_SHORT).show()
            },
            onError = { msg -> Toast.makeText(context, msg, Toast.LENGTH_LONG).show() }
        )
    }

    val micPerm = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startStt()
        else Toast.makeText(context, "没有麦克风权限，无法语音输入", Toast.LENGTH_SHORT).show()
    }

    // 多选：选中后先暂存，不直发。Photo Picker 在旧设备上会自动回落到 ACTION_OPEN_DOCUMENT。
    val picker = rememberLauncherForActivityResult(
        ActivityResultContracts.PickMultipleVisualMedia(ImageRefs.MAX_PER_MESSAGE)
    ) { uris -> if (uris.isNotEmpty()) vm.stageImages(uris) }

    Box(modifier = modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            ChatHeader(
                title = currentTitle,
                onMenu = onOpenDrawer,
                onCall = onCall
            )
            // 消息区占用剩余高度（weight），避免内部的 fillMaxSize 把下方输入框挤出可视区
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // 换会话时整块重建：懒加载窗口、贴底标志、滚动位置都跟着新时间线复位，
                // 否则会沿用上个对话的滚动锚点，停在中间段。
                key(currentId) {
                    ChatList(messages, isSending, onDelete = { pendingDelete = it }, onPreview = { previewPath = it })
                }
            }
            ChatInput(
                text = draft,
                onTextChange = { draft = it },
                onSend = {
                    if (it.isNotBlank() || stagedImages.isNotEmpty()) {
                        vm.sendDraft(it)
                        draft = ""
                    }
                },
                stagedImages = stagedImages,
                onRemoveStaged = { vm.removeStagedImage(it) },
                isGenerating = isSending,
                isPaused = isPaused,
                onStop = { vm.stopGenerating() },
                onTogglePause = { if (isPaused) vm.resumeGenerating() else vm.pauseGenerating() },
                onPickImage = {
                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                },
                listening = sttStatus.isNotEmpty(),
                statusText = sttStatus,
                onMic = {
                    if (com.y30.app.stt.Stt.busy) {
                        com.y30.app.stt.Stt.stop()
                    } else {
                        sttBase = draft.trim()
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                            == PackageManager.PERMISSION_GRANTED
                        ) startStt() else micPerm.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            )
        }
        // 开发期半透明日志叠加层（由 DebugLogger.overlayOn 控制显隐）
        DebugLogOverlay()
    }

    if (previewPath != null) {
        ImagePreviewDialog(path = previewPath!!, onDismiss = { previewPath = null })
    }

    pendingDelete?.let { msg ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这条消息？") },
            text = { Text("删除后不能再恢复。") },
            confirmButton = {
                androidx.compose.material3.TextButton(onClick = {
                    vm.deleteMessage(msg.id)
                    pendingDelete = null
                }) { Text("删除") }
            },
            dismissButton = {
                androidx.compose.material3.TextButton(onClick = { pendingDelete = null }) { Text("取消") }
            }
        )
    }

}

@Composable
private fun ChatHeader(
    title: String,
    onMenu: () -> Unit,
    onCall: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = 8.dp, end = 8.dp, top = 12.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        // 左上角：打开左侧「对话收纳框」（也支持从屏幕左缘右滑）
        IconButton(onClick = onMenu) {
            Icon(Icons.Rounded.Menu, contentDescription = "打开对话列表", tint = scheme.primary)
        }
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text("Y30 · 与你的伙伴随时聊天", style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        // 打电话：实时语音通话（AI 实时合成声音 + 实时识别你的话）。
        // 原来的右上角「清空会话」已移除：清空记录与删除对话两个语义挤在两个入口里容易误触，
        // 现在统一到左侧抽屉的 ⋮ 菜单，分别是「清空聊天记录」和「删除对话」。
        IconButton(onClick = onCall) {
            Icon(Icons.Rounded.Call, contentDescription = "打电话", tint = scheme.primary)
        }
    }
}

@Composable
private fun ChatList(
    messages: List<Message>,
    isSending: Boolean,
    onDelete: (Message) -> Unit,
    onPreview: (String) -> Unit
) {
    val listState = rememberLazyListState()

    /**
     * 懒加载窗口：只把最近 [pageSize] 条交给 LazyColumn，上滑到顶再往前放宽。
     *
     * 为什么必须这么做（用户实测的 bug）：以前直接把全部消息喂给 LazyColumn，
     * 再用 `animateScrollToItem(lastIndex)` 定位——导入 100 轮后聊天的开场动画
     * 会**从第一条一路滚到最后一条**，几百条能滚好几秒，观感很差。
     * 微信/QQ 的做法正是：进场直接贴底、向上翻才加载，这里照做。
     */
    val scope = rememberCoroutineScope()
    var windowSize by remember { mutableStateOf(INITIAL_WINDOW) }
    val visible = remember(messages, windowSize) {
        if (messages.size <= windowSize) messages else messages.takeLast(windowSize)
    }
    val hasMore = messages.size > visible.size

    /** 列表最后一项的真实下标。visible.lastIndex 不含 loadMore 头与 typing 尾，会偏一条。 */
    fun bottomIndex(): Int = (listState.layoutInfo.totalItemsCount - 1).coerceAtLeast(0)

    /**
     * 消息数量变化统一在这里处理，避免多个 LaunchedEffect 抢同一帧：
     * - 首次拿到历史：**无动画**贴底，这是消除「从头滚到尾」的关键；此时绝不能把窗口撑到全量，
     *   否则头部一次性插入几百条会把贴底锚点冲到中间段（懒加载也就退化了）。
     * - 运行中追加（prevCount > 0）：撑大窗口保证新消息可见，且仅在用户原本贴近底部时跟随。
     * - 清空会话：复位，允许下次重新贴底。
     */
    var didInitialScroll by remember { mutableStateOf(false) }
    var prevCount by remember { mutableStateOf(messages.size) }
    LaunchedEffect(messages.size) {
        if (messages.isEmpty()) {
            didInitialScroll = false
            prevCount = 0
            windowSize = INITIAL_WINDOW
            return@LaunchedEffect
        }
        if (!didInitialScroll) {
            // 等 LazyColumn 完成首帧测量，否则 totalItemsCount 仍为 0，滚动落点会算错
            snapshotFlow { listState.layoutInfo.totalItemsCount }.first { it > 0 }
            listState.scrollToItem(bottomIndex())
            didInitialScroll = true
            prevCount = messages.size
            return@LaunchedEffect
        }
        if (messages.size > prevCount) {
            // 不撑窗口：新消息在末尾，takeLast(windowSize) 本就包含它。
            // 若把窗口撑到全量，头部会一次插入几百条，贴底锚点又会被冲到中间段。
            val info = listState.layoutInfo
            val lastVisible = info.visibleItemsInfo.lastOrNull()?.index ?: -1
            val nearBottom = lastVisible >= info.totalItemsCount - 3
            if (nearBottom || isSending) {
                // 等一帧让 LazyColumn 认到新条目再滚
                kotlinx.coroutines.delay(16)
                listState.animateScrollToItem(bottomIndex())
            }
        } else if (messages.size < windowSize) {
            windowSize = maxOf(INITIAL_WINDOW, messages.size)
        }
        prevCount = messages.size
    }

    // 检测是否已滚到顶部：是则向前放宽窗口，并把视觉位置保持在原处
    LaunchedEffect(listState, hasMore) {
        snapshotFlow {
            val info = listState.layoutInfo
            val first = info.visibleItemsInfo.firstOrNull()?.index ?: 0
            first <= 1 && info.totalItemsCount > 0
        }.collect { atTop ->
            if (atTop && hasMore) {
                // 用 windowSize 的实时值算增量；visible 是组合期快照，连翻几页后会过期
                val before = minOf(messages.size, windowSize)
                windowSize = (windowSize + PAGE_SIZE).coerceAtMost(messages.size)
                val added = minOf(messages.size, windowSize) - before
                if (added > 0) listState.scrollToItem(listState.firstVisibleItemIndex + added)
            }
        }
    }

    if (messages.isEmpty() && !isSending) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                "还没有消息，先从打个招呼开始吧 👋",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        return
    }

    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 16.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            if (hasMore) {
                item("loadMore") {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 10.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CircularProgressIndicator(Modifier.size(14.dp), strokeWidth = 2.dp)
                        Text(
                            "  上滑加载更早的消息",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
            items(visible, key = { it.id }) { msg ->
                MessageRow(msg, onDelete = onDelete, onPreview = onPreview)
            }
            if (isSending) {
                item("typing") {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 6.dp),
                        horizontalArrangement = Arrangement.Start
                    ) {
                        Surface(
                            shape = RoundedCornerShape(topStart = 12.dp, topEnd = 20.dp, bottomStart = 20.dp, bottomEnd = 12.dp),
                            color = MaterialTheme.colorScheme.tertiaryContainer
                        ) {
                            Row(
                                Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                                Text("正在思考…", style = MaterialTheme.typography.bodyMedium)
                            }
                        }
                    }
                }
            }
        }

        // 兜底：无论窗口/测量如何漂移，用户都能一键回到最新消息（消息区右下角）
        Surface(
            modifier = Modifier
                .align(Alignment.BottomEnd)
                .padding(end = 12.dp, bottom = 12.dp)
                .size(42.dp)
                .clickable {
                    scope.launch { listState.animateScrollToItem(bottomIndex()) }
                },
            shape = RoundedCornerShape(14.dp),
            color = MaterialTheme.colorScheme.primaryContainer,
            contentColor = MaterialTheme.colorScheme.onPrimaryContainer
        ) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                Icon(
                    Icons.Rounded.KeyboardArrowDown,
                    contentDescription = "跳转至底部"
                )
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MessageRow(
    msg: Message,
    onDelete: (Message) -> Unit,
    onPreview: (String) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val alignEnd = msg.isUser
    val bubbleColor = if (alignEnd) scheme.primaryContainer else scheme.tertiaryContainer
    val onBubble = if (alignEnd) scheme.onPrimaryContainer else scheme.onTertiaryContainer
    val r = 20.dp
    val s = 6.dp
    val shape = if (alignEnd) RoundedCornerShape(topStart = r, topEnd = r, bottomStart = r, bottomEnd = s)
    else RoundedCornerShape(topStart = r, topEnd = r, bottomStart = s, bottomEnd = r)

    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = if (alignEnd) Arrangement.End else Arrangement.Start
    ) {
        Column(
            modifier = Modifier.widthIn(max = 320.dp),
            horizontalAlignment = if (alignEnd) Alignment.End else Alignment.Start
        ) {
            // 思考框：只出现在 AI 消息上，默认收起，点标题展开。
            // 放在气泡上方而不是里面，是为了不污染「正文气泡」的观感（对齐网页端）。
            if (msg.hasThought) {
                ThoughtBox(msg.thought.orEmpty())
                Spacer(Modifier.height(6.dp))
            }
            val images = msg.refs()
            // v12 及更早的单图消息把识别简介写进了 text；迁移 12→13 会清掉，
            // 这里再兜一层，防止外部改库/迁移未跑到时把机器的观察显示成用户的话。
            val legacyMachineText = images.isNotEmpty() && msg.imageRefs.isNullOrBlank()
            val showText = msg.text.isNotBlank() && !legacyMachineText
            Surface(
                modifier = Modifier.combinedClickable(
                    enabled = true,
                    onClick = { images.firstOrNull()?.let { onPreview(it.path) } },
                    onLongClick = { onDelete(msg) }
                ),
                shape = shape,
                color = bubbleColor,
                contentColor = onBubble
            ) {
                Column(Modifier.padding(vertical = 10.dp).padding(horizontal = 14.dp)) {
                    if (images.isNotEmpty()) {
                        // 一条消息可带多张图：横向排列，每张有稳定编号、可单独点开大图。
                        // 编号同时是 AI 复查时用的索引（见 inspect_image 工具）。
                        LazyRow(
                            modifier = Modifier.widthIn(max = 288.dp).height(96.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            items(images, key = { it.path }) { r ->
                                Box(Modifier.size(96.dp)) {
                                    ImageThumb(
                                        r.path,
                                        modifier = Modifier.clickable { onPreview(r.path) }
                                    )
                                    if (r.no > 0) {
                                        Box(
                                            modifier = Modifier
                                                .align(Alignment.BottomStart)
                                                .padding(4.dp)
                                                .clip(RoundedCornerShape(6.dp))
                                                .background(scheme.scrim.copy(alpha = 0.62f))
                                                .padding(horizontal = 5.dp, vertical = 1.dp)
                                        ) {
                                            Text(
                                                "#${r.no}",
                                                style = MaterialTheme.typography.labelSmall,
                                                color = Color.White
                                            )
                                        }
                                    }
                                }
                            }
                        }
                        if (showText) Spacer(Modifier.height(8.dp))
                    }
                    // v13 起 text 只装用户自己打的字：图片简介已挪进 imageRefs，
                    // 所以图文同发时文字可以放心显示，不会再把机器的观察当成用户的话。
                    if (showText) {
                        // 用 Markdown 渲染消息（AI 常输出标题/代码/表格），颜色沿用气泡文字色
                        com.y30.app.ui.common.MarkdownText(
                            text = msg.text,
                            color = onBubble,
                            fontSize = MaterialTheme.typography.bodyLarge.fontSize
                        )
                    }
                    // AI 单方语音消息：点开才能听（类微信语音气泡）。原文朗读按钮已移除。
                    if (msg.isAudio && msg.audioPath != null) {
                        VoiceBubble(
                            path = msg.audioPath,
                            shownAbove = msg.text.isNotBlank(),
                            tint = onBubble
                        )
                    }
                }
            }
        }
    }
}

/**
 * 可折叠的思考框（对应网页端「Thinking」卡片）。
 *
 * 默认收起，只显示一行摘要；点一下展开完整思考过程。收起态刻意做得轻——思考不是对话正文，
 * 常驻展开会喧宾夺主；但用户想核对「它为什么这么答」时必须能看到原文，所以不做摘要截断。
 */
@Composable
private fun ThoughtBox(thought: String) {
    val scheme = MaterialTheme.colorScheme
    var expanded by remember { mutableStateOf(false) }
    Surface(
        modifier = Modifier.widthIn(max = 320.dp).clickable { expanded = !expanded },
        shape = RoundedCornerShape(12.dp),
        color = scheme.surfaceContainerHighest.copy(alpha = 0.6f)
    ) {
        Column(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    if (expanded) "▾ 思考过程" else "▸ 思考过程",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant
                )
                Spacer(Modifier.width(6.dp))
                Text(
                    "（${thought.length} 字）",
                    style = MaterialTheme.typography.labelSmall,
                    color = scheme.onSurfaceVariant.copy(alpha = 0.7f)
                )
            }
            if (expanded) {
                Spacer(Modifier.height(6.dp))
                Text(
                    thought,
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ImageThumb(path: String, modifier: Modifier = Modifier) {
    val cxt = LocalContext.current
    val bmp by produceState<Bitmap?>(null, path) { value = ImageStore.loadThumb(cxt, path) }
    Box(
        modifier.size(96.dp).clip(RoundedCornerShape(16.dp)).then(modifier)
    ) {
        if (bmp != null) {
            Image(
                bitmap = bmp!!.asImageBitmap(),
                contentDescription = "图片消息",
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop
            )
        } else {
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surfaceContainerHighest))
        }
    }
}

@Composable
private fun ChatInput(
    text: String,
    onTextChange: (String) -> Unit,
    onSend: (String) -> Unit,
    onPickImage: () -> Unit,
    listening: Boolean,
    statusText: String,
    onMic: () -> Unit,
    stagedImages: List<String> = emptyList(),
    onRemoveStaged: (String) -> Unit = {},
    isGenerating: Boolean = false,
    isPaused: Boolean = false,
    onStop: () -> Unit = {},
    onTogglePause: () -> Unit = {}
) {
    val scheme = MaterialTheme.colorScheme
    val canSend = text.isNotBlank() || stagedImages.isNotEmpty()

    Column(Modifier.fillMaxWidth()) {
        // 待发图片：横向缩略图，点 × 单张移除；输入框里的草稿完全不受影响。
        if (stagedImages.isNotEmpty()) {
            Text(
                "已选 ${stagedImages.size}/${ImageRefs.MAX_PER_MESSAGE} 张 · 可输入文字一起发送",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.primary,
                modifier = Modifier.padding(start = 20.dp, bottom = 2.dp)
            )
            LazyRow(
                modifier = Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                items(stagedImages, key = { it }) { path ->
                    Box(Modifier.size(64.dp)) {
                        ImageThumb(path, modifier = Modifier.size(64.dp))
                        Box(
                            modifier = Modifier
                                .align(Alignment.TopEnd)
                                .size(20.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(scheme.surface.copy(alpha = 0.92f))
                                .clickable { onRemoveStaged(path) },
                            contentAlignment = Alignment.Center
                        ) {
                            Icon(
                                Icons.Rounded.Close,
                                contentDescription = "移除这张",
                                modifier = Modifier.size(14.dp),
                                tint = scheme.onSurface
                            )
                        }
                    }
                }
            }
        }
        // 录音中在输入框上方显示状态（正在加载模型 / 正在聆听 / 正在识别）
        if (listening && statusText.isNotBlank()) {
            Text(
                statusText,
                style = MaterialTheme.typography.bodySmall,
                color = scheme.primary,
                modifier = Modifier.padding(start = 20.dp)
            )
        }
        // 生成中给出状态行：暂停时明确提示「已暂停」，避免用户以为按钮没生效。
        if (isGenerating) {
            Text(
                if (isPaused) "已暂停 · 点继续恢复" else "AI 正在回复…",
                style = MaterialTheme.typography.bodySmall,
                color = if (isPaused) scheme.tertiary else scheme.primary,
                modifier = Modifier.padding(start = 20.dp, bottom = 2.dp)
            )
        }
        Row(
            Modifier.fillMaxWidth()
                .padding(start = 8.dp, end = 12.dp, top = 4.dp, bottom = 12.dp)
                .padding(bottom = 8.dp),
            verticalAlignment = Alignment.Bottom
        ) {
            IconButton(onClick = onMic) {
                Icon(
                    Icons.Rounded.Mic,
                    contentDescription = if (listening) "结束语音输入" else "语音输入",
                    tint = if (listening) scheme.primary else scheme.onSurfaceVariant
                )
            }
            IconButton(onClick = onPickImage) {
                Icon(Icons.Rounded.Image, contentDescription = "发送图片", tint = scheme.onSurfaceVariant)
            }
            TextField(
                value = text,
                onValueChange = onTextChange,
                modifier = Modifier.weight(1f).heightIn(min = 48.dp, max = 140.dp),
                placeholder = { Text(if (listening) "请说话…" else "发消息…") },
                shape = RoundedCornerShape(24.dp),
                colors = TextFieldDefaults.colors(
                    focusedContainerColor = scheme.surfaceContainer,
                    unfocusedContainerColor = scheme.surfaceContainer,
                    disabledContainerColor = scheme.surfaceContainer,
                    focusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    unfocusedIndicatorColor = androidx.compose.ui.graphics.Color.Transparent,
                    cursorColor = scheme.primary
                )
            )
            if (isGenerating) {
                // 生成中：发送键换成「暂停/继续」+「停止」，停止会真正断开当前请求。
                IconButton(onClick = onTogglePause) {
                    Icon(
                        if (isPaused) Icons.Rounded.PlayArrow else Icons.Rounded.Pause,
                        contentDescription = if (isPaused) "继续生成" else "暂停生成",
                        tint = scheme.primary
                    )
                }
                IconButton(onClick = onStop) {
                    Icon(Icons.Rounded.Stop, contentDescription = "停止生成", tint = scheme.error)
                }
            } else {
                IconButton(
                    onClick = { if (canSend) onSend(text) },
                    enabled = canSend
                ) {
                    Icon(Icons.Rounded.Send, contentDescription = "发送", tint = if (canSend) scheme.primary else scheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun VoiceBubble(path: String, shownAbove: Boolean, tint: Color) {
    val player = remember { MediaPlayer() }
    var playing by remember { mutableStateOf(false) }
    var durationMs by remember { mutableIntStateOf(0) }

    DisposableEffect(path) {
        try {
            player.setDataSource(path)
            player.prepare()
            durationMs = player.duration
            player.setOnCompletionListener {
                playing = false
                DebugLogger.log(DebugLevel.INFO, "Y30Voice", "播放完成：${path}（${durationMs / 1000}s）")
            }
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, "Y30Voice", "语音预载失败 $e")
        }
        onDispose {
            try { player.stop() } catch (_: Exception) { }
            player.release()
        }
    }

    Row(
        modifier = Modifier
            .padding(top = if (shownAbove) 8.dp else 0.dp)
            .widthIn(min = 96.dp, max = 220.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(MaterialTheme.colorScheme.surfaceContainerHigh)
            .clickable {
                if (playing) {
                    try { player.pause() } catch (_: Exception) { }
                    playing = false
                    DebugLogger.log(DebugLevel.INFO, "Y30Voice", "暂停：$path")
                } else {
                    val ok = try {
                        if (player.isPlaying) player.seekTo(0)
                        else {
                            player.reset()
                            player.setDataSource(path)
                            player.prepare()
                        }
                        player.start()
                        true
                    } catch (e: Exception) {
                        DebugLogger.log(DebugLevel.ERROR, "Y30Voice", "播放失败 $e")
                        false
                    }
                    playing = ok
                    if (ok) {
                        durationMs = (try { player.duration } catch (_: Exception) { 0 })
                        DebugLogger.log(
                            DebugLevel.INFO, "Y30Voice",
                            "开始播放：$path 时长=${durationMs / 1000}s"
                        )
                    }
                }
            }
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        Icon(
            if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            contentDescription = if (playing) "暂停" else "播放语音",
            tint = tint,
            modifier = Modifier.size(22.dp)
        )
        // 简易声波纹：播放时跳动，提示“点开才能听”
        Row(verticalAlignment = Alignment.Bottom, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
            repeat(3) { i ->
                Box(
                    Modifier
                        .width(3.dp)
                        .height(if (playing) (9 + i * 4).dp else 6.dp)
                        .background(tint.copy(alpha = 0.85f))
                )
            }
        }
        Text(
            "${(durationMs / 1000.0).roundToInt()}\"",
            style = MaterialTheme.typography.bodySmall,
            color = tint
        )
    }
}

// ---------- 图片预览 ----------

@Composable
private fun ImagePreviewDialog(path: String, onDismiss: () -> Unit) {
    val cxt = LocalContext.current
    val bmp by produceState<Bitmap?>(null, path) { value = ImageStore.loadFull(cxt, path, 1600, 1600) }
    androidx.compose.ui.window.Dialog(onDismissRequest = onDismiss) {
        Box(
            Modifier.fillMaxSize().background(androidx.compose.ui.graphics.Color.Black.copy(alpha = 0.92f)),
            contentAlignment = Alignment.TopEnd
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp!!.asImageBitmap(),
                    contentDescription = "预览原图",
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Fit
                )
            } else {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
            }
            IconButton(onClick = onDismiss, modifier = Modifier.padding(8.dp)) {
                Icon(Icons.Rounded.Close, contentDescription = "关闭", tint = androidx.compose.ui.graphics.Color.White)
            }
        }
    }
}