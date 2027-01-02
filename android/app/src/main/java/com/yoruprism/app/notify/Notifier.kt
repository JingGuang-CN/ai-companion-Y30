package com.yoruprism.app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.yoruprism.app.MainActivity
import com.yoruprism.app.R
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger

object Notifier {
    const val CH_MSG = "yoruprism_ai_msg"

    const val EXTRA_CONV_ID = "extra_conversation_id"

    const val CH_ALIVE = "yoruprism_alive"

    const val ID_ALIVE = 1

    const val ID_HB_STATUS = 2

    private const val TITLE = "YoruPrism"

    fun ensureChannels(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        mgr.createNotificationChannel(
            NotificationChannel(CH_MSG, "AI 消息", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "AI 每发出一条消息时提醒，通知内直接显示消息内容"
            }
        )
        mgr.createNotificationChannel(
            NotificationChannel(CH_ALIVE, "常驻运行", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持 YoruPrism 在后台存活的常驻通知，静音、不可划走"
                setShowBadge(false)
            }
        )
    }

    fun notifyMessage(context: Context, text: String) = notifyMessage(context, text, "")

    fun notifyMessage(context: Context, text: String, cid: String) {
        if (AppVisibility.chatVisible()) {
            DebugLogger.log(DebugLevel.INFO, "NOTIF", "用户在聊天页，消息已在界面看到 → 跳过通知")
            return
        }
        val body = text.trim().ifBlank { "（空消息）" }
        val n = NotificationCompat.Builder(context, CH_MSG)
            .setSmallIcon(R.drawable.ic_yoruprism_notif)
            .setContentTitle(TITLE)
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openChat(context, cid))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setCategory(NotificationCompat.CATEGORY_MESSAGE)
            .build()
        post(context, newId(), n, "AI 消息")
    }

    fun alert(context: Context, title: String, text: String, strong: Boolean) {
        val body = text.trim().ifBlank { "（脚本提醒）" }
        val b = NotificationCompat.Builder(context, CH_MSG)
            .setSmallIcon(R.drawable.ic_yoruprism_notif)
            .setContentTitle(title.ifBlank { TITLE })
            .setContentText(body)
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openChat(context))
            .setAutoCancel(true)
            .setPriority(NotificationCompat.PRIORITY_MAX)
            .setCategory(NotificationCompat.CATEGORY_ALARM)
        if (strong) {
            b.setDefaults(NotificationCompat.DEFAULT_ALL)
            b.setVibrate(longArrayOf(0, 300, 200, 300))
        }
        post(context, newId(), b.build(), "脚本提醒")
    }

    fun aliveNotification(context: Context): Notification =
        NotificationCompat.Builder(context, CH_ALIVE)
            .setSmallIcon(R.drawable.ic_yoruprism_notif)
            .setContentTitle("YoruPrism 正在后台运行")
            .setContentText(
                "AI 助手保持在线，可接收主动消息" +
                    (com.yoruprism.app.domain.script.ScriptRuntime.activeCount.takeIf { it > 0 }
                        ?.let { "｜脚本 $it 个运行中" } ?: "")
            )
            .setContentIntent(openChat(context))
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    fun heartbeatStatus(
        context: Context,
        currentPct: Double,
        peakPct: Double,
        idleHours: Double,
        n: Int,
        remainingHours: Double,
        note: String
    ) {
        val body = buildString {
            append("此刻想开口 ").append(fmtPct(currentPct))
            append("　峰值 ").append(fmtPct(peakPct))
            append("；静置 %.1f 小时".format(idleHours))
            if (n > 0) append("，你已连发未回 $n 条")
            if (remainingHours > 0) append("；约 %.1f 小时后爬到峰值".format(remainingHours))
            else append("；已过峰值，尾巴缓慢回落")
            if (note.isNotBlank()) append("\n").append(note)
        }
        val n2 = NotificationCompat.Builder(context, CH_ALIVE)
            .setSmallIcon(R.drawable.ic_yoruprism_notif)
            .setContentTitle("心跳状态")
            .setContentText(body.lineSequence().first())
            .setStyle(NotificationCompat.BigTextStyle().bigText(body))
            .setContentIntent(openChat(context))
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setShowWhen(false)
            .build()
        post(context, ID_HB_STATUS, n2, "心跳状态")
    }

    private fun fmtPct(p: Double): String = when {
        p >= 0.1 -> "%.2f%%".format(p)
        p >= 0.01 -> "%.3f%%".format(p)
        else -> "%.4f%%".format(p)
    }

    private fun openChat(context: Context, cid: String = ""): PendingIntent {
        val i = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (cid.isNotBlank()) putExtra(EXTRA_CONV_ID, cid)
        }
        val req = if (cid.isNotBlank()) (cid.hashCode() and 0xFFFF) else 0
        return PendingIntent.getActivity(
            context, req, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun newId(): Int = (System.currentTimeMillis() and 0x7FFFFFFF).toInt()

    private fun post(context: Context, id: Int, n: Notification, what: String) {
        try {
            NotificationManagerCompat.from(context).notify(id, n)
        } catch (e: SecurityException) {
            DebugLogger.log(DebugLevel.WARN, "NOTIF", "$what 通知未送达：$e（多为未授予通知权限）")
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.WARN, "NOTIF", "$what 通知未送达：${e.message}")
        }
    }
}
