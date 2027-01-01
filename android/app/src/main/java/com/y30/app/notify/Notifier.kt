package com.y30.app.notify

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import com.y30.app.MainActivity
import com.y30.app.R
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger

/**
 * 通知层：两条渠道，互不打扰。
 * - [CH_MSG]：AI 消息。AI 发出一条消息时推一条通知（正文即消息内容，点击回到聊天页）；
 *   但**用户正看着聊天页时不推** —— 消息已在眼前，不必重复提醒（对齐微信/QQ）。
 * - [CH_ALIVE]：常驻运行。前台服务的常驻通知，低优先级、无声、不可划走。
 *
 * 权限边界（如实说明）：Android 13+ 未授予 POST_NOTIFICATIONS 时，系统会静默丢弃通知，
 * 这里记一条日志，不做任何伪造——不假装"已通知成功"。
 */
object Notifier {
    /** AI 消息渠道（每条消息一条通知）。 */
    const val CH_MSG = "y30_ai_msg"

    /** 通知携带的「这条消息属于哪个对话」：点开时 MainActivity 据此切换对话。 */
    const val EXTRA_CONV_ID = "extra_conversation_id"

    /** 常驻运行渠道（前台服务）。 */
    const val CH_ALIVE = "y30_alive"

    /** 常驻通知的固定 id（固定才能被 startForeground 复用/更新）。 */
    const val ID_ALIVE = 1

    /** 心跳状态通知的固定 id（把「此刻概率多少」摆到眼前，避免体感与真实值脱节）。 */
    const val ID_HB_STATUS = 2

    private const val TITLE = "Y30"

    /** 创建两条渠道。minSdk=26，NotificationChannel 恒可用，无需版本判断。 */
    fun ensureChannels(context: Context) {
        val mgr = context.getSystemService(NotificationManager::class.java) ?: return
        mgr.createNotificationChannel(
            NotificationChannel(CH_MSG, "AI 消息", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "AI 每发出一条消息时提醒，通知内直接显示消息内容"
            }
        )
        mgr.createNotificationChannel(
            NotificationChannel(CH_ALIVE, "常驻运行", NotificationManager.IMPORTANCE_LOW).apply {
                description = "保持 Y30 在后台存活的常驻通知，静音、不可划走"
                setShowBadge(false)
            }
        )
    }

    /**
     * AI 发出一条消息 → 独立一条通知，通知正文即消息内容。
     *
     * 通知闸门（对齐微信 / QQ）：用户此刻正看着聊天页时，消息已经在他眼前，
     * 不再重复弹通知；只有当应用在后台 / 锁屏 / 停在别的页面时才提醒。
     */
    fun notifyMessage(context: Context, text: String) = notifyMessage(context, text, "")

    /**
     * 主动消息通知。
     *
     * @param cid 该消息所属的对话 UUID；非空时点开通知会切到那个对话（P3 起心跳可为任意对话发消息，
     *            点开却回到"当前正在看的那条"会显得消息莫名消失）。空串 = 不指定，保持旧行为。
     */
    fun notifyMessage(context: Context, text: String, cid: String) {
        if (AppVisibility.chatVisible()) {
            DebugLogger.log(DebugLevel.INFO, "NOTIF", "用户在聊天页，消息已在界面看到 → 跳过通知")
            return
        }
        val body = text.trim().ifBlank { "（空消息）" }
        val n = NotificationCompat.Builder(context, CH_MSG)
            .setSmallIcon(R.drawable.ic_y30_notif)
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

    /**
     * 脚本强提醒：高优先级 + 声音震动，用于「需要本人立刻点一下」这类即时提示。
     * 脚本用它提醒用户，不代替用户点击 —— 真人核验一类的确认始终由本人完成。
     */
    fun alert(context: Context, title: String, text: String, strong: Boolean) {
        val body = text.trim().ifBlank { "（脚本提醒）" }
        val b = NotificationCompat.Builder(context, CH_MSG)
            .setSmallIcon(R.drawable.ic_y30_notif)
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

    /** 前台服务的常驻通知（由 Y30ForegroundService 持有）。 */
    fun aliveNotification(context: Context): Notification =
        NotificationCompat.Builder(context, CH_ALIVE)
            .setSmallIcon(R.drawable.ic_y30_notif)
            .setContentTitle("Y30 正在后台运行")
            .setContentText(
                "AI 助手保持在线，可接收主动消息" +
                    (com.y30.app.domain.script.ScriptRuntime.activeCount.takeIf { it > 0 }
                        ?.let { "｜脚本 $it 个运行中" } ?: "")
            )
            .setContentIntent(openChat(context))
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .build()

    /**
     * 心跳状态通知：把「此刻想开口的概率」实时摆出来（同一 id 覆盖更新，不堆通知）。
     *
     * 为什么要它：用户体感「概率一直是 0.01%、从没超过 0.5%」，但真实数学是
     * —— 概率随静置时长涨到峰值再回落（胖尾）、且每拍只抽一次，抽中后锚点归零、曲线从头爬。
     * 没有持续的可见读数，只能靠猜；有了它，任何时刻都能一眼看到「现在多少、峰值多少、锚点何时归零」。
     *
     * 静默、低优先级、可划走（不是常驻侵占）；只在用户手动开启时才推。
     */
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
            .setSmallIcon(R.drawable.ic_y30_notif)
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

    /** 概率显示：小于 0.01% 时给更多小数位，否则给人读得懂的格式。 */
    private fun fmtPct(p: Double): String = when {
        p >= 0.1 -> "%.2f%%".format(p)
        p >= 0.01 -> "%.3f%%".format(p)
        else -> "%.4f%%".format(p)
    }

    /** 点击通知回到聊天页（MainActivity 为 singleTask，不会叠出新实例）。 */
    private fun openChat(context: Context, cid: String = ""): PendingIntent {
        val i = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (cid.isNotBlank()) putExtra(EXTRA_CONV_ID, cid)
        }
        // requestCode 必须随 cid 变：`FLAG_UPDATE_CURRENT` 会让相同 requestCode 的 PendingIntent
        // 复用同一份 extras，于是后一条通知的 cid 会覆盖前一条，点开全跳到同一个对话。
        val req = if (cid.isNotBlank()) (cid.hashCode() and 0xFFFF) else 0
        return PendingIntent.getActivity(
            context, req, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** 每条消息一个 id，多条通知可同时堆叠展示。 */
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