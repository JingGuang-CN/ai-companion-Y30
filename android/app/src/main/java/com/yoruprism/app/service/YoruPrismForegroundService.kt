package com.yoruprism.app.service

import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.yoruprism.app.net.ApiConfig
import com.yoruprism.app.notify.Notifier
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger

class YoruPrismForegroundService : Service() {

    companion object {
        @Volatile
        var running = false
            private set

        fun start(context: Context) {
            val i = Intent(context, YoruPrismForegroundService::class.java)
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
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(Notifier.ID_ALIVE, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(Notifier.ID_ALIVE, n)
        }
        running = true
        DebugLogger.log(DebugLevel.INFO, "SVC", "常驻前台服务已启动")
        runCatching { ApiConfig.apply(this) }
        com.yoruprism.app.domain.heartbeat.HeartbeatRunner.start(this)
        com.yoruprism.app.domain.script.ScriptRunner.start(this)
        runCatching { com.yoruprism.app.domain.heartbeat.DayType.refreshIfStale(this) }
        runCatching { com.yoruprism.app.memory.MemoryMaintainer.start(this) }
        val svc = this
        Thread {
            runCatching {
                if (com.yoruprism.app.notify.NotifCapturePrefs.toMemory(svc) &&
                    com.yoruprism.app.memory.MemoryPrefs.enabled(svc)
                ) {
                    val n = kotlinx.coroutines.runBlocking { NotifMemory.syncPending(svc) }
                    if (n > 0) DebugLogger.log(DebugLevel.INFO, "SVC", "补写消息记录到记忆：$n 条")
                }
            }.onFailure { DebugLogger.log(DebugLevel.WARN, "SVC", "补写消息记忆失败：${it.message}") }
        }.start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DebugLogger.log(DebugLevel.INFO, "SVC", "常驻服务 onStartCommand")
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        DebugLogger.log(DebugLevel.WARN, "SVC", "常驻前台服务被销毁")
        super.onDestroy()
    }
}
