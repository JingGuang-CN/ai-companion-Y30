package com.y30.app.net

import java.net.HttpURLConnection
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock

/**
 * 一次 AI 生成的运行控制柄：**停止 = 连接级中断，暂停 = 轮次门闩**。
 *
 * 为什么必须有它：kotlin 的 `Job.cancel()` 是协作式取消，只能打断挂起点；
 * 而本项目用的是 `HttpURLConnection` + 阻塞式 `BufferedReader.readLine()`，
 * 线程卡在 socket 读上，协程取消信号根本进不去 —— 这就是旧版「按了停止，AI 还在继续」
 * 的技术根因。这里把当前活动的连接登记进来，[cancel] 时直接 `disconnect()`，
 * 让 readLine() 立刻抛异常/返回，取消才真正落地。
 *
 * 暂停语义：服务端生成无法冻结，所以采用「持续排空 socket、但冻结解析与工具执行」的方式：
 * SSE 行在暂停期间被缓冲，恢复后按原顺序回放（见 ApiClient.readStream），
 * 工具轮次则在边界处通过 [awaitResume] 阻塞等待。这样既不会因长时间不读触发
 * socket 静默超时，也不会丢字或让工具在暂停期间偷偷执行。
 *
 * 每个 handle 只服务一轮生成，用完即弃；复用前调 [reset]。
 */
class GenerationHandle {

    private val lock = ReentrantLock()
    private val resumed = lock.newCondition()

    @Volatile private var cancelled = false

    @Volatile private var paused = false

    /** 当前正在读的那条连接；由网络层在 connect 后登记、finally 里注销。 */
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

    /** 登记连接。若用户在本连接建立前就已点了停止，立刻断开，避免「停了又发一次」。 */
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
            resumed.signalAll()       // 唤醒卡在暂停门闩上的线程，让它尽快退出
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

    /**
     * 阻塞等待恢复（只在轮次边界调用，不在 SSE 逐行循环里调用）。
     * 每 200ms 醒一次复查取消，保证「暂停中点停止」也能立即退出。
     */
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
