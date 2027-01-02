package com.yoruprism.app.domain.script

import android.content.Context
import android.os.PowerManager
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger

object KeepAwake {
    private const val MAX_MS = 6L * 60 * 60 * 1000

    private var lock: PowerManager.WakeLock? = null
    private var refs = 0
    private var since = 0L

    @Synchronized
    fun acquire(context: Context) {
        if (refs == 0) {
            val app = context.applicationContext
            val pm = app.getSystemService(Context.POWER_SERVICE) as? PowerManager
            lock = runCatching {
                @Suppress("DEPRECATION")
                pm?.newWakeLock(
                    PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ON_AFTER_RELEASE,
                    "YoruPrism:script"
                )?.apply {
                    setReferenceCounted(false)
                    acquire(MAX_MS)
                }
            }.getOrNull()
            since = System.currentTimeMillis()
            DebugLogger.log(DebugLevel.INFO, "SCRIPT", "脚本请求保持屏幕常亮（最长 6 小时）")
        }
        refs++
    }

    @Synchronized
    fun release() {
        if (refs <= 0) return
        refs--
        if (refs == 0) doRelease()
    }

    @Synchronized
    fun releaseAll() {
        refs = 0
        doRelease()
    }

    @Synchronized
    fun expireIfNeeded() {
        if (refs > 0 && System.currentTimeMillis() - since > MAX_MS) {
            DebugLogger.log(DebugLevel.WARN, "SCRIPT", "唤醒锁超过 6 小时，自动释放")
            refs = 0
            doRelease()
        }
    }

    private fun doRelease() {
        runCatching { if (lock?.isHeld == true) lock?.release() }
        lock = null
        since = 0L
    }
}
