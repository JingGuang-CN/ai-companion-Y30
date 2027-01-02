package com.yoruprism.app.ui.components

enum class DebugLevel { INFO, WARN, ERROR }

object DebugLogger {
    fun log(level: DebugLevel, tag: String, message: String) = Unit
}
