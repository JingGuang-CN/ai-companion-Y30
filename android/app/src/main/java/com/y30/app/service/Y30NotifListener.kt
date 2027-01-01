package com.y30.app.service

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.text.TextUtils
import com.y30.app.data.NotifRecord
import com.y30.app.data.Y30Database
import com.y30.app.memory.MemoryPrefs
import com.y30.app.notify.NotifCapturePrefs
import com.y30.app.tools.AppControl
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 「谁来找我了」——常驻通知监听服务。
 *
 * 职责只有一个：手机收到**别人**发来的消息通知（微信 / QQ / 短信等 IM）时，
 * 把"谁发的、说了什么、什么时候"记进本地数据库，并由 [NotifMemory] 写入向量记忆。
 *
 * 它不做的事（边界，如实说明）：
 * - 不读微信/QQ 的聊天数据库，只读系统通知栏里**用户本来就能看到**的那条通知；
 * - 不自动回复、不代发消息；
 * - 默认**只让 AI 知道，不主动打扰用户**（[NotifCapturePrefs.proactive] 默认 false，
 *   打开后 AI 才会在你离开聊天页时主动提一句——这是可选行为，不是默认行为）。
 *
 * 需要用户在系统「通知使用权 / 通知访问」里手动授权，应用无权自行开启。
 */
class Y30NotifListener : NotificationListenerService() {

