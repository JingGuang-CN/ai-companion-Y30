package com.y30.app.data

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

/**
 * 「打开某个对话」的请求通道（通知 → UI）。
 *
 * 为什么需要它：P3 起心跳可以给**任意**对话发主动消息，通知自然也要能点进对应的那条时间线。
 * 但 `current_id` 只写在 SharedPreferences 里，界面读的是 ViewModel 的 StateFlow——
 * MainActivity 直接改 SP 是不会刷新界面的（用户会看到"点了通知却还在原来的对话"）。
 *
 * 于是分两层：MainActivity 只负责把 intent 里的 UUID 丢进来，ChatViewModel 负责真正切换
 * （走 `selectConversation`，那条路径才会做数值结算 / 换 API 配置）。
 *
 * `pending` 是为了冷启动：点通知启动进程时，Activity 先于 ViewModel 创建，
 * 此刻 SharedFlow 还没有订阅者，所以留一份待处理值让 ViewModel 初始化时自己取。
 * v12 起 cid 是 UUID 字符串，空串表示「没有待处理请求」（旧版用 0L）。
 */
object ConversationRouter {

    @Volatile
    private var pending: String = ""

    private val _requests = MutableSharedFlow<String>(extraBufferCapacity = 4)

    /** 订阅方（ChatViewModel）用。 */
    val requests: SharedFlow<String> = _requests

    fun requestOpen(cid: String) {
        if (cid.isBlank()) return
        pending = cid
        _requests.tryEmit(cid)
    }

    /** 取出并清空待打开的对话；返回空串 = 没有。 */
    fun consumePending(): String {
        val v = pending
        pending = ""
        return v
    }
}
