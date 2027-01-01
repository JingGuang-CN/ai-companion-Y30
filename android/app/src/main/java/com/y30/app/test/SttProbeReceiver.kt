package com.y30.app.test

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.y30.app.stt.Stt
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * 语音识别自检探针（仅测试用）。
 *
 * 通过 `adb shell am broadcast -n com.y30.app/.test.SttProbeReceiver -a com.y30.app.STT_PROBE --es wav <路径>`
 * 触发：把指定 WAV（16kHz/单声道/16bit）直接喂进与麦克风路径**完全相同**的识别器，
 * 把识别结果打进「日志管理」。
 *
 * 用途：不便说话时（例如远程 adb 调试）也能证明"模型 + 配置能不能出字"，
 * 从而把故障范围收敛到"采集侧"或"识别侧"其中之一，而不是靠猜。
 */
class SttProbeReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.y30.app.STT_PROBE"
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
