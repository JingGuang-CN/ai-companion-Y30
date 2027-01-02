package com.yoruprism.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yoruprism.app.net.ApiConfig
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger

class YoruPrismBootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        DebugLogger.log(DebugLevel.INFO, "BOOT", "收到广播：$action")
        runCatching { ApiConfig.apply(context) }
        YoruPrismForegroundService.start(context)
    }
}
