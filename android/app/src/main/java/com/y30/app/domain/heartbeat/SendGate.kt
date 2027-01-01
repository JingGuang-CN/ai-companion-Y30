package com.y30.app.domain.heartbeat

import java.util.concurrent.atomic.AtomicBoolean

/**
 * AI 出话的共享闸门：用户回复（ChatViewModel.respond）与主动消息（HeartbeatRunner.proactiveSend）
 * 现在分属"界面"和"常驻服务"两处，但仍同进程，用一个进程级闸门避免同一时刻两路同时找模型说话。
 *
 * 语义：**用户永远优先**。用户发消息时无条件占位；主动消息只在没人占位时才拿到闸门，
 * 否则放弃这一拍（下一拍再试），不打断用户正在等的那轮回复。
 */
object SendGate {
    private val busy = AtomicBoolean(false)

    /** 用户主动发送：无条件占位（用户操作优先，覆盖任何在途的主动消息）。 */
    fun acquireForUser() { busy.set(true) }

    /** 主动消息尝试占位：有人正在发/生成则返回 false，本次放弃。 */
    fun tryAcquireProactive(): Boolean = busy.compareAndSet(false, true)

    /** 释放闸门（两路都在各自 finally 里调用）。 */
    fun release() { busy.set(false) }
}