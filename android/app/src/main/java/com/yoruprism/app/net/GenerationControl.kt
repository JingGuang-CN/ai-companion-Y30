package com.yoruprism.app.net

import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

class GenerationHandle {

    private val lock = ReentrantLock()
    private val resumed = lock.newCondition()

    @Volatile private var cancelled = false

    @Volatile private var paused = false

    private var conn: HttpURLConnection? = null

    val isCancelled: Boolean get() = cancelled

    val isPaused: Boolean get() = paused

    fun reset() {
        lock.withLock {
            cancelled = false
            paused = false
            conn = null
            resumed.signalAll()
        }
    }

    fun bind(connection: HttpURLConnection?) {
        val alreadyCancelled = lock.withLock {
            conn = connection
            cancelled
        }
        if (alreadyCancelled) runCatching { connection?.disconnect() }
    }

    fun unbind() {
        lock.withLock { conn = null }
    }

    fun cancel() {
        val toClose = lock.withLock {
            cancelled = true
            paused = false
            resumed.signalAll()
            conn
        }
        runCatching { toClose?.disconnect() }
    }

    fun pause() {
        if (cancelled) return
        lock.withLock { paused = true }
    }

    fun resume() {
        lock.withLock {
            paused = false
            resumed.signalAll()
        }
    }

    fun awaitResume() {
        if (!paused && !cancelled) return
        lock.withLock {
            while (paused && !cancelled) {
                try {
                    resumed.await(200, TimeUnit.MILLISECONDS)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return
                }
            }
        }
    }
}
