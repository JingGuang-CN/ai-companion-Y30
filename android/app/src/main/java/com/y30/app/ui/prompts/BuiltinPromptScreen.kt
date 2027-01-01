package com.y30.app.ui.prompts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.y30.app.data.BuiltinPromptEntry
import com.y30.app.data.BuiltinPrompts

/**
 * 「设置 → 提示词 → 内置提示词」列表。
 *
 * 与「自撰提示词」并列的一页：把改造前写死在 Kotlin 里的全部提示词摊开，
 * 每条都可以改写正文、单独关闭、恢复默认；保存后下一条消息立即生效，不需要重启 App。
 */
@Composable
fun BuiltinPromptList() {
    // SharedPreferences 不是 Flow，改完用这个计数器驱动界面重读一次。
    var revision by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<BuiltinPromptEntry?>(null) }
    var confirmResetAll by remember { mutableStateOf(false) }

    val all = remember { BuiltinPrompts.all }
    val groups = remember { BuiltinPrompts.groups }
    val filtered = remember(query, revision) {
        val q = query.trim()
        if (q.isEmpty()) all
        else all.filter {
            it.title.contains(q, true) || it.key.contains(q, true) ||
                it.note.contains(q, true) || it.defaultText.contains(q, true) ||
                BuiltinPrompts.currentText(it.key).contains(q, true)
        }
    }
    val modifiedCount = remember(revision) { BuiltinPrompts.modifiedCount() }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            singleLine = true,
            placeholder = { Text("搜索名称 / 正文 / key") },
            shape = RoundedCornerShape(16.dp)
        )
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                "共 ${all.size} 条 · 已改写 $modifiedCount 条",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f)
            )
            TextButton(onClick = { confirmResetAll = true }) {
                Text("全部恢复默认")
            }
        }
        Text(
            "改写后即时生效；关闭某条后该段不再发给模型。含 {{占位符}} 的是模板，保留占位符才会填入对应数据。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 10.dp)
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(bottom = 16.dp)
        ) {
            groups.forEach { group ->
                val inGroup = filtered.filter { it.group == group }
                if (inGroup.isEmpty()) return@forEach
                item(key = "header:$group") {
                    Text(
                        group,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)
                    )
                }
                items(inGroup, key = { it.key }) { e ->
                    BuiltinPromptCard(
                        entry = e,
                        enabled = BuiltinPrompts.isEnabled(e.key),
                        modified = BuiltinPrompts.isModified(e.key),
                        onClick = { editing = e },
                        onToggle = { on ->
                            BuiltinPrompts.setEnabled(e.key, on)
                            revision++
                        }
                    )
                }
            }
        }
    }

    editing?.let { e ->
        BuiltinPromptEditorDialog(
            entry = e,
            enabled = BuiltinPrompts.isEnabled(e.key),
            onToggle = { on -> BuiltinPrompts.setEnabled(e.key, on); revision++ },
            onSave = { text ->
                BuiltinPrompts.setText(e.key, text)
                revision++
                editing = null
            },
            onReset = {
                BuiltinPrompts.reset(e.key)
                revision++
                editing = null
            },
            onDismiss = { editing = null }
        )
    }

    if (confirmResetAll) {
        AlertDialog(
            onDismissRequest = { confirmResetAll = false },
            title = { Text("恢复全部内置提示词？") },
            text = { Text("所有改写过的正文会被清掉，全部回到出厂默认；开关也一并恢复为发送。自撰提示词不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    BuiltinPrompts.resetAll()
                    revision++
                    confirmResetAll = false
                }) { Text("恢复") }
            },
            dismissButton = { TextButton(onClick = { confirmResetAll = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun BuiltinPromptCard(
    entry: BuiltinPromptEntry,
    enabled: Boolean,
    modified: Boolean,
    onClick: () -> Unit,
    onToggle: (Boolean) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = if (enabled) scheme.surfaceContainerHigh else scheme.surfaceContainerLow
    ) {
        Row(
            Modifier.padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (modified) {
                        Text(
                            "已改写",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.primary,
                            modifier = Modifier.padding(end = 8.dp)
                        )
                    }
                    if (!enabled) {
                        Text(
                            "已关闭",
                            style = MaterialTheme.typography.labelSmall,
                            color = scheme.error
                        )
                    }
                }
                Text(
                    entry.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    BuiltinPrompts.currentText(entry.key).replace('\n', ' ').take(60),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            Switch(checked = enabled, onCheckedChange = onToggle)
        }
    }
}

@Composable
private fun BuiltinPromptEditorDialog(
    entry: BuiltinPromptEntry,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onSave: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember(entry.key) { mutableStateOf(BuiltinPrompts.currentText(entry.key)) }
    val missing = BuiltinPrompts.missingVars(entry, text)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(entry.title) },
        text = {
            Column {
                Text(
                    entry.note,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                if (entry.vars.isNotEmpty()) {
                    Text(
                        "占位符：" + entry.vars.joinToString("、") { "{{$it}}" } + "（保留才会填入对应数据）",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(top = 6.dp)
                    )
                }
                if (missing.isNotEmpty()) {
                    Text(
                        "注意：已删掉 " + missing.joinToString("、") { "{{$it}}" } + "，对应数据将不会注入。",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.padding(top = 4.dp)
                    )
                }
                Spacer(Modifier.size(8.dp))
                OutlinedTextField(
                    value = text,
                    onValueChange = { text = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 240.dp),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("发送给模型的正文") }
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Switch(checked = enabled, onCheckedChange = onToggle)
                    Text(" 发送这段提示词", style = MaterialTheme.typography.bodySmall)
                }
                Text(
                    "key：${entry.key}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.outline
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("保存") } },
        dismissButton = {
            Row {
                if (BuiltinPrompts.isModified(entry.key)) {
                    TextButton(onClick = onReset) { Text("恢复默认") }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
