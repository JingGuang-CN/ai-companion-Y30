package com.y30.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import com.y30.app.net.ApiConfig
import com.y30.app.tts.Tts
import com.y30.app.ui.nav.Y30App
import com.y30.app.ui.theme.Y30Theme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        com.y30.app.ui.components.DebugLogger.log(
            com.y30.app.ui.components.DebugLevel.INFO, "LIFE", "应用启动 v${BuildConfig.VERSION_NAME}"
        )
        // 启动即装载已保存的 API 配置（若已配置则注入真实模型客户端）
        ApiConfig.apply(this)
        // 拉起常驻前台服务（打开应用时补上，避免后台启动被系统拒绝后一直没起来）
        com.y30.app.service.Y30ForegroundService.start(this)
        // 初始化系统 TTS 引擎（官方方案，无额外依赖）
        Tts.init(this)
        // 通知点开时带着「这条消息属于哪个对话」：交给 ViewModel 去真正切换
        handleConvIntent(intent)
        setContent {
            // 主题跟随系统深浅色；形状 / 排版等级在 Y30Theme 内统一提供
            Y30Theme(darkTheme = isSystemInDarkTheme()) {
                Y30App()
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleConvIntent(intent)
    }

    /**
     * 通知 → 对话的跳转请求。
     *
     * 只投递请求，不自己改 `current_id`：切换对话要做数值结算、重载 API 配置，
     * 那条路径在 `ChatViewModel.selectConversation` 里，Activity 抢着改会跳过结算。
     */
    private fun handleConvIntent(i: android.content.Intent?) {
        val cid = i?.getStringExtra(com.y30.app.notify.Notifier.EXTRA_CONV_ID)
        if (cid.isNullOrBlank()) return
        i?.removeExtra(com.y30.app.notify.Notifier.EXTRA_CONV_ID)  // 防旋转/重建时重复请求
        com.y30.app.data.ConversationRouter.requestOpen(cid)
    }

    // 前台/后台探针：通知层据此判断"用户是不是正看着界面"（对齐微信/QQ，看着就不弹通知）
    override fun onResume() {
        super.onResume()
        com.y30.app.notify.AppVisibility.appResumed = true
    }

    override fun onPause() {
        // 退出结算：进程随时可能被系统回收，退后台是最后一个拿得稳的回调。
        // 与「切换对话 / 离开聊天页」共用 checkout 的幂等去重，不会重复记账。
        com.y30.app.domain.character.ConversationScope.onLeave(this, "退到后台")
        com.y30.app.notify.AppVisibility.appResumed = false
        super.onPause()
    }
}