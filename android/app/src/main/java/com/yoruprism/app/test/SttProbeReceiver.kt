package com.yoruprism.app.test

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yoruprism.app.stt.Stt
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class SttProbeReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.yoruprism.app.STT_PROBE"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val wav = intent.getStringExtra("wav")
        if (wav.isNullOrBlank()) {
            DebugLogger.log(DebugLevel.WARN, "STT", "自检未收到 wav 路径（--es wav <路径>）")
            return
        }
        val app = context.applicationContext
        val pending = goAsync()
        scope.launch {
            try {
                DebugLogger.log(DebugLevel.INFO, "STT", "自检开始：$wav")
                val text = Stt.recognizeWav(app, wav)
                when {
                    text == null -> DebugLogger.log(
                        DebugLevel.ERROR, "STT",
                        "自检失败：模型不可用，或该 WAV 不是 16kHz/单声道/16bit"
                    )
                    text.isBlank() -> DebugLogger.log(DebugLevel.ERROR, "STT", "自检完成但识别为空字")
                    else -> DebugLogger.log(
                        DebugLevel.INFO, "STT",
                        "自检成功：${text.length} 字 → ${text.take(60)}"
                    )
                }
            } catch (e: Throwable) {
                DebugLogger.log(DebugLevel.ERROR, "STT", "自检异常：${e.message}")
            } finally {
                pending.finish()
            }
        }
    }
}
