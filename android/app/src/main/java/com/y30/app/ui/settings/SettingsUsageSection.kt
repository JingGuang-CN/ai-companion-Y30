package com.y30.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.y30.app.data.Y30Database
import com.y30.app.net.UsageStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 「Token 仪表盘」：把 API 返回的 usage 记账可视化。
 *
 * 四层视图：今日 / 累计总量、按用途分账、按对话分账、清零入口。
 * 数据来自 [UsageStats]（SharedPreferences），本页只读；刷新是手动点按钮，
 * 不做自动轮询——统计页不该自己偷偷烧 token，那就本末倒置了。
 */
@Composable
internal fun UsageDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    var snap by remember { mutableStateOf<UsageStats.Snapshot?>(null) }
    var titles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var confirmReset by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }

    LaunchedEffect(refresh) {
        snap = withContext(Dispatchers.IO) { UsageStats.snapshot(context) }
        titles = runCatching {
            withContext(Dispatchers.IO) {
                Y30Database.get(context).conversationDao()
                    .observeSummaries().first().associate { it.id to it.title }
            }
        }.getOrDefault(emptyMap())
    }

    Column(detailContainer(Modifier)) {
        DetailHeader("Token 仪表盘", onBack)
        Spacer(Modifier.height(12.dp))

        val s = snap
        if (s == null) {
            Text("加载中…", style = MaterialTheme.typography.bodyMedium)
        } else {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                SummaryCard("今日", s.today)
                SummaryCard("累计", s.all)

                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("按用途", style = MaterialTheme.typography.titleMedium)
                        if (s.scopes.isEmpty()) EmptyHint()
                        s.scopes.forEach { row ->
                            ScopeRowView(scopeLabel(row.scope), row.totals)
                        }
                    }
                }

                Surface(
                    shape = RoundedCornerShape(28.dp),
                    color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text("按对话", style = MaterialTheme.typography.titleMedium)
                        if (s.convs.isEmpty()) EmptyHint()
                        s.convs.forEach { c ->
                            Column(Modifier.fillMaxWidth()) {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            titles[c.cid] ?: c.cid,
                                            style = MaterialTheme.typography.titleSmall,
                                            maxLines = 1
                                        )
                                        Text(
                                            "当前上下文约 ${fmtTok(c.lastPrompt)} · ${c.totals.requests} 轮",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant
                                        )
                                    }
                                    Text(
                                        "命中 ${fmtRate(c.totals.hitRate)}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                Text(
                                    "输入 ${fmtTok(c.totals.prompt)} · 输出 ${fmtTok(c.totals.completion)}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    TextButton(onClick = { refresh++ }) { Text("刷新") }
                    TextButton(onClick = { confirmReset = true }) { Text("清零统计") }
                }
                Text(
                    "数据来自每次请求响应里的 usage 对象；流式请求需开启「设置 → 参数调整 → 流式请求携带用量统计」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(20.dp))
            }
        }
    }

    if (confirmReset) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text("清零 Token 统计？") },
            text = { Text("只清空仪表盘的记账数据，不影响对话、记忆与任何配置。此操作不可撤销。") },
            confirmButton = {
                TextButton(onClick = {
                    UsageStats.reset(context)
                    confirmReset = false
                    refresh++
                }) { Text("清零") }
            },
            dismissButton = {
                TextButton(onClick = { confirmReset = false }) { Text("取消") }
            }
        )
    }
}

@Composable
private fun SummaryCard(title: String, t: UsageStats.Totals) {
    Surface(
        shape = RoundedCornerShape(28.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(title, style = MaterialTheme.typography.titleMedium)
            Text(
                "${t.requests} 次请求 · 输入 ${fmtTok(t.prompt)} · 输出 ${fmtTok(t.completion)} tok",
                style = MaterialTheme.typography.bodyMedium
            )
            Text(
                "缓存命中 ${fmtTok(t.hit)} / 未命中 ${fmtTok(t.miss)} · 命中率 ${fmtRate(t.hitRate)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ScopeRowView(label: String, t: UsageStats.Totals) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, style = MaterialTheme.typography.bodyMedium)
            Text(
                "${t.requests} 次 · 输入 ${fmtTok(t.prompt)} · 输出 ${fmtTok(t.completion)}",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Text(
            "命中 ${fmtRate(t.hitRate)}",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun EmptyHint() {
    Text(
        "还没有数据：聊一句再回来点「刷新」（需要服务端返回 usage）",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

// ==================== 展示工具 ====================

/** token 数缩写：1234 → 1.2k，34000 → 34k，1234567 → 1.2M。 */
private fun fmtTok(n: Long): String = when {
    n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
    n >= 1_000 -> "%.1fk".format(n / 1_000.0).removeSuffix(".0") + "" // 34.0k → 34k
    else -> n.toString()
}

/** 命中率：null（服务端没给缓存明细）显示「—」。 */
private fun fmtRate(rate: Double?): String = rate?.let { "%.1f%%".format(it * 100) } ?: "—"

/** 用途 tag → 人话；新 tag 出现时原样显示，不猜。 */
private fun scopeLabel(tag: String): String = when (tag) {
    "MAIN" -> "主聊"
    "PHONE" -> "通话"
    "GATE" -> "模型门"
    "GATE_COMPOSE" -> "主动消息生成"
    "L3" -> "情感裁决"
    "F3" -> "日程判定"
    "MEMSUM" -> "记忆摘要"
    "MEMFACT" -> "记忆提取"
    "SCRIPT" -> "脚本补答"
    "VISION" -> "图片识别"
    "PLAIN" -> "其它轻量请求"
    else -> tag
}
