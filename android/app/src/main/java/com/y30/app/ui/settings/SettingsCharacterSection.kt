package com.y30.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import com.y30.app.data.Prompt
import com.y30.app.ui.prompts.BuiltinPromptList
import com.y30.app.memory.MemoryStore
import com.y30.app.domain.heartbeat.HeartbeatPrefs
import com.y30.app.ui.components.EmptyHint
import com.y30.app.ui.prompts.PromptCard
import com.y30.app.ui.prompts.PromptEditorDialog
import com.y30.app.ui.prompts.PromptViewModel
import com.y30.app.domain.character.CharacterHolder
import com.y30.vmem.MemoryHit
import kotlinx.coroutines.launch

/** 由 SettingsScreen.kt 拆分而来（设置归位）。页面级函数请保持 internal，供路由调用。 */

@Composable
internal fun PromptDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val vm: PromptViewModel = viewModel()
    val prompts by vm.prompts.collectAsState()
    val disabledIds by vm.disabledIds.collectAsState()
    val scheme = MaterialTheme.colorScheme
    var editing by remember { mutableStateOf<Prompt?>(null) }
    var creating by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<Prompt?>(null) }
    // 0 = 用户自撰提示词（原有功能）；1 = 内置提示词（可改写/关闭/恢复默认）
    var tab by remember { mutableStateOf(0) }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "返回")
            }
            Text("提示词", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            if (tab == 0) {
                IconButton(onClick = { creating = true }) {
                    Icon(Icons.Rounded.Add, contentDescription = "新建提示词", tint = scheme.primary)
                }
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = tab == 0,
                onClick = { tab = 0 },
                label = { Text("自撰提示词") }
            )
            FilterChip(
                selected = tab == 1,
                onClick = { tab = 1 },
                label = { Text("内置提示词") }
            )
        }
        Spacer(Modifier.height(10.dp))

        if (tab == 1) {
            BuiltinPromptList()
        } else if (prompts.isEmpty()) {
            EmptyHint(
                "还没有提示词。点右上角「+」撰写一个，例如“请用简洁口语风格回答”。\n" +
                    "写好后默认就会随每条消息一起交给 AI；不想要的那条，把卡片右侧的开关关掉即可。",
                Modifier.fillMaxSize()
            )
        } else {
            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
                contentPadding = PaddingValues(bottom = 16.dp)
            ) {
                items(prompts, key = { it.id }) { p ->
                    PromptCard(
                        p,
                        enabled = p.id !in disabledIds,
                        onToggleEnabled = { on -> vm.setEnabled(p.id, on) },
                        onClick = {},
                        onEdit = { editing = p },
                        onDelete = { pendingDelete = p }
                    )
                }
            }
        }
    }

    // 新建 / 编辑共用编辑器
    val target = editing ?: if (creating) Prompt(id = 0L) else null
    if (tab == 0 && target != null) {
        PromptEditorDialog(
            initial = editing?.content ?: "",
            initialTitle = editing?.title ?: "",
            onSave = { title, content ->
                vm.save(target.id, title, content)
                editing = null; creating = false
            },
            onDismiss = { editing = null; creating = false }
        )
    }

    pendingDelete?.let { p ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这个提示词？") },
            text = { Text("“${p.title}”删除后不能再恢复。") },
            confirmButton = {
                TextButton(onClick = { vm.delete(p.id); pendingDelete = null }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } }
        )
    }
}

