package com.y30.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import com.y30.app.data.ScriptEntity
import com.y30.app.data.Y30Database
import com.y30.app.domain.script.ScriptRuntime
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 常驻脚本管理页。
 *
 * 这里只做「查看 / 启停 / 删除 / 日志」，不提供脚本编辑器 —— 脚本内容由 AI
 * 在对话里自己写（write_script），用户想改逻辑也直接跟 AI 说，让它 update_script。
 */
@Composable
fun ScriptDetail(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val dao = remember { Y30Database.get(ctx).scriptDao() }
    val scripts by dao.observeAll().collectAsState(initial = emptyList())
    val running = scripts.count { it.enabled }

    var viewCode by remember { mutableStateOf<ScriptEntity?>(null) }
    var logText by remember { mutableStateOf<String?>(null) }
    var pendingDelete by remember { mutableStateOf<ScriptEntity?>(null) }
    var confirmStopAll by remember { mutableStateOf(false) }
    var confirmResetAll by remember { mutableStateOf(false) }
    var limitFor by remember { mutableStateOf<ScriptEntity?>(null) }

    Column(
        Modifier.fillMaxSize()
            .padding(horizontal = 16.dp)
            .verticalScroll(rememberScrollState())
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
            IconButton(onClick = onBack) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "返回")
            }
            Text("常驻脚本", style = MaterialTheme.typography.headlineSmall)
        }
        Spacer(Modifier.height(8.dp))

        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "当前 $running 个脚本在运行（共 ${scripts.size} 个）",
                    style = MaterialTheme.typography.titleMedium
                )
                Text(
                    "脚本由 AI 在对话里自己编写并保存，保存后默认停用，且默认只触发 1 次 —— 跑满后自动停止派发，" +
                        "想再跑一次点「重置触发」。这里可以查看源码、启停、改触发上限、查日志；" +
                        "要改逻辑直接跟 AI 说，让它更新脚本。界面点击只在脚本声明了应用白名单、且该应用在前台时生效。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Button(
                    onClick = { confirmResetAll = true },
                    enabled = scripts.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("重置全部触发状态") }
                Button(
                    onClick = { confirmStopAll = true },
                    enabled = running > 0,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = MaterialTheme.colorScheme.error
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) { Text("一键全部停用并重置") }
            }
        }
        Spacer(Modifier.height(16.dp))

        if (scripts.isEmpty()) {
            Text(
                "还没有脚本。跟 AI 说一句「帮我写个脚本：……」，它就会写好并存到这里。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        } else {
            scripts.forEach { s ->
                ScriptCard(
                    s = s,
                    onToggle = { on ->
                        scope.launch(Dispatchers.IO) {
                            dao.setEnabled(s.id, on, System.currentTimeMillis())
                            // 重新启用 = 从头再跑：清掉已触发标记与私有 KV。
                            if (on) {
                                dao.resetTrigger(s.id, System.currentTimeMillis())
                                dao.stateClear("${s.id}:%")
                            }
                            ScriptRuntime.markDirty()
                        }
                    },
                    onReset = {
                        scope.launch(Dispatchers.IO) {
                            dao.resetTrigger(s.id, System.currentTimeMillis())
                            dao.stateClear("${s.id}:%")
                            dao.insertLog(
                                com.y30.app.data.ScriptLogEntity(
                                    scriptId = s.id, level = "INFO", message = "用户手动重置触发状态"
                                )
                            )
                            ScriptRuntime.markDirty()
                        }
                    },
                    onLimit = { limitFor = s },
                    onCode = { viewCode = s },
                    onLogs = {
                        scope.launch(Dispatchers.IO) {
                            val rows = dao.logs(s.id, 50)
                            val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
                            logText = if (rows.isEmpty()) {
                                "（暂无日志）"
                            } else {
                                rows.joinToString("\n") {
                                    "[${fmt.format(Date(it.at))}] ${it.level} ${it.message}"
                                }
                            }
                        }
                    },
                    onDelete = { pendingDelete = s }
                )
                Spacer(Modifier.height(10.dp))
            }
        }
        Spacer(Modifier.height(20.dp))
    }

    viewCode?.let { s ->
        AlertDialog(
            onDismissRequest = { viewCode = null },
            title = { Text("源码 · ${s.name}") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(s.code, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { viewCode = null }) { Text("关闭") } }
        )
    }

    logText?.let { text ->
        AlertDialog(
            onDismissRequest = { logText = null },
            title = { Text("运行日志") },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(text, style = MaterialTheme.typography.bodySmall)
                }
            },
            confirmButton = { TextButton(onClick = { logText = null }) { Text("关闭") } }
        )
    }

    pendingDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除脚本？") },
            text = { Text("将删除「${s.name}」及其日志与私有状态，不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch(Dispatchers.IO) {
                        dao.clearLogs(s.id)
                        dao.stateClear("${s.id}:%")
                        dao.deleteById(s.id)
                        ScriptRuntime.markDirty()
                    }
                    pendingDelete = null
                }) { Text("删除", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } }
        )
    }

    if (confirmResetAll) {
        AlertDialog(
            onDismissRequest = { confirmResetAll = false },
            title = { Text("重置全部触发状态？") },
            text = { Text("所有脚本的触发次数与私有状态会清零，但不改变启用状态、不删日志。已跑满的脚本重置后可以再触发一次。") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch(Dispatchers.IO) {
                        dao.resetAllTriggers(System.currentTimeMillis())
                        dao.clearAllState()
                        ScriptRuntime.markDirty()
                    }
                    confirmResetAll = false
                }) { Text("重置") }
            },
            dismissButton = { TextButton(onClick = { confirmResetAll = false }) { Text("取消") } }
        )
    }

    limitFor?.let { s ->
        AlertDialog(
            onDismissRequest = { limitFor = null },
            title = { Text("触发上限 · ${s.name}") },
            text = { Text("跑满上限后自动停止派发，点「重置触发」可再跑一轮。周期性监控脚本请选「不限」。") },
            confirmButton = {
                Column {
                    listOf(1 to "1 次（一次性）", 3 to "3 次", 10 to "10 次", 0 to "不限（周期运行）")
                        .forEach { (n, label) ->
                            TextButton(onClick = {
                                scope.launch(Dispatchers.IO) {
                                    dao.setMaxRuns(s.id, n, System.currentTimeMillis())
                                    dao.insertLog(
                                        com.y30.app.data.ScriptLogEntity(
                                            scriptId = s.id, level = "INFO", message = "触发上限改为 $label"
                                        )
                                    )
                                    ScriptRuntime.markDirty()
                                }
                                limitFor = null
                            }) { Text(if (s.maxRuns == n) "✓ $label" else label) }
                        }
                }
            },
            dismissButton = { TextButton(onClick = { limitFor = null }) { Text("取消") } }
        )
    }

    if (confirmStopAll) {
        AlertDialog(
            onDismissRequest = { confirmStopAll = false },
            title = { Text("停止全部脚本？") },
            text = { Text("所有常驻脚本会被停用，触发计数与私有状态一并重置，屏幕唤醒锁释放。需要时再逐个启用。") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch(Dispatchers.IO) { ScriptRuntime.stopAll() }
                    confirmStopAll = false
                }) { Text("全部停用", color = MaterialTheme.colorScheme.error) }
            },
            dismissButton = { TextButton(onClick = { confirmStopAll = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun ScriptCard(
    s: ScriptEntity,
    onToggle: (Boolean) -> Unit,
    onReset: () -> Unit,
    onLimit: () -> Unit,
    onCode: () -> Unit,
    onLogs: () -> Unit,
    onDelete: () -> Unit
) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(s.name, style = MaterialTheme.typography.titleMedium)
                    val limit = if (s.maxRuns > 0) "上限 ${s.maxRuns} 次" else "不限次数"
                    Text(
                        "#${s.id} · ${if (s.enabled) "运行中" else "停用"} · 已触发 ${s.runCount} 次 · $limit" +
                            if (s.fired) " · 已跑满" else "",
                        style = MaterialTheme.typography.bodySmall,
                        color = if (s.fired) MaterialTheme.colorScheme.tertiary
                            else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Switch(checked = s.enabled, onCheckedChange = onToggle)
            }
            Text(
                "界面白名单：${s.allowPackages.ifBlank { "无（只允许读屏 / 通知 / 发消息）" }}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!s.lastError.isNullOrBlank()) {
                Text(
                    "最近错误：${s.lastError}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onReset) { Text("重置触发") }
                TextButton(onClick = onLimit) { Text("触发上限") }
                TextButton(onClick = onLogs) { Text("日志") }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                TextButton(onClick = onCode) { Text("查看源码") }
                TextButton(onClick = onDelete) {
                    Text("删除", color = MaterialTheme.colorScheme.error)
                }
            }
        }
    }
}
