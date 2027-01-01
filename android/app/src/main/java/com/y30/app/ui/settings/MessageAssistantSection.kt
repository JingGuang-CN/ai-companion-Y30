package com.y30.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.y30.app.memory.MemoryStore
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import com.y30.vmem.data.MemorySource
import kotlinx.coroutines.launch

/**
 * 「消息助手」页：谁来找我了。
 *
 * 从「辅助·权限」页拆出。那三个开关是**功能开关**，权限页只该放系统授权状态；
 * 授权本身（通知使用权）仍留在权限页，本页第一段给出前置提示。
 */
@Composable
internal fun MessageAssistantDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val scheme = MaterialTheme.colorScheme
    // 清理动作要 suspend 查库，用页面级作用域而不是裸线程：随页面退出自动取消，
    // 也不会在后台线程上写 Compose 状态。
    val scope = rememberCoroutineScope()
    var enabled by remember { mutableStateOf(com.y30.app.notify.NotifCapturePrefs.enabled(context)) }
    var proactive by remember { mutableStateOf(com.y30.app.notify.NotifCapturePrefs.proactive(context)) }
    var toMemory by remember { mutableStateOf(com.y30.app.notify.NotifCapturePrefs.toMemory(context)) }

    @Composable
    fun switchRow(title: String, desc: String, checked: Boolean, onToggle: (Boolean) -> Unit) {
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = scheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(desc, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
                }
                Spacer(Modifier.width(8.dp))
                Switch(checked = checked, onCheckedChange = onToggle)
            }
        }
    }

    Column(detailContainer(Modifier)) {
        DetailHeader("消息助手", onBack)
        Spacer(Modifier.height(8.dp))
        Text(
            "让 AI 知道你收到了谁的消息。需要先在「辅助·权限 → 通知使用权」里授权，" +
                "否则本页开关不会真正采到内容。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))

        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            switchRow(
                "记录他人消息",
                "微信/QQ 等应用弹通知时，记录「谁发的、说了什么」。只读系统通知栏，不读聊天数据库、不自动回复。",
                enabled
            ) { v ->
                enabled = v
                com.y30.app.notify.NotifCapturePrefs.setEnabled(context, v)
            }
            switchRow(
                "写进记忆",
                "把记录写进向量记忆，AI 日后能「想起」谁找过你。默认关闭——通知里混着支付、验证码、" +
                    "推文等非对话内容，写进长期记忆会被 AI 当成事实。",
                toMemory
            ) { v ->
                toMemory = v
                com.y30.app.notify.NotifCapturePrefs.setToMemory(context, v)
            }

            // —— 一键清理：把历史里由通知写入的记忆全部删掉（事故后补救 / 定期打扫）——
            var notifMemCount by remember { mutableStateOf(-1) }
            LaunchedEffect(toMemory) {
                notifMemCount = MemoryStore(context).countBySource(com.y30.vmem.data.MemorySource.NOTIF)
            }
            var confirmPurge by remember { mutableStateOf(false) }
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.weight(1f)) {
                    Text("清理通知来源的记忆", style = MaterialTheme.typography.titleSmall)
                    Text(
                        if (notifMemCount < 0) "统计中…"
                        else "当前有 $notifMemCount 条记忆是通知写进去的。一次性删掉它们，聊出来的记忆不受影响。",
                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant
                    )
                }
                TextButton(onClick = { confirmPurge = true }) { Text("清理") }
            }
            if (confirmPurge) {
                AlertDialog(
                    onDismissRequest = { confirmPurge = false },
                    title = { Text("删除通知来源的记忆？") },
                    text = { Text("将删除全部「由通知写入」的记忆（约 $notifMemCount 条），不可恢复；对话中提炼的记忆不受影响。") },
                    confirmButton = {
                        TextButton(onClick = {
                            confirmPurge = false
                            scope.launch {
                                val n = MemoryStore(context).clearBySource(MemorySource.NOTIF)
                                notifMemCount = 0
                                DebugLogger.log(DebugLevel.INFO, "MEM", "已清理通知来源记忆 $n 条")
                            }
                        }) { Text("删除") }
                    },
                    dismissButton = { TextButton(onClick = { confirmPurge = false }) { Text("取消") } }
                )
            }

            switchRow(
                "允许 AI 主动提醒",
                "关闭（默认）：只让 AI 知道，你主动说话时它才可能带到；打开：有人找你时 AI 可以在心跳里主动提一句。" +
                    "（你正看着聊天页时仍然不会打扰）",
                proactive
            ) { v ->
                proactive = v
                com.y30.app.notify.NotifCapturePrefs.setProactive(context, v)
            }
        }
        Spacer(Modifier.height(16.dp))
    }
}
