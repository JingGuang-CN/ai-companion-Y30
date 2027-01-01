package com.y30.app.ui.prompts

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.y30.app.data.Prompt
import com.y30.app.data.PromptPrefs
import com.y30.app.data.Y30Database
import com.y30.app.ui.components.formatTime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

/**
 * 提示词的数据层 + 可复用卡片/对话框。
 * 管理界面（列表、新建、删除确认）由「设置 → 提示词」页组装。
 *
 * 发送规则（用户决策）：**存在于本页的提示词一律发送给 AI**，除非用户把该条的开关关掉。
 * 因此不再是"单选一个系统提示词"，而是每条各有一个开关，可多条并存（如「角色设定」+「行为约束」）。
 */
class PromptViewModel(app: Application) : AndroidViewModel(app) {
    private val dao = Y30Database.get(app).promptDao()

    val prompts: StateFlow<List<Prompt>> =
        dao.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    /** 当前**不发送**的提示词 id 集合（交给界面显示每条开关的开/关）。 */
    val disabledIds = MutableStateFlow(PromptPrefs.disabledIds(app))

    /** 拨动某条提示词后的开关。 */
    fun setEnabled(id: Long, on: Boolean) {
        PromptPrefs.setEnabled(getApplication(), id, on)
        disabledIds.value = PromptPrefs.disabledIds(getApplication())
    }

    /** id==0 表示新建，否则更新（沿用原创建时间）。新提示词默认发送，无需额外登记。 */
    fun save(id: Long, title: String, content: String) {
        val t = title.trim()
        val c = content.trim()
        if (t.isEmpty() || c.isEmpty()) return
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            if (id == 0L) {
                dao.insert(Prompt(title = t, content = c, createdAt = now, updatedAt = now))
            } else {
                val existing = dao.getById(id) ?: return@launch
                dao.update(existing.copy(title = t, content = c, updatedAt = now))
            }
            // 不再"保存后自动抢占用唯一的生效位"：默认就是发送，用户可随时单独关掉某条。
        }
    }

    fun delete(id: Long) = viewModelScope.launch {
        dao.deleteById(id)
        // 顺手把这条移出关闭名单，避免名单里留下悬空 id
        PromptPrefs.forget(getApplication(), id)
        disabledIds.value = PromptPrefs.disabledIds(getApplication())
    }
}

/** 单个提示词的展示卡片：标题 + 内容预览 + 更新时间 + 「发送给 AI」开关 + 编辑/删除。 */
@Composable
fun PromptCard(
    p: Prompt,
    enabled: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onClick: () -> Unit,
    onEdit: () -> Unit,
    onDelete: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = if (enabled) scheme.primaryContainer else scheme.surfaceContainerHigh
    ) {
        Row(
            Modifier.padding(start = 16.dp, top = 12.dp, bottom = 12.dp, end = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(Modifier.weight(1f)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (enabled) "发送给 AI" else "不发送",
                        style = MaterialTheme.typography.labelSmall,
                        color = if (enabled) scheme.primary else scheme.outline
                    )
                }
                Text(p.title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(
                    p.content.replace('\n', ' ').take(60),
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(formatTime(p.updatedAt), style = MaterialTheme.typography.labelSmall, color = scheme.outline)
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Switch(checked = enabled, onCheckedChange = onToggleEnabled)
                IconButton(onClick = onEdit) { Icon(Icons.Rounded.Edit, "编辑", tint = scheme.onSurfaceVariant, modifier = Modifier.padding(0.dp)) }
                IconButton(onClick = onDelete) { Icon(Icons.Rounded.Delete, "删除", tint = scheme.error, modifier = Modifier.padding(0.dp)) }
            }
        }
    }
}

/** 新建 / 编辑提示词的对话框（标题 + 内容），按需展示。 */
@Composable
fun PromptEditorDialog(
    initial: String,
    initialTitle: String,
    onSave: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    var title by rememberSaveable(initialTitle) { mutableStateOf(initialTitle) }
    var content by rememberSaveable(initial) { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("提示词") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = title,
                    onValueChange = { title = it },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("标题") },
                    singleLine = true,
                    shape = RoundedCornerShape(16.dp)
                )
                OutlinedTextField(
                    value = content,
                    onValueChange = { content = it },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 120.dp),
                    label = { Text("内容（发送给 AI 的提示词）") },
                    shape = RoundedCornerShape(16.dp)
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = title.isNotBlank() && content.isNotBlank(),
                onClick = { onSave(title, content) }
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } }
    )
}