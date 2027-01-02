package com.yoruprism.app.domain.heartbeat

import java.util.concurrent.atomic.AtomicBoolean

object SendGate {
    private val busy = AtomicBoolean(false)

    fun acquireForUser() { busy.set(true) }

    fun tryAcquireProactive(): Boolean = busy.compareAndSet(false, true)

    fun release() { busy.set(false) }
}
