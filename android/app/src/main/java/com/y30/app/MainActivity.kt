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
        ApiConfig.apply(this)
        com.y30.app.service.Y30ForegroundService.start(this)
        Tts.init(this)
        handleConvIntent(intent)
        setContent {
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

    private fun handleConvIntent(i: android.content.Intent?) {
        val cid = i?.getStringExtra(com.y30.app.notify.Notifier.EXTRA_CONV_ID)
        if (cid.isNullOrBlank()) return
        i?.removeExtra(com.y30.app.notify.Notifier.EXTRA_CONV_ID)
        com.y30.app.data.ConversationRouter.requestOpen(cid)
    }

    override fun onResume() {
        super.onResume()
        com.y30.app.notify.AppVisibility.appResumed = true
    }

    override fun onPause() {
        com.y30.app.domain.character.ConversationScope.onLeave(this, "退到后台")
        com.y30.app.notify.AppVisibility.appResumed = false
        super.onPause()
    }
}
