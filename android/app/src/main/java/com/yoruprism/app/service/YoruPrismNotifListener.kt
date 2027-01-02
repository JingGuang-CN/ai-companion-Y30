package com.yoruprism.app.service

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import com.yoruprism.app.data.NotifRecord
import com.yoruprism.app.data.YoruPrismDatabase
import com.yoruprism.app.memory.MemoryPrefs
import com.yoruprism.app.notify.NotifCapturePrefs
import com.yoruprism.app.tools.AppControl
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class YoruPrismNotifListener : NotificationListenerService() {

    companion object {
        @Volatile private var instance: YoruPrismNotifListener? = null

        fun isRunning(): Boolean = instance != null

        private val IM_PACKAGES = setOf(
            "com.tencent.mm",
            "com.tencent.mobileqq",        // QQ
            "com.tencent.tim",             // TIM
            "com.tencent.wework",
            "com.tencent.androidqqmail",
            "com.alibaba.android.rimet",
            "com.ss.android.lark",
            "com.xingin.xhs",
            "com.sina.weibo",
            "com.tencent.mm.enterprise"
        )

        private const val MAX_TEXT = 500

        private const val DEDUP_MS = 3_000L

        private const val KEEP_ROWS = 3_000
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onListenerConnected() {
        instance = this
        DebugLogger.log(DebugLevel.INFO, "NOTIF_CAP", "通知监听已连接：开始记录「谁来找我了」")
    }

    override fun onListenerDisconnected() {
        instance = null
        DebugLogger.log(DebugLevel.WARN, "NOTIF_CAP", "通知监听已断开（系统回收或用户关闭授权）")
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn ?: return
        if (n.packageName == packageName) return
        val notif = n.notification ?: return
        if (notif.flags and Notification.FLAG_ONGOING_EVENT != 0) return
        if (notif.flags and Notification.FLAG_GROUP_SUMMARY != 0) return

        val extras = notif.extras ?: return
        val title = textOf(extras, Notification.EXTRA_TITLE)
        val content = textOf(extras, Notification.EXTRA_TEXT).ifBlank {
            textOf(extras, Notification.EXTRA_BIG_TEXT)
        }.ifBlank { textOf(extras, Notification.EXTRA_SUMMARY_TEXT) }
        if (title.isBlank() && content.isBlank()) return

        val pkg = n.packageName
        com.yoruprism.app.domain.script.ScriptBus.emit(
            com.yoruprism.app.domain.script.ScriptEvent(
                com.yoruprism.app.domain.script.ScriptEvent.NOTIFICATION,
                pkg = pkg,
                title = title.take(MAX_TEXT),
                text = content.take(MAX_TEXT)
            )
        )
        if (!NotifCapturePrefs.enabled(this)) return
        val isIm = pkg in IM_PACKAGES || looksLikeChat(pkg)
        val kind = if (isIm) "im" else "other"
        val postedAt = n.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
        val now = System.currentTimeMillis()

        scope.launch {
            runCatching {
                val dao = YoruPrismDatabase.get(applicationContext).notifDao()
                if (dao.existsSince(pkg, title, content, now - DEDUP_MS) > 0) return@runCatching
                val label = AppControl.labelOf(applicationContext, pkg)
                val record = NotifRecord(
                    pkg = pkg,
                    appLabel = label,
                    title = title.take(MAX_TEXT),
                    content = content.take(MAX_TEXT),
                    kind = kind,
                    postedAt = postedAt,
                    receivedAt = now
                )

                val verdict = NotifFilter.judge(record)
                if (verdict is NotifFilter.Verdict.Drop) {
                    DebugLogger.log(
                        DebugLevel.INFO, "NOTIF_CAP",
                        "丢弃[${record.appLabel}]：${(verdict as NotifFilter.Verdict.Drop).reason}"
                    )
                    return@runCatching
                }

                val id = dao.insert(record)
                dao.trim(KEEP_ROWS)
                DebugLogger.log(
                    DebugLevel.INFO, "NOTIF_CAP",
                    "捕获[$kind] ${label}｜${title.take(20)}：${content.take(40)}"
                )

                val allow = verdict is NotifFilter.Verdict.Allow
                if (!allow) {
                    val reason = (verdict as? NotifFilter.Verdict.LocalOnly)?.reason ?: "未通过准入"
                    DebugLogger.log(
                        DebugLevel.INFO, "NOTIF_MEM",
                        "不写记忆[${record.appLabel}]：$reason"
                    )
                    dao.markSynced(id)
                } else if (NotifCapturePrefs.toMemory(applicationContext) &&
                    MemoryPrefs.enabled(applicationContext)
                ) {
                    NotifMemory.syncOne(applicationContext, record.copy(id = id))
                }
            }.onFailure {
                DebugLogger.log(DebugLevel.WARN, "NOTIF_CAP", "记录失败：${it.message}")
            }
        }
    }

    private fun looksLikeChat(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains(".chat") || p.contains("message") || p.contains("messaging") || p.contains(".im")
    }

    private fun textOf(extras: android.os.Bundle, key: String): String {
        val cs = extras.getCharSequence(key) ?: return ""
        return cs.toString().trim().let { if (TextUtils.isEmpty(it)) "" else it }
    }
}

object NotifMemory {

    private fun fmt(ts: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))

    suspend fun syncOne(context: Context, r: NotifRecord): Boolean {
        if (r.kind != "im") return true
        if (!NotifFilter.allowMemory(r)) {
            YoruPrismDatabase.get(context.applicationContext).notifDao().markSynced(r.id)
            return true
        }
        val who = r.title.ifBlank { r.appLabel }
        val content = NotifFilter.scrub(r.content.trim())
        if (content.isBlank()) return true
        val text = "${fmt(r.postedAt)} ${r.appLabel}里，$who 发来：「${content}」"
        return try {
            val store = com.yoruprism.app.memory.MemoryStore(context.applicationContext)
            val id = store.write(
                text, 2, 0.45f,
                source = com.yoruprism.vmem.data.MemorySource.NOTIF
            )
            val ok = id > 0
            if (ok) {
                YoruPrismDatabase.get(context.applicationContext).notifDao().markSynced(r.id)
            } else {
                DebugLogger.log(DebugLevel.WARN, "NOTIF_MEM", "记忆写入返回失败：$text")
            }
            ok
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.WARN, "NOTIF_MEM", "记忆写入异常：${e.message}")
            false
        }
    }

    suspend fun syncPending(context: Context, limit: Int = 20): Int {
        val dao = YoruPrismDatabase.get(context.applicationContext).notifDao()
        var ok = 0
        for (r in dao.pendingMemory(limit)) {
            if (syncOne(context, r)) ok++
        }
        return ok
    }
}
