package com.yoruprism.app.ui.calls

import android.app.Application
import android.widget.Toast
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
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
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ExpandLess
import androidx.compose.material.icons.rounded.ExpandMore
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yoruprism.app.data.ToolRecord
import com.yoruprism.app.data.YoruPrismDatabase
import com.yoruprism.app.ui.components.EmptyHint
import com.yoruprism.app.ui.components.SearchInput
import com.yoruprism.app.ui.components.formatTime
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch

class CallLogViewModel(app: Application) : AndroidViewModel(app) {
    private val dao = YoruPrismDatabase.get(app).toolCallDao()
    val records: StateFlow<List<ToolRecord>> =
        dao.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun delete(id: Long) = viewModelScope.launch { dao.deleteById(id) }
    fun clearAll() = viewModelScope.launch { dao.clearAll() }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
fun CallLogScreen(modifier: Modifier = Modifier, vm: CallLogViewModel = viewModel()) {
    val all by vm.records.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var expandedId by remember { mutableStateOf<Long?>(null) }
    var pendingDelete by remember { mutableStateOf<ToolRecord?>(null) }
    var confirmClear by remember { mutableStateOf(false) }
    val context = LocalContext.current

    val filtered = all.filter { r ->
        query.isBlank() || r.toolName.contains(query, true) ||
                r.input.contains(query, true) || r.output.contains(query, true)
    }

    Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("调用审查", style = MaterialTheme.typography.headlineSmall, modifier = Modifier.weight(1f))
            if (all.isNotEmpty()) {
                IconButton(onClick = { confirmClear = true }) {
                    Icon(Icons.Rounded.Close, contentDescription = "清空全部记录", tint = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
        SearchInput(
            value = query,
            onValueChange = { query = it },
            placeholder = "搜索调用记录",
            onMicClick = { Toast.makeText(context, "语音搜索暂未开放", Toast.LENGTH_SHORT).show() }
        )
        Spacer(Modifier.height(12.dp))
        if (filtered.isEmpty()) {
            EmptyHint(
                if (query.isBlank()) "暂无调用记录。AI 每次调用工具或执行命令后都会记录在此。" else "没有匹配的记录。",
                Modifier.fillMaxSize()
            )
        } else {
            LazyColumn(
                contentPadding = PaddingValues(bottom = 16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                items(filtered, key = { it.id }) { r ->
                    ToolCallCard(
                        r,
                        expanded = expandedId == r.id,
                        onToggle = { expandedId = if (expandedId == r.id) null else r.id },
                        onLongPress = { pendingDelete = r }
                    )
                }
            }
        }
    }

    pendingDelete?.let { r ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这条记录？") },
            text = { Text("删除后不能再恢复。") },
            confirmButton = {
                TextButton(onClick = { vm.delete(r.id); pendingDelete = null }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空全部调用记录？") },
            text = { Text("将删除所有审查记录，且不可恢复。") },
            confirmButton = {
                TextButton(onClick = { vm.clearAll(); confirmClear = false }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }
}

@Composable
private fun ToolCallCard(
    r: ToolRecord,
    expanded: Boolean,
    onToggle: () -> Unit,
    onLongPress: () -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    val mono = FontFamily.Monospace
    Surface(
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onToggle, onLongClick = onLongPress)
            .animateContentSize(
                animationSpec = spring(stiffness = Spring.StiffnessMediumLow, dampingRatio = Spring.DampingRatioLowBouncy)
            ),
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainerHigh
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(r.toolName.ifBlank { "(未命名工具)" }, style = MaterialTheme.typography.titleMedium)
                    Text(formatTime(r.time), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                Icon(
                    if (expanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    contentDescription = if (expanded) "收起" else "展开",
                    tint = scheme.onSurfaceVariant
                )
            }
            if (expanded) {
                Spacer(Modifier.height(10.dp))
                sectionLabel("输入参数")
                Text(
                    r.input.ifBlank { "(空)" },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = mono),
                    color = scheme.onSurfaceVariant
                )
                Spacer(Modifier.height(8.dp))
                sectionLabel("返回结果")
                Text(
                    r.output.ifBlank { "(空)" },
                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = mono),
                    color = scheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun sectionLabel(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary
    )
}