    companion object {
        @Volatile private var instance: Y30NotifListener? = null

        /** 服务是否在运行（设置页据此显示真实状态，不猜）。 */
        fun isRunning(): Boolean = instance != null

        /**
         * 把这些包名里属于"聊天消息"的通知算作有人来找用户。
         * 表外的应用只要通知里有标题/正文也会被记录（kind=other），只是不计入"找人"提醒。
         */
        private val IM_PACKAGES = setOf(
            "com.tencent.mm",              // 微信
            "com.tencent.mobileqq",        // QQ
            "com.tencent.tim",             // TIM
            "com.tencent.wework",          // 企业微信
            "com.tencent.androidqqmail",   // QQ邮箱
            "com.alibaba.android.rimet",   // 钉钉
            "com.ss.android.lark",         // 飞书
            "com.xingin.xhs",              // 小红书（私信）
            "com.sina.weibo",              // 微博（私信）
            "com.tencent.mm.enterprise"    // 企业微信（备用包名）
        )

        /** 单条记录正文上限，避免一条超长通知撑爆数据库/上下文。 */
        private const val MAX_TEXT = 500

        /** 去重窗口：同一应用 + 同标题 + 同正文在 3 秒内重复上报视为同一条（微信刷新/重发）。 */
        private const val DEDUP_MS = 3_000L

        /** 最多保留多少条记录（超出按时间裁掉最旧的）。 */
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
        // 自己的通知不记（否则 AI 的主动消息和常驻通知会被自己读到，形成回声）
        if (n.packageName == packageName) return
        val notif = n.notification ?: return
        if (notif.flags and Notification.FLAG_ONGOING_EVENT != 0) return // 常驻通知（音乐/下载）不算找人
        if (notif.flags and Notification.FLAG_GROUP_SUMMARY != 0) return // 群摘要：内容只是"3 条新消息"，没价值

        val extras = notif.extras ?: return
        val title = textOf(extras, Notification.EXTRA_TITLE)
        val content = textOf(extras, Notification.EXTRA_TEXT).ifBlank {
            textOf(extras, Notification.EXTRA_BIG_TEXT)
        }.ifBlank { textOf(extras, Notification.EXTRA_SUMMARY_TEXT) }
        if (title.isBlank() && content.isBlank()) return

        val pkg = n.packageName
        // 脚本事件源：独立于「消息捕获 / 记忆」开关，脚本能力不该被记忆开关顺手关掉。
        // 只推送通知栏里已经可见的文本，不额外读取任何应用数据。
        com.y30.app.domain.script.ScriptBus.emit(
            com.y30.app.domain.script.ScriptEvent(
                com.y30.app.domain.script.ScriptEvent.NOTIFICATION,
                pkg = pkg,
                title = title.take(MAX_TEXT),
                text = content.take(MAX_TEXT)
            )
        )
        // 写记忆是另一条独立链路：用户关掉开关后不再落库，但脚本事件照常发出。
        if (!NotifCapturePrefs.enabled(this)) return
        val isIm = pkg in IM_PACKAGES || looksLikeChat(pkg)
        // 非聊天类通知（系统更新/下载完成等）只记录 kind=other，供 AI 了解设备动静，不计入找人
        val kind = if (isIm) "im" else "other"
        val postedAt = n.postTime.takeIf { it > 0 } ?: System.currentTimeMillis()
        val now = System.currentTimeMillis()

        scope.launch {
            runCatching {
                val dao = Y30Database.get(applicationContext).notifDao()
                // 去重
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

                // 准入判定（按**内容**，不是按包名）：
                // - Allow    → 本地记录 + 可入记忆
                // - LocalOnly→ 本地记录（供 read_notifications 现查），绝不入长期记忆
                // - Drop     → 纯噪音，连本地都不留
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

                // 向量记忆联动：只有 Allow 才写，且写入前脱敏。
                // 三个闸门都要过：
                //  ① [NotifCapturePrefs.toMemory]（用户开关，默认**关**）
                //  ② [MemoryPrefs.enabled]（记忆总开关）
                //  ③ [NotifFilter] 内容准入（资金/凭证/非人主体一律不进）
                val allow = verdict is NotifFilter.Verdict.Allow
                if (!allow) {
                    val reason = (verdict as? NotifFilter.Verdict.LocalOnly)?.reason ?: "未通过准入"
                    DebugLogger.log(
                        DebugLevel.INFO, "NOTIF_MEM",
                        "不写记忆[${record.appLabel}]：$reason"
                    )
                    // 标记为已处理，避免被 pendingMemory 反复捞出来重试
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

    /** 系统包名的兜底识别：包含 im/chat/message 的包名也按聊天类处理。 */
    private fun looksLikeChat(pkg: String): Boolean {
        val p = pkg.lowercase()
        return p.contains(".chat") || p.contains("message") || p.contains("messaging") || p.contains(".im")
    }

    /** 读取通知文本；String / CharSequence / SpannableString 都归一成 String。 */
    private fun textOf(extras: android.os.Bundle, key: String): String {
        val cs = extras.getCharSequence(key) ?: return ""
        return cs.toString().trim().let { if (TextUtils.isEmpty(it)) "" else it }
    }
}

/**
 * 通知 → 向量记忆的桥。
 *
 * 记忆条目形如：「2026-08-27 14:32 微信里，张三发来：「今晚吃饭吗」」——
 * 第三人称、带来源与时间，便于日后按"张三""微信""吃饭"检索。
 */
object NotifMemory {

    private fun fmt(ts: Long): String =
        java.text.SimpleDateFormat("yyyy-MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ts))

    /** 一条通知写成一条记忆。失败返回 false（记录保持待写，下次重试）。 */
    suspend fun syncOne(context: Context, r: NotifRecord): Boolean {
        if (r.kind != "im") return true // 非聊天通知不入记忆，避免噪音；直接标记已处理
        // 二次准入：补写历史记录（syncPending）走的是另一条路径，
        // 必须在写记忆的入口再判一次，否则旧数据里的支付通知会被"补写"重新灌进记忆。
        if (!NotifFilter.allowMemory(r)) {
            Y30Database.get(context.applicationContext).notifDao().markSynced(r.id)
            return true
        }
        val who = r.title.ifBlank { r.appLabel }
        // 脱敏：即便允许入记忆，金额/长数字串也一律打码
        val content = NotifFilter.scrub(r.content.trim())
        if (content.isBlank()) return true
        val text = "${fmt(r.postedAt)} ${r.appLabel}里，$who 发来：「${content}」"
        return try {
            val store = com.y30.app.memory.MemoryStore(context.applicationContext)
            val id = store.write(
                text, 2, 0.45f,
                source = com.y30.vmem.data.MemorySource.NOTIF
            ) // type=2 事件；importance 中等
            val ok = id > 0
            if (ok) {
                Y30Database.get(context.applicationContext).notifDao().markSynced(r.id)
            } else {
                DebugLogger.log(DebugLevel.WARN, "NOTIF_MEM", "记忆写入返回失败：$text")
            }
            ok
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.WARN, "NOTIF_MEM", "记忆写入异常：${e.message}")
            false
        }
    }

    /** 补齐所有待写记录（服务重启/记忆曾关闭 → 开启后补写）。返回写成功条数。 */
    suspend fun syncPending(context: Context, limit: Int = 20): Int {
        val dao = Y30Database.get(context.applicationContext).notifDao()
        var ok = 0
        for (r in dao.pendingMemory(limit)) {
            if (syncOne(context, r)) ok++
        }
        return ok
    }
}
