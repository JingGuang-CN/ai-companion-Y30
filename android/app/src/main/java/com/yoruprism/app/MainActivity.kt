package com.yoruprism.app

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import com.yoruprism.app.net.ApiConfig
import com.yoruprism.app.tts.Tts
import com.yoruprism.app.ui.nav.YoruPrismApp
import com.yoruprism.app.ui.theme.YoruPrismTheme

class MainActivity : ComponentActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        com.yoruprism.app.ui.components.DebugLogger.log(
            com.yoruprism.app.ui.components.DebugLevel.INFO, "LIFE", "应用启动 v${BuildConfig.VERSION_NAME}"
        )
        ApiConfig.apply(this)
        com.yoruprism.app.service.YoruPrismForegroundService.start(this)
        Tts.init(this)
        handleConvIntent(intent)
        setContent {
            YoruPrismTheme(darkTheme = isSystemInDarkTheme()) {
                YoruPrismApp()
            }
        }
    }

    override fun onNewIntent(intent: android.content.Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleConvIntent(intent)
    }

    private fun handleConvIntent(i: android.content.Intent?) {
        val cid = i?.getStringExtra(com.yoruprism.app.notify.Notifier.EXTRA_CONV_ID)
        if (cid.isNullOrBlank()) return
        i?.removeExtra(com.yoruprism.app.notify.Notifier.EXTRA_CONV_ID)
        com.yoruprism.app.data.ConversationRouter.requestOpen(cid)
    }

    override fun onResume() {
        super.onResume()
        com.yoruprism.app.notify.AppVisibility.appResumed = true
    }

    override fun onPause() {
        com.yoruprism.app.domain.character.ConversationScope.onLeave(this, "退到后台")
        com.yoruprism.app.notify.AppVisibility.appResumed = false
        super.onPause()
    }
}
