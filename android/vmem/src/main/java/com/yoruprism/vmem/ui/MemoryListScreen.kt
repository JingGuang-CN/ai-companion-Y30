package com.yoruprism.vmem.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Card
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.yoruprism.vmem.data.MemoryDatabase
import com.yoruprism.vmem.data.MemoryEntity
import com.yoruprism.vmem.data.MemoryState
import com.yoruprism.vmem.data.MemoryType
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun MemoryListScreen(modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val dao = remember { MemoryDatabase.get(ctx).memoryDao() }
    var items by remember { mutableStateOf<List<MemoryEntity>>(emptyList()) }

    LaunchedEffect(Unit) {
        items = dao.allDesc()
    }

    LazyColumn(
        modifier = modifier.fillMaxSize(),
        contentPadding = androidx.compose.foundation.layout.PaddingValues(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        items(items) { e ->
            Card(Modifier.fillMaxWidth()) {
                Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    Column(Modifier.weight(1f)) {
                        Text(e.content, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            text = "${typeName(e.type)} · ${stateName(e.state)} · imp=${"%.2f".format(e.imp)} · kp=${"%.4f".format(e.kp)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(e.createdAt)),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
        if (items.isEmpty()) {
            item {
                Text(
                    "暂无记忆。写一条吧：主包 YoruPrism 在对话中由 AI 总结写入。",
                    modifier = Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }
    }
}

private fun typeName(type: Int) = when (type) {
    MemoryType.FACT -> "事实"
    MemoryType.PREF -> "偏好"
    else -> "事件"
}

private fun stateName(state: Int) = when (state) {
    MemoryState.ACTIVE -> "活跃"
    MemoryState.DORMANT -> "休眠"
    else -> "沉睡"
}
