package com.yoruprism.app.notify

object AppVisibility {

    @Volatile
    var appResumed: Boolean = false

    @Volatile
    var chatOnScreen: Boolean = false

    fun chatVisible(): Boolean = appResumed && chatOnScreen
}
