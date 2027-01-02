package com.y30.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.y30.app.data.Y30Database
import com.y30.app.data.Y30Params
import com.y30.app.net.UsageStats
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext

/**
 * 「Token 仪表盘」：把 API 返回的 usage 记账可视化。
 *
 * 版式对齐主流控制台风格：顶部三张大数字卡 + 近 30 天用量柱状图 +
 * 按用途/按对话分卡。数据来自 [UsageStats]（SharedPreferences），本页只读；
 * 刷新是手动点按钮，不做自动轮询——统计页不该自己偷偷烧 token。
 */
@Composable
internal fun UsageDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    var snap by remember { mutableStateOf<UsageStats.Snapshot?>(null) }
    var titles by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var confirmReset by remember { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    var ctxLimit by remember { mutableIntStateOf(0) }

    LaunchedEffect(refresh) {
        snap = withContext(Dispatchers.IO) { UsageStats.snapshot(context) }
        ctxLimit = Y30Params.int(context, Y30Params.CONTEXT_LIMIT_TOKENS)
        titles = runCatching {
            withContext(Dispatchers.IO) {
                Y30Database.get(context).conversationDao()
                    .observeSummaries().first().associate { it.id to it.title }
            }
        }.getOrDefault(emptyMap())
    }

    // detailContainer 已带 verticalScroll，页面内不能再套滚动容器
    Column(detailContainer(Modifier)) {
        DetailHeader("Token 仪表盘", onBack)
        Spacer(Modifier.height(12.dp))

        val s = snap
        if (s == null) {
            Text("加载中…", style = MaterialTheme.typography.bodyMedium)
        } else {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                // 顶部三张大数字卡
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    StatCard(
                        "API 请求次数", groupNum(s.all.requests), "次",
                        Modifier.weight(1f)
                    )
                    StatCard(
                        "输入 Tokens", fmtTok(s.all.prompt), "tok",
                        Modifier.weight(1f)
                    )
                    StatCard(
                        "输出 Tokens", fmtTok(s.all.completion), "tok",
                        Modifier.weight(1f)
                    )
                }

                // 近 30 天用量柱状图
                ChartCard(
                    title = "Token 用量 · 近 30 天",
                    caption = "今日 ${fmtTok(s.today.prompt + s.today.completion)} tok · 命中率 ${fmtRate(s.all.hitRate)}",
                    days = s.days
                )

                // 按用途分卡
                SectionTitle("按用途")
                if (s.scopes.isEmpty()) {
                    EmptyCard("还没有数据：聊一句再回来点「刷新」")
                } else {
                    s.scopes.forEach { row ->
                        ScopeCard(row.scope, row.totals, s.all.prompt)
                    }
                }

                // 按对话分卡
                SectionTitle("按对话")
                if (s.convs.isEmpty()) {
                    EmptyCard("主聊与通话会按对话单独记账")
                } else {
                    ConvCard(titles, s.convs, ctxLimit)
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

// ==================== 版式组件 ====================

/** 顶部大数字卡：小灰标签 + 大号数字 + 灰色单位。 */
@Composable
private fun StatCard(label: String, value: String, unit: String, modifier: Modifier = Modifier) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = modifier
    ) {
        Column(Modifier.padding(horizontal = 14.dp, vertical = 12.dp)) {
            Text(
                label,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(6.dp))
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    value,
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1
                )
                if (unit.isNotEmpty()) {
                    Spacer(Modifier.padding(start = 4.dp))
                    Text(
                        unit,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

/** 图表卡：标题 + 右侧小注 + 30 天柱状图。 */
@Composable
private fun ChartCard(title: String, caption: String, days: List<UsageStats.DayRow>) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = MaterialTheme.typography.titleSmall,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    caption,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(10.dp))
            DailyBars(days)
        }
    }
}

/**
 * 近 30 天柱状图：纯 Canvas，不引第三方图表库。
 * 每根柱 = 当日 输入+输出 token；当日有值但数值太小也保底一根短柱，看得见"那天有量"。
 */
@Composable
private fun DailyBars(days: List<UsageStats.DayRow>) {
    if (days.isEmpty()) return
    val values = days.map { it.totals.prompt + it.totals.completion }
    val maxV = (values.maxOrNull() ?: 0L).coerceAtLeast(1L)
    val barColor = MaterialTheme.colorScheme.primary
    val axisColor = MaterialTheme.colorScheme.outlineVariant

    // 纵轴刻度：顶 = 近 30 天单日峰值，底 = 0；两列文字与图表同高对齐
    Row(verticalAlignment = Alignment.Bottom) {
        Column(
            Modifier.height(140.dp),
            verticalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                fmtTok(maxV),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Text(
                "0",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Spacer(Modifier.padding(start = 6.dp))
        Canvas(
            Modifier
                .weight(1f)
                .height(140.dp)
        ) {
            val n = values.size
            val gap = 2.dp.toPx()
            val barW = (size.width - gap * (n - 1)) / n
            // 底部基线
            drawLine(
                color = axisColor,
                start = Offset(0f, size.height - 0.5f),
                end = Offset(size.width, size.height - 0.5f),
                strokeWidth = 1f
            )
            values.forEachIndexed { i, v ->
                if (v <= 0L) return@forEachIndexed
                val h = (v.toFloat() / maxV) * size.height
                drawRoundRect(
                    color = barColor,
                    topLeft = Offset(i * (barW + gap), size.height - h),
                    size = Size(barW, h.coerceAtLeast(barW * 0.6f)),
                    cornerRadius = CornerRadius(barW / 2f, barW / 2f)
                )
            }
        }
    }
    Spacer(Modifier.height(6.dp))
    Row(Modifier.fillMaxWidth()) {
        Text(
            dateShort(days.first().date),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.weight(1f))
        Text(
            dateShort(days.last().date) + "（今天）",
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

/** 按用途卡：名称 + 数字 + 占总输入的比例条（一眼看出哪个用途是吞金兽）。 */
@Composable
private fun ScopeCard(scope: String, t: UsageStats.Totals, totalPrompt: Long) {
    val barColor = MaterialTheme.colorScheme.primary
    val trackColor = MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 14.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    scopeLabel(scope),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    "命中 ${fmtRate(t.hitRate)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "${t.requests} 次请求 · 输入 ${fmtTok(t.prompt)} · 输出 ${fmtTok(t.completion)} tok",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (totalPrompt > 0 && t.prompt > 0) {
                Spacer(Modifier.height(8.dp))
                Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                    val frac = (t.prompt.toFloat() / totalPrompt).coerceIn(0f, 1f)
                    drawLine(
                        color = trackColor,
                        start = Offset(0f, size.height / 2),
                        end = Offset(size.width, size.height / 2),
                        strokeWidth = size.height,
                        cap = StrokeCap.Round
                    )
                    if (frac > 0f) {
                        drawLine(
                            color = barColor,
                            start = Offset(0f, size.height / 2),
                            end = Offset(size.width * frac, size.height / 2),
                            strokeWidth = size.height,
                            cap = StrokeCap.Round
                        )
                    }
                }
            }
        }
    }
}

/** 按对话卡：每个对话一行，主数字是"当前上下文占用"。 */
@Composable
private fun ConvCard(
    titles: Map<String, String>,
    convs: List<UsageStats.ConvRow>,
    ctxLimit: Int
) {
    val barColor = MaterialTheme.colorScheme.primary
    val warnColor = MaterialTheme.colorScheme.error
    val trackColor = MaterialTheme.colorScheme.outlineVariant
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 10.dp)) {
            convs.forEachIndexed { i, c ->
                if (i > 0) Spacer(Modifier.height(10.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(
                            titles[c.cid] ?: c.cid,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1
                        )
                        Text(
                            "上下文 ${fmtTok(c.lastPrompt)} tok · ${c.totals.requests} 轮" +
                                if (ctxLimit > 0 && c.lastPrompt > 0) " · 占上限 ${(c.lastPrompt * 100 / ctxLimit).toInt().coerceAtMost(999)}%" else "",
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
                // 占上限比例条：与调度器同一条 70% 线——过线即红，红线就是下次裁剪点。
                if (ctxLimit > 0 && c.lastPrompt > 0) {
                    Spacer(Modifier.height(6.dp))
                    Canvas(Modifier.fillMaxWidth().height(5.dp)) {
                        val frac = (c.lastPrompt.toFloat() / ctxLimit).coerceIn(0f, 1f)
                        drawLine(
                            color = trackColor,
                            start = Offset(0f, size.height / 2),
                            end = Offset(size.width, size.height / 2),
                            strokeWidth = size.height,
                            cap = StrokeCap.Round
                        )
                        if (frac > 0f) {
                            drawLine(
                                color = if (c.lastPrompt >= ctxLimit * 0.70) warnColor else barColor,
                                start = Offset(0f, size.height / 2),
                                end = Offset(size.width * frac, size.height / 2),
                                strokeWidth = size.height,
                                cap = StrokeCap.Round
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold
    )
}

@Composable
private fun EmptyCard(text: String) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Text(
            text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(16.dp)
        )
    }
}

// ==================== 展示工具 ====================

/** token 数中文缩写：39300 → 3.9 万，130000000 → 1.30 亿（万/亿进位，对齐国内控制台习惯）。 */
private fun fmtTok(n: Long): String = when {
    n >= 100_000_000 -> "%.2f 亿".format(n / 100_000_000.0)
    n >= 10_000 -> "%.1f 万".format(n / 10_000.0)
    else -> n.toString()
}

/** 请求次数全量分组显示：6927 → 6,927。 */
private fun groupNum(n: Long): String = "%,d".format(n)

/** 命中率：null（服务端没给缓存明细）显示「—」。 */
private fun fmtRate(rate: Double?): String = rate?.let { "%.1f%%".format(it * 100) } ?: "—"

/** 日期轴标签：2027-01-01 → 1/1。 */
private fun dateShort(date: String): String = try {
    val p = date.split("-")
    "${p[1].toInt()}/${p[2].toInt()}"
} catch (_: Exception) {
    date
}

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
