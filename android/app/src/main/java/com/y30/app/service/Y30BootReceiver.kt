package com.y30.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.y30.app.net.ApiConfig
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger

class Y30BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        DebugLogger.log(DebugLevel.INFO, "BOOT", "收到广播：$action")
        runCatching { ApiConfig.apply(context) }
        Y30ForegroundService.start(context)
    }
}
