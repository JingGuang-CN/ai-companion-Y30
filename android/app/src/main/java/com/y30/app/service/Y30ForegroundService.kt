package com.y30.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.y30.app.net.ApiConfig
import com.y30.app.notify.Notifier
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger

/**
 * 常驻前台服务：把进程提升为前台，降低被系统/厂商省电策略回收的概率。
 *
 * 边界（如实说明）：
 * - 类型为 specialUse（见 manifest），即「常驻 AI 助手」这一用途的合法类型；
 * - 服务只做三件事：活着 + 显示常驻通知 + 跑心跳循环（AI 主动消息的发起者）。
 *   心跳从 UI 的 ViewModel 搬到这里，才能在退后台/界面被回收时继续跑并弹通知；
 *   它只读本机配置与本地数据库、只对话用户配置的模型端点，不额外采集、不上报、不偷偷跑其它任务；
 * - 系统与厂商仍可能强杀。能否长期存活取决于是否加入电池优化白名单、以及 ROM 的自启动开关，
 *   本服务不保证"永不被杀"，故不对外声称能做到。
 */
class Y30ForegroundService : Service() {

    companion object {
        /** 服务是否在运行（设置页据此显示真实状态，不猜）。 */
        @Volatile
        var running = false
            private set

        /**
         * 尝试拉起常驻服务。
         * Android 12+ 限制后台启动前台服务：从开机广播等后台场景调用时可能被系统拒绝，
         * 此时如实记一条日志，等用户下次打开应用时补上。
         */
        fun start(context: Context) {
            val i = Intent(context, Y30ForegroundService::class.java)
            try {
                context.startForegroundService(i)
            } catch (e: Exception) {
                DebugLogger.log(
                    DebugLevel.WARN, "SVC",
                    "常驻服务拉起失败：${e.message}（后台启动前台服务受限，打开应用时会自动补上）"
                )
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Notifier.ensureChannels(this)
        val n = Notifier.aliveNotification(this)
        // Android 14+ 必须显式声明前台服务类型；类型与 manifest 中保持一致
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.ID_ALIVE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.ID_ALIVE, n)
        }
        running = true
        DebugLogger.log(DebugLevel.INFO, "SVC", "常驻前台服务已启动")
        // 进程可能由开机广播直接拉起，此时 Application 未必已装载配置，这里补装一次
        runCatching { ApiConfig.apply(this) }
        // 心跳循环的宿主就在这里：服务活着，退后台也能按时主动开口并弹通知
        com.y30.app.domain.heartbeat.HeartbeatRunner.start(this)
        // AI 自写脚本的调度器：与心跳共用同一个常驻进程，退后台也继续按节拍跑。
        com.y30.app.domain.script.ScriptRunner.start(this)
        // 节假日数据过期就后台更新一次（离网失败不影响任何功能，继续用本地表/旧缓存）
        runCatching { com.y30.app.domain.heartbeat.DayType.refreshIfStale(this) }
        // 记忆周期维护：推进三态 / 冷却衰减 imp / 回收过期 OVER。
        // 以前这些只在用户提问(search)时才发生，导致"不聊 = 记忆永不衰老"。
        runCatching { com.y30.app.memory.MemoryMaintainer.start(this) }
        // 补齐"谁来找我了"的记录 → 向量记忆：上次进程被杀 / 记忆开关曾关闭时留下的待写条目。
        // 后台低优先级补写，失败只记日志，不影响前台。
        val svc = this
        Thread {
            runCatching {
                if (com.y30.app.notify.NotifCapturePrefs.toMemory(svc) &&
                    com.y30.app.memory.MemoryPrefs.enabled(svc)
                ) {
                    val n = kotlinx.coroutines.runBlocking { NotifMemory.syncPending(svc) }
                    if (n > 0) DebugLogger.log(DebugLevel.INFO, "SVC", "补写消息记录到记忆：$n 条")
                }
            }.onFailure { DebugLogger.log(DebugLevel.WARN, "SVC", "补写消息记忆失败：${it.message}") }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DebugLogger.log(DebugLevel.INFO, "SVC", "常驻服务 onStartCommand")
        // 被系统杀掉后自动重建，配合常驻通知维持存活
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        DebugLogger.log(DebugLevel.WARN, "SVC", "常驻前台服务被销毁")
        super.onDestroy()
    }
}