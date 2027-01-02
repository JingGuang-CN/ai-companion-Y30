package com.yoruprism.app.notify

import android.content.Context

object NotifCapturePrefs {
    fun enabled(context: Context, cid: String): Boolean = false
    fun proactive(context: Context, cid: String): Boolean = false
}
