package com.y30.app.ui.components

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.KeyboardArrowUp
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import kotlin.math.roundToInt

/**
 * 开发期半透明日志叠加层：半透明底、按级别着色、可拖动、可折叠、自动滚动到底。
 * 仅供调试。由 [DebugLogger.overlayOn] 控制显隐（叠加层隐藏不影响日志记录）。
 */
@Composable
fun DebugLogOverlay(modifier: Modifier = Modifier) {
    if (!DebugLogger.overlayOn) return
    val daily by DebugLogger.entries.collectAsState()
    val probe by DebugLogger.probeEntries.collectAsState()
    // 叠加层同时看两条通道：日常在前、探针在后（探针已折叠，不会再把有用的行挤出视野）
    val entries = daily + probe
    var expanded by rememberSaveable { mutableStateOf(true) }
    var offsetY by rememberSaveable { mutableStateOf(0) }
    val scroll = rememberScrollState()

    Box(modifier.fillMaxSize()) {
        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(end = 8.dp)
                .offset(y = offsetY.dp)
                .widthIn(max = 360.dp)
                .pointerInput(Unit) {
                    detectDragGestures { change, drag ->
                        change.consume()
                        offsetY += drag.y.roundToInt()
                    }
                }
        ) {
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = Color.Black.copy(alpha = 0.66f)
            ) {
                Column(Modifier.padding(6.dp)) {
                    // 折叠条：级别计数 + 折叠/展开
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            "DBG ${entries.size} ▍心",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White
                        )
                        Icon(
                            if (expanded) Icons.Rounded.KeyboardArrowUp
                            else Icons.Rounded.KeyboardArrowDown,
                            contentDescription = if (expanded) "折叠" else "展开",
                            tint = Color.White,
                            modifier = Modifier.pointerInput(Unit) {
                                detectTapGestures { expanded = !expanded }
                            }
                        )
                    }
                }
            }
        }

        // 展开的日志正文
        if (expanded) {
            Column(
                Modifier
                    .align(Alignment.BottomStart)
                    .padding(6.dp)
                    .widthIn(max = 360.dp)
                    .offset(y = (-36).dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = Color.Black.copy(alpha = 0.66f)
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .padding(6.dp)
                    ) {
                        Text(
                            "近 ${entries.takeLast(60).size} 条 · 自动滚动",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color.White
                        )
                        Column(
                            Modifier
                                .heightIn(max = 200.dp)
                                .horizontalScroll(scroll)
                        ) {
                            entries.takeLast(60).forEach { e ->
                                LogLine(e)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun LogLine(e: DebugEntry) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Text(e.time, style = MaterialTheme.typography.labelSmall, color = Color(0xFFB0BEC5))
        Text(
            "${e.level.name}",
            style = MaterialTheme.typography.labelSmall,
            color = Color(e.level.color)
        )
        Text(
            "${e.tag} · ${e.msg}",
            style = MaterialTheme.typography.labelSmall,
            color = Color.White
        )
    }
}