/** 情感变量页：全局总闸与生理开关。按对话的注入开关已收进「对话档案」，此处不再重复。 */
@Composable
internal fun CharacterDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val engine = remember { CharacterHolder.get(context) }

    var l3 by remember { mutableStateOf(engine.l3Enabled) }
    var tick by remember { mutableStateOf(engine.tickEnabled) }
    var behavior by remember { mutableStateOf(engine.behaviorEnabled) }
    var hungerHidden by remember { mutableStateOf(engine.hungerHidden) }

    // 进程级作用域初始化：页面秒退也不会把「读库恢复状态」这一步取消掉（详见 CharacterHolder）
    LaunchedEffect(Unit) { CharacterHolder.ensureInitialized(context) }

    Column(detailContainer(Modifier)) {
        DetailHeader("情感变量", onBack)
        Spacer(Modifier.height(12.dp))

        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("L3 通道", style = MaterialTheme.typography.titleMedium)
                        Text("每轮主回复后，让 AI 再裁决一次情感变量增减并写入黑盒状态", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = l3, onCheckedChange = { v -> l3 = v; engine.l3Enabled = v })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("生理 tick 演化", style = MaterialTheme.typography.titleMedium)
                        Text("按时间缓慢演化精力 / 困意 / 饥饿 / 压力 / 健康（含情绪回稳；孤独独处 30 分钟 +1，用户输入每轮 -10）", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = tick, onCheckedChange = { v -> tick = v; engine.tickEnabled = v })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("隐藏饥饿", style = MaterialTheme.typography.titleMedium)
                        Text("饥饿不再进入提示词：AI 读不到它，后台仍照常演化并参与派生公式，数值固定为 20"
                            + "（hunger 越高越饿，20 = 刚吃完的「不饿」档，即她始终不饿）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = hungerHidden, onCheckedChange = { v -> hungerHidden = v; engine.hungerHidden = v })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("心理状态注入", style = MaterialTheme.typography.titleMedium)
                        Text("回复时把当前心理状态折算成文字拼进系统提示，零 API 开销，默认开", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    Switch(checked = behavior, onCheckedChange = { v -> behavior = v; engine.behaviorEnabled = v })
                }
                // 「情感注入（按对话）」唯一入口在「对话档案」页，本页不再重复放开关；
                // 「开发者开盒查看」+ 26 变量只读已移到「调试与诊断」页。
                Text("上轮生效标签：${engine.activeLabel.label}　|　当前已折算给心跳：K=%.2f M=%+.2f"
                    .format(
                        HeartbeatPrefs.k(context, com.y30.app.data.ConversationPrefs.currentId(context)),
                        HeartbeatPrefs.mood(context, com.y30.app.data.ConversationPrefs.currentId(context))
                    ),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        Spacer(Modifier.height(12.dp))

        Spacer(Modifier.height(16.dp))
    }
}
@Composable
internal fun MemoryDetail(onBack: () -> Unit, vm: SettingsViewModel) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val store = remember { MemoryStore(context) }
    val enabled by vm.memEnabled.collectAsState()
    val every by vm.summaryEvery.collectAsState()
    var items by remember { mutableStateOf<List<MemoryHit>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var confirmClear by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        items = store.listAll()
        loaded = true
    }

    Column(detailContainer(Modifier)) {
        DetailHeader("向量记忆", onBack)
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {

            Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("启用向量记忆", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
                        Switch(checked = enabled, enabled = true, onCheckedChange = { vm.setMemEnabled(it) })
                    }
                    Text("每轮对话会把相似度≥75%的回忆注入提示词。需另行安装「Y30 向量记忆」副包。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("总结间隔等数值参数在「参数调整 → 向量记忆」里调整。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }

            if (items.isEmpty()) {
                Text(
                    if (loaded) "尚无记忆。装了副包并完成对话后，AI 会在这里沉淀长期记忆。"
                    else "正在读取记忆…（若未安装副包则返回空）",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 8.dp)
                )
            } else {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    items.forEach { it ->
                        Surface(shape = RoundedCornerShape(20.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerHigh,
                            modifier = Modifier.fillMaxWidth()) {
                            Row(Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                                verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f).padding(end = 8.dp)) {
                                    Text(it.content, style = MaterialTheme.typography.bodyMedium)
                                    Text(
                                        "${typeName(it.type)} · ${stateName(it.state)} · imp=${"%.2f".format(it.imp)} · kp=${"%.4f".format(it.kp)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                IconButton(onClick = {
                                    scope.launch {
                                        if (store.delete(it.id)) {
                                            items = store.listAll()
                                        }
                                    }
                                }) {
                                    Icon(Icons.Rounded.Close, contentDescription = "删除", tint = MaterialTheme.colorScheme.error)
                                }
                            }
                        }
                    }
                }
            }

            TextButton(enabled = items.isNotEmpty(), onClick = { confirmClear = true }) {
                Text("清空全部记忆", color = MaterialTheme.colorScheme.error)
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空全部记忆？") },
            text = { Text("将删除副包里的全部记忆，不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch {
                        store.clear()
                        items = emptyList()
                        confirmClear = false
                    }
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }
}

internal fun typeName(type: Int) = when (type) {
    0 -> "事实"; 1 -> "偏好"; else -> "事件"
}

internal fun stateName(state: Int) = when (state) {
    0 -> "活跃"; 1 -> "休眠"; else -> "沉睡"
}
