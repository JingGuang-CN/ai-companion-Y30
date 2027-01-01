package com.y30.app.service

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.y30.app.net.ApiConfig
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger

/**
 * 开机自启：收到开机完成 / 应用被更新 广播后，拉起常驻前台服务。
 *
 * 边界（如实说明）：ColorOS、MIUI、EMUI 等 ROM 另设「自启动」厂商开关，
 * 应用**读不到**该开关的状态，也不能绕过它。这里只能保证：广播收到就尝试拉起，
 * 是否真的允许由系统决定；失败会在日志里留下原因，不假装成功。
 */
class Y30BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        DebugLogger.log(DebugLevel.INFO, "BOOT", "收到广播：$action")
        // 先装载 API 配置，再拉起常驻服务，保证服务起来时模型客户端已就绪
        runCatching { ApiConfig.apply(context) }
        Y30ForegroundService.start(context)
    }
}