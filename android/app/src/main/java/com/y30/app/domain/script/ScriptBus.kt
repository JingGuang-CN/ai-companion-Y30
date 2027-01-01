package com.y30.app.domain.script

import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** 常驻脚本能订阅的三类事件。事件里只带界面/通知的可见信息，不带任何系统凭据。 */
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

/** 进程内事件总线。没有订阅者时事件直接丢弃（脚本引擎未启动不排队补发，避免陈旧事件）。 */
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
