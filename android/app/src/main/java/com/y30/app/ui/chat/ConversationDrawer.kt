package com.y30.app.ui.chat

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.Chat
import androidx.compose.material.icons.rounded.MoreVert
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ConversationSummary
import com.y30.app.data.ProfileV2

/**
 * 左侧「对话收纳框」：列出全部会话、切换、新建、重命名、删除。
 *
 * 主对话（id=1）承载 v8 迁移过来的全部历史，且心跳/通话也挂在它上面，
 * 因此不允许删除，菜单里只给「重命名」；其它会话可整条删除（消息与图片/语音一同清掉）。
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun ConversationDrawerContent(
    conversations: List<ConversationSummary>,
    currentId: String,
    onSelect: (String) -> Unit,
    onCreate: (String) -> Unit,
    onRename: (String, String) -> Unit,
    onDelete: (String) -> Unit,
    onClear: (String) -> Unit,
    modifier: Modifier = Modifier
) {
    val scheme = MaterialTheme.colorScheme
    val context = LocalContext.current
    var menuFor by remember { mutableStateOf<String?>(null) }
    var renameFor by remember { mutableStateOf<String?>(null) }
    var deleteFor by remember { mutableStateOf<String?>(null) }
    var clearFor by remember { mutableStateOf<String?>(null) }
    var presetPicker by remember { mutableStateOf(false) }
    var renameText by remember { mutableStateOf("") }

    ModalDrawerSheet(modifier = modifier.width(300.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 18.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("对话", style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            IconButton(onClick = { presetPicker = true }) {
                Icon(Icons.Rounded.Add, contentDescription = "新建对话", tint = scheme.primary)
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(scheme.outlineVariant.copy(alpha = 0.4f)))

        if (conversations.isEmpty()) {
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Text(
                    "还没有对话，点右上角 + 新建",
                    style = MaterialTheme.typography.bodySmall,
                    color = scheme.onSurfaceVariant
                )
            }
        } else {
            LazyColumn(
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(2.dp),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(vertical = 8.dp)
            ) {
                items(conversations, key = { it.id }) { c ->
                    val selected = c.id == currentId
                    // 标签按「实际会不会主动」判定：preset 一旦手动微调就变 custom，
                    // 只看 preset 的话，codex 对话点过任一开关就丢掉标记。
                    val presetTag = when {
                        !ProfileV2.proactive(context, c.id) -> " · 静默"
                        ProfileV2.preset(context, c.id) == ProfileV2.PRESET_CODEX -> " · codex"
                        else -> ""
                    }
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (selected) scheme.secondaryContainer else Color.Transparent)
                            .combinedClickable(
                                onClick = { onSelect(c.id) },
                                onLongClick = { menuFor = c.id }
                            )
                            .padding(start = 12.dp, end = 4.dp, top = 10.dp, bottom = 10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            Icons.Rounded.Chat,
                            contentDescription = null,
                            modifier = Modifier.size(20.dp),
                            tint = if (selected) scheme.onSecondaryContainer else scheme.onSurfaceVariant
                        )
                        Spacer(Modifier.width(10.dp))
                        Column(Modifier.weight(1f)) {
                            Text(
                                c.title,
                                style = MaterialTheme.typography.bodyMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (selected) scheme.onSecondaryContainer else scheme.onSurface
                            )
                            Text(
                                (c.preview?.takeIf { it.isNotBlank() } ?: "还没有消息") + " · ${c.messageCount} 条" + presetTag,
                                style = MaterialTheme.typography.bodySmall,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                color = if (selected) scheme.onSecondaryContainer.copy(alpha = 0.75f)
                                else scheme.onSurfaceVariant
                            )
                        }
                        Box {
                            IconButton(onClick = { menuFor = c.id }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Rounded.MoreVert, contentDescription = "管理这个对话")
                            }
                            DropdownMenu(
                                expanded = menuFor == c.id,
                                onDismissRequest = { menuFor = null }
                            ) {
                                DropdownMenuItem(
                                    text = { Text("重命名") },
                                    onClick = {
                                        menuFor = null
                                        renameText = c.title
                                        renameFor = c.id
                                    }
                                )
                                DropdownMenuItem(
                                    text = { Text("清空聊天记录") },
                                    onClick = { menuFor = null; clearFor = c.id }
                                )
                                if (c.id != ConversationPrefs.DEFAULT_ID) {
                                    DropdownMenuItem(
                                        text = { Text("删除整个对话", color = scheme.error) },
                                        onClick = { menuFor = null; deleteFor = c.id }
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }

        Text(
            "长按或点 ⋮ 管理 · 清空只删记录，删除会连对话一起删 · 主对话不可删除",
            style = MaterialTheme.typography.labelSmall,
            color = scheme.onSurfaceVariant,
            modifier = Modifier.padding(start = 20.dp, end = 12.dp, top = 10.dp, bottom = 18.dp)
        )
    }

    renameFor?.let { id ->
        AlertDialog(
            onDismissRequest = { renameFor = null },
            title = { Text("重命名对话") },
            text = {
                TextField(
                    value = renameText,
                    onValueChange = { renameText = it },
                    singleLine = true,
                    placeholder = { Text("对话名称") }
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    onRename(id, renameText)
                    renameFor = null
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renameFor = null }) { Text("取消") } }
        )
    }

    clearFor?.let { id ->
        AlertDialog(
            onDismissRequest = { clearFor = null },
            title = { Text("清空聊天记录？") },
            text = { Text("只删除这个对话里的消息、图片和语音；对话本身、名称与档案设置都会保留。不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    onClear(id)
                    clearFor = null
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { clearFor = null }) { Text("取消") } }
        )
    }

    deleteFor?.let { id ->
        AlertDialog(
            onDismissRequest = { deleteFor = null },
            title = { Text("删除整个对话？") },
            text = { Text("对话本身会从这个列表消失，里面的消息、图片和语音一并删除，且不可恢复。只想清空内容请选「清空聊天记录」。") },
            confirmButton = {
                TextButton(onClick = {
                    onDelete(id)
                    deleteFor = null
                }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { deleteFor = null }) { Text("取消") } }
        )
    }

    if (presetPicker) {
        AlertDialog(
            onDismissRequest = { presetPicker = false },
            title = { Text("新建对话") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        "选一份预设。创建时会把参数、情感、记忆、心跳抄成这个对话的独立档案，" +
                            "之后各改各的，互不牵连。",
                        style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant
                    )
                    PresetOption(
                        title = "普通对话",
                        desc = "情感注入、L3、生理演化、向量记忆、心跳主动开口全开。",
                        onClick = {
                            presetPicker = false
                            onCreate(ProfileV2.PRESET_COMPANION)
                        }
                    )
                    PresetOption(
                        title = "codex",
                        desc = "只回答，不主动。情感 / 记忆 / 心跳与角色扮演类提示词全关，参数仍可单独调。",
                        onClick = {
                            presetPicker = false
                            onCreate(ProfileV2.PRESET_CODEX)
                        }
                    )
                }
            },
            confirmButton = {},
            dismissButton = { TextButton(onClick = { presetPicker = false }) { Text("取消") } }
        )
    }
}

/** 预设选项卡片：整块可点，避免小圆点难点中。 */
@Composable
private fun PresetOption(title: String, desc: String, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    val shape = RoundedCornerShape(14.dp)
    Row(
        Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(scheme.secondaryContainer.copy(alpha = 0.55f))
            .border(1.dp, scheme.outlineVariant.copy(alpha = 0.7f), shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Spacer(Modifier.height(3.dp))
            Text(desc, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
        }
        Spacer(Modifier.width(8.dp))
        Text("选择", style = MaterialTheme.typography.labelMedium, color = scheme.primary)
    }
}
