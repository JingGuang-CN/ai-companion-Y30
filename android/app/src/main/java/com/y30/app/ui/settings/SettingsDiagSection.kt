package com.y30.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.LinearProgressIndicator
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
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.y30.app.domain.heartbeat.HeartbeatPrefs
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import com.y30.app.ui.components.EmptyHint
import com.y30.app.domain.character.CharacterGroup
import com.y30.app.domain.character.CharacterHolder
import com.y30.app.domain.character.CharacterVariable

/** 由 SettingsScreen.kt 拆分而来（设置归位）。页面级函数请保持 internal，供路由调用。 */

internal fun groupName(g: CharacterGroup) = when (g) {
    CharacterGroup.PHYSICAL -> "生理"
    CharacterGroup.RELATION -> "关系"
    CharacterGroup.COGNITIVE -> "认知·社交"
    CharacterGroup.YANDERE -> "病娇"
    CharacterGroup.EMOTION -> "情绪"
}
@Composable
internal fun LogDetail(onBack: () -> Unit, vm: SettingsViewModel) {
    BackHandler { onBack() }
    val level by vm.logLevel.collectAsState()
    val levels = listOf("精简", "常规", "详细", "调试")
    // 日常日志与探针日志是两条独立通道（探针每 8 秒一条，不隔离会淹没一切）
    val entries by DebugLogger.entries.collectAsState()
    val probeEntries by DebugLogger.probeEntries.collectAsState()
    var showProbe by remember { mutableStateOf(false) }
    val shown = if (showProbe) probeEntries else entries
    val listState = rememberLazyListState()
    Column(detailContainer(Modifier)) {
        DetailHeader("日志管理", onBack)
        Spacer(Modifier.height(12.dp))
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("日志输出级别", style = MaterialTheme.typography.titleMedium)
                Text("级别越高记录越详细。日常建议保持「常规」，排查问题时切换到「详细」或「调试」。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    levels.forEach { l ->
                        FilterChip(selected = level == l, onClick = { vm.setLogLevel(l) }, label = { Text(l) })
                    }
                }
            }
        }
        Spacer(Modifier.height(16.dp))

        // —— 两条通道切换 ——
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(
                selected = !showProbe,
                onClick = { showProbe = false },
                label = { Text("日常日志${if (entries.isNotEmpty()) " (${entries.size})" else ""}") }
            )
            FilterChip(
                selected = showProbe,
                onClick = { showProbe = true },
                label = { Text("心跳探针${if (probeEntries.isNotEmpty()) " (${probeEntries.size})" else ""}") }
            )
        }
        Text(
            if (showProbe)
                "心跳探针：每 8 秒采样一次危险率，内容连续相同会自动折叠成一条并计数（×N）。" +
                    "它不写入日常日志，logcat 里也单独占用 tag Y30Probe（adb logcat -s Y30Probe）。"
            else
                "日常日志：对话、记忆、工具调用、错误等。心跳探针已分离到右边的「心跳探针」标签页。",
            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(top = 4.dp)
        )
        Spacer(Modifier.height(8.dp))
        Surface(shape = RoundedCornerShape(16.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            if (shown.isEmpty()) {
                Box(Modifier.fillMaxWidth().padding(20.dp), contentAlignment = Alignment.Center) {
                    Text(
                        if (showProbe) "暂无探针记录（需先启用心跳）。"
                        else "暂无日志。请启用「心跳」或先聊几句。",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            } else {
                LaunchedEffect(shown.size, showProbe) {
                    if (shown.isNotEmpty()) listState.scrollToItem(shown.size - 1)
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().height(320.dp).padding(8.dp),
                    verticalArrangement = Arrangement.spacedBy(3.dp)
                ) {
                    items(shown) { e ->
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                            Text(e.time, style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            Text(e.level.name, style = MaterialTheme.typography.labelSmall,
                                color = Color(e.level.color), modifier = Modifier.width(46.dp))
                            Text(
                                if (e.count > 1) "${e.msg}　×${e.count}" else e.msg,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = { if (showProbe) DebugLogger.clearProbe() else DebugLogger.clear() }) {
                Text(if (showProbe) "清空探针日志" else "清空日常日志")
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}

/**
 * 「调试与诊断」页。
 *
 * 收纳原散落在「情感变量」（开发者开盒 / 26 变量只读）与「心跳·触达」
 * （日志叠加层 / 模型门放行率 / 心跳审计）里的开发者工具：
 * 它们只服务于排查问题，不该和角色开关、心跳业务参数混在一起。
 */
@Composable
internal fun DebugDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val engine = remember { CharacterHolder.get(context) }
    var openBox by remember { mutableStateOf(engine.openBoxPref) }
    var overlay by remember { mutableStateOf(DebugLogger.overlayOn) }
    var auditText by remember { mutableStateOf<String?>(null) }
    // 与情感变量页共用同一套进程级初始化（init 内部幂等），避免页面退出取消加载
    LaunchedEffect(Unit) { CharacterHolder.ensureInitialized(context) }

    Column(detailContainer(Modifier)) {
        DetailHeader("调试与诊断", onBack)
        Spacer(Modifier.height(12.dp))

        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("开发者开盒查看", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "开盒后下方以只读方式展示全部 26 个变量数值（黑盒状态下用户看不到也改不了）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = openBox, onCheckedChange = { v ->
                        openBox = v; engine.openBox = v; engine.openBoxPref = v
                    })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("开发者日志叠加层", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "在聊天页右上角实时显示心跳日志（半透明、可拖、可折叠）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = overlay, onCheckedChange = { v ->
                        overlay = v
                        DebugLogger.overlayOn = v
                        if (v) {
                            DebugLogger.clear()
                            DebugLogger.log(
                                DebugLevel.INFO, "DBG",
                                "日志叠加层已开启：请同时开启「心跳」，此后会在聊天页实时显示主动触达日志"
                            )
                        }
                    })
                }
            }
        }
        Spacer(Modifier.height(12.dp))

        // —— 心跳模型门与审计 ——
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                val diagCid = com.y30.app.data.ConversationPrefs.currentId(context)
                val attempts = HeartbeatPrefs.gateAttempts(context, diagCid)
                val allowed = HeartbeatPrefs.gateAllowed(context, diagCid)
                Text("心跳模型门", style = MaterialTheme.typography.titleSmall)
                Text(
                    "放行率：" + if (attempts == 0) "暂无记录"
                    else "$allowed/$attempts = %.0f%%（越低说明它越懂得「不说」）".format(allowed * 100.0 / attempts),
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "说明：AI 先按概率决定「有没有冲动」，再让模型判断「此刻该不该说」。" +
                        "放行率长期接近 100% 说明模型太爱顺从，可在「参数调整 → 心跳节奏」调高「答否倾向」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = {
                    // 本对话的审计为主；本对话还没有记录时，把所有对话的拼起来（多对话并行后这是唯一能一眼看全的位置）
                    val mine = com.y30.app.domain.heartbeat.HeartbeatAudit.text(context, diagCid)
                    auditText = (if (mine.isNotBlank()) mine
                        else com.y30.app.domain.heartbeat.HeartbeatAudit.textAll(context))
                        .ifBlank { "（暂无记录：等概率门抽中后这里才会有内容）" }
                }) { Text("查看心跳审计（跨重启保留）") }
            }
        }
        Spacer(Modifier.height(12.dp))

        if (openBox) {
            val values = engine.currentMap()
            val byGroup = CharacterVariable.all.groupBy { it.group }
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("变量数值（只读）", style = MaterialTheme.typography.titleMedium)
                for ((group, list) in byGroup) {
                    Surface(
                        shape = RoundedCornerShape(20.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(groupName(group), style = MaterialTheme.typography.titleSmall,
                                color = MaterialTheme.colorScheme.primary)
                            list.forEach { d ->
                                val v = values[d.name] ?: d.def
                                val frac = (v - d.min) / (d.max - d.min)
                                Column {
                                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                                        Text("${d.label}（${d.name}）", style = MaterialTheme.typography.bodySmall)
                                        Text("%+.0f".format(v), style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.primary)
                                    }
                                    LinearProgressIndicator(
                                        progress = { frac.coerceIn(0f, 1f) },
                                        modifier = Modifier.fillMaxWidth().height(6.dp),
                                        color = MaterialTheme.colorScheme.primary,
                                        trackColor = MaterialTheme.colorScheme.surfaceContainerHighest
                                    )
                                }
                            }
                        }
                    }
                }
            }
        } else {
            EmptyHint("黑盒：情感变量对用户完全隐藏。开启上方「开发者开盒查看」后，这里会以只读方式展示全部数值。")
        }
        Spacer(Modifier.height(16.dp))
    }

    auditText?.let { text ->
        AlertDialog(
            onDismissRequest = { auditText = null },
            title = { Text("心跳审计（最近 200 条）") },
            text = {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { auditText = null }) { Text("关闭") } },
            dismissButton = {
                TextButton(onClick = {
                    com.y30.app.domain.heartbeat.HeartbeatAudit.clear(
                        context, com.y30.app.data.ConversationPrefs.currentId(context)
                    )
                    auditText = null
                }) { Text("清空记录") }
            }
        )
    }
}
