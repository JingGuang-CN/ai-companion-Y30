package com.yoruprism.app.domain.script

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

data class ScriptEvent(
    val kind: String,
    val pkg: String = "",
    val title: String = "",
    val text: String = "",
    val at: Long = System.currentTimeMillis()
) {
    companion object {
        const val NOTIFICATION = "notification"
        const val SCREEN = "screen"
        const val TICK = "tick"
    }
}

object ScriptBus {
    private val _events = MutableSharedFlow<ScriptEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val events: SharedFlow<ScriptEvent> = _events.asSharedFlow()

    fun emit(event: ScriptEvent) {
        _events.tryEmit(event)
    }
}
