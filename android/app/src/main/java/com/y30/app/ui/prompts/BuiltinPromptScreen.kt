package com.y30.app.ui.prompts

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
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
import com.y30.app.prompt.EditablePrompt
import com.y30.app.prompt.EditablePrompts

/**
 * 「设置 → 提示词 → 内置提示词」列表。
 *
 * 简化后只剩 6 条**口吻类**文案（语音标记约定、状态块开头/规则/语气模板、通话口径、主动消息口径）。
 * 没有开关：把正文改空就等于关掉；改完即时生效，恢复默认一键还原。
 * 工具说明、判定器协议等工程提示词固定在 `PromptBook.kt`，不在这里出现。
 */
@Composable
fun BuiltinPromptList() {
    // SharedPreferences 不是 Flow，改完用这个计数器驱动界面重读一次。
    var revision by remember { mutableStateOf(0) }
    var query by remember { mutableStateOf("") }
    var editing by remember { mutableStateOf<EditablePrompt?>(null) }
    var confirmResetAll by remember { mutableStateOf(false) }

    val all = remember { EditablePrompts.ALL }
    val groups = remember { EditablePrompts.groups }
    val filtered = remember(query, revision) {
        val q = query.trim()
        if (q.isEmpty()) all
        else all.filter {
            it.title.contains(q, true) || it.key.contains(q, true) ||
                it.note.contains(q, true) || it.defaultText.contains(q, true) ||
                EditablePrompts.currentText(it.key).contains(q, true)
        }
    }
    val modifiedCount = remember(revision) { EditablePrompts.modifiedCount() }

    Column(Modifier.fillMaxSize()) {
        OutlinedTextField(
            value = query,
            onValueChange = { query = it },
            modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp),
            singleLine = true,
            placeholder = { Text("搜索名称 / 正文") },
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
            "改写后即时生效；把正文改空 = 这段不再发给模型。含 {{占位符}} 的是模板，保留占位符才会填入对应数据。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 10.dp)
        )

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
            contentPadding = PaddingValues(bottom = 16.dp)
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
                        modified = EditablePrompts.isModified(e.key),
                        onClick = { editing = e }
                    )
                }
            }
        }
    }

    editing?.let { e ->
        BuiltinPromptEditorDialog(
            entry = e,
            onSave = { text ->
                EditablePrompts.setText(e.key, text)
                revision++
                editing = null
            },
            onReset = {
                EditablePrompts.reset(e.key)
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
            text = { Text("所有改写过的正文会被清掉，全部回到出厂默认。自撰提示词不受影响。") },
            confirmButton = {
                TextButton(onClick = {
                    EditablePrompts.resetAll()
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
    entry: EditablePrompt,
    modified: Boolean,
    onClick: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = if (modified) scheme.surfaceContainerHigh else scheme.surfaceContainerLow
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    entry.title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (modified) {
                    Text(
                        "已改写",
                        style = MaterialTheme.typography.labelSmall,
                        color = scheme.primary
                    )
                }
            }
            Text(
                EditablePrompts.currentText(entry.key).ifBlank { "（已清空，这段不会发送）" }
                    .replace('\n', ' ').take(70),
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

@Composable
private fun BuiltinPromptEditorDialog(
    entry: EditablePrompt,
    onSave: (String) -> Unit,
    onReset: () -> Unit,
    onDismiss: () -> Unit
) {
    var text by remember(entry.key) { mutableStateOf(EditablePrompts.currentText(entry.key)) }
    val missing = EditablePrompts.missingVars(entry, text)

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
                    modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 260.dp),
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("发给模型的正文（留空 = 关闭这段）") }
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text) }) { Text("保存") } },
        dismissButton = {
            Row {
                if (EditablePrompts.isModified(entry.key)) {
                    TextButton(onClick = onReset) { Text("恢复默认") }
                }
                TextButton(onClick = onDismiss) { Text("取消") }
            }
        }
    )
}
