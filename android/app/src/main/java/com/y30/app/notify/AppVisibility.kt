package com.y30.app.notify

/**
 * 前后台可见性探针：通知层据此判断"用户此刻是不是正看着聊天页"。
 *
 * 对齐微信 / QQ 的通知原理：你正在看这个会话 → 消息已在眼前，不再弹通知；
 * 你退到后台、锁屏、或切到其它页面 → 消息弹通知提醒。
 *
 * 两个状态各自由一处维护，互不干扰：
 * - [appResumed]：应用是否在前台（由 MainActivity 的 onResume / onPause 维护）。
 * - [chatOnScreen]：聊天页是否在屏幕上（由 ChatScreen 进入 / 离开组合维护）。
 *
 * 只有两者同时为真，才算"用户已经看到了这条消息"。进程被杀后这两个值随进程重置为 false，
 * 于是"心跳在后台生成的消息"一定会走通知，不会被误判成"用户正在看"。
 */
object AppVisibility {

    /** 应用是否处于前台（有 Activity 处于 RESUMED）。 */
    @Volatile
    var appResumed: Boolean = false

    /** 聊天页是否正在屏幕上显示。 */
    @Volatile
    var chatOnScreen: Boolean = false

    /** 用户是否正看着聊天页（应用在前台且停在聊天页）。此时消息已入眼，无需再通知。 */
    fun chatVisible(): Boolean = appResumed && chatOnScreen
}