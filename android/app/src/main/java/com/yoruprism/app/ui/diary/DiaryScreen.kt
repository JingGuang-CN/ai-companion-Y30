package com.yoruprism.app.ui.diary

import android.Manifest
import android.app.Application
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material.icons.rounded.Delete
import androidx.compose.material.icons.rounded.EditNote
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import com.yoruprism.app.data.Diary
import com.yoruprism.app.data.YoruPrismDatabase
import com.yoruprism.app.ui.components.EmptyHint
import com.yoruprism.app.ui.components.SearchInput
import com.yoruprism.app.ui.components.formatTime
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

class DiaryViewModel(app: Application) : AndroidViewModel(app) {
    private val dao = YoruPrismDatabase.get(app).diaryDao()
    val diaries: StateFlow<List<Diary>> =
        dao.observeAll().stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    fun update(id: Long, title: String, content: String, tags: String) {
        viewModelScope.launch { dao.updateContent(id, title, content, tags) }
    }

    fun delete(id: Long) {
        viewModelScope.launch { dao.deleteById(id) }
    }
}

@Composable
fun DiaryScreen(modifier: Modifier = Modifier, vm: DiaryViewModel = viewModel()) {
    val all by vm.diaries.collectAsState()
    var query by rememberSaveable { mutableStateOf("") }
    var selected by remember { mutableStateOf<Diary?>(null) }
    var pendingDelete by remember { mutableStateOf<Diary?>(null) }
    val context = LocalContext.current

    val sttStatus by com.yoruprism.app.stt.Stt.status.collectAsState()
    val sttPartial by com.yoruprism.app.stt.Stt.partial.collectAsState()
    var sttBase by remember { mutableStateOf("") }
    LaunchedEffect(sttPartial, sttStatus) {
        if (sttStatus.isNotEmpty()) query = (sttBase + sttPartial).trim()
    }

    fun startStt() {
        com.yoruprism.app.stt.Stt.start(
            context,
            onFinal = { final ->
                query = if (final.isBlank()) query else (sttBase + final).trim()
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
        else Toast.makeText(context, "没有麦克风权限，无法语音搜索", Toast.LENGTH_SHORT).show()
    }

    val filtered = all.filter { d ->
        query.isBlank() || d.title.contains(query, true) ||
                d.content.contains(query, true) || d.tags.contains(query, true)
    }

    if (selected == null) {
        Column(modifier.fillMaxSize().padding(horizontal = 16.dp)) {
            Header("日记")
            SearchInput(
                value = query,
                onValueChange = { query = it },
                placeholder = "搜索日记",
                onMicClick = {
                    if (com.yoruprism.app.stt.Stt.busy) {
                        com.yoruprism.app.stt.Stt.stop()
                    } else {
                        sttBase = query.trim()
                        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
                            == PackageManager.PERMISSION_GRANTED
                        ) startStt() else micPerm.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            )
            if (sttStatus.isNotBlank()) {
                Spacer(Modifier.height(6.dp))
                Text(
                    sttStatus,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary
                )
            }
            Spacer(Modifier.height(12.dp))
            if (filtered.isEmpty()) {
                EmptyHint(if (query.isBlank()) "还没有日记。AI 会在聊天中自己写下值得记的事，写好后出现在这里。" else "没有匹配的日记。",
                    Modifier.fillMaxSize()
                )
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(bottom = 16.dp),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    items(filtered, key = { it.id }) { d ->
                        DiaryCard(d, onClick = { selected = d }, onLongClick = { pendingDelete = d })
                    }
                }
            }
        }
    } else {
        DiaryEditor(
            diary = selected!!,
            onBack = { selected = null },
            onDelete = {
                vm.delete(selected!!.id)
                selected = null
            }
        )
    }

    pendingDelete?.let { d ->
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            title = { Text("删除这篇日记？") },
            text = { Text("删除后不能再恢复。") },
            confirmButton = {
                TextButton(onClick = { vm.delete(d.id); pendingDelete = null }) { Text("删除") }
            },
            dismissButton = { TextButton(onClick = { pendingDelete = null }) { Text("取消") } }
        )
    }
}

@Composable
private fun Header(title: String) {
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, style = MaterialTheme.typography.headlineSmall)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun DiaryCard(d: Diary, onClick: () -> Unit, onLongClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        modifier = Modifier.fillMaxWidth().combinedClickable(onClick = onClick, onLongClick = onLongClick),
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainerHigh
    ) {
        Column(Modifier.padding(16.dp)) {
            Text(d.title.ifBlank { "无标题日记" }, style = MaterialTheme.typography.titleMedium)
            Text(formatTime(d.createdAt), style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            Text(
                d.content.ifBlank { "(空)" },
                style = MaterialTheme.typography.bodyMedium,
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
                color = scheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun DiaryEditor(diary: Diary, onBack: () -> Unit, onDelete: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    var title by rememberSaveable(diary.id) { mutableStateOf(diary.title) }
    var tags by rememberSaveable(diary.id) { mutableStateOf(diary.tags) }
    var content by rememberSaveable(diary.id) { mutableStateOf(diary.content) }
    val vm = viewModel<DiaryViewModel>()

    LaunchedEffect(title, tags, content) {
        kotlinx.coroutines.delay(600)
        vm.update(diary.id, title, content, tags)
    }

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(top = 4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Rounded.ArrowBack, contentDescription = "返回")
            }
            Text("编辑日记", style = MaterialTheme.typography.titleLarge, modifier = Modifier.weight(1f))
            IconButton(onClick = onDelete) {
                Icon(Icons.Rounded.Delete, contentDescription = "删除", tint = scheme.error)
            }
        }
        TextField(
            value = title,
            onValueChange = { title = it },
            placeholder = { Text("标题") },
            modifier = Modifier.fillMaxWidth(),
            colors = fieldColors(scheme.primary)
        )
        Spacer(Modifier.height(8.dp))
        TextField(
            value = tags,
            onValueChange = { tags = it },
            placeholder = { Text("标签（空格分隔）") },
            modifier = Modifier.fillMaxWidth(),
            colors = fieldColors(scheme.primary)
        )
        Spacer(Modifier.height(8.dp))
        TextField(
            value = content,
            onValueChange = { content = it },
            placeholder = { Text("正文…") },
            modifier = Modifier.fillMaxSize(),
            colors = fieldColors(scheme.primary)
        )
    }
}

@Composable
private fun fieldColors(primary: Color) = TextFieldDefaults.colors(
    focusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    unfocusedContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    disabledContainerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    focusedIndicatorColor = Color.Transparent,
    unfocusedIndicatorColor = Color.Transparent,
    cursorColor = primary
)
