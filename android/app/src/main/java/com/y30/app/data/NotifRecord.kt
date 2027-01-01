package com.y30.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 一条"别人来找用户"的消息记录（来自通知监听）。
 *
 * 为什么落库而不是只记在内存里：用户问"刚才谁找我了"时，AI 要能翻历史；
 * 进程被杀、手机重启后记录也还在。这是"AI 知道有人来找用户"这一能力的持久底座。
 *
 * 边界（如实说明）：
 * - 只记录**通知栏里出现过**的消息，不读通知以外的任何数据（不碰微信/QQ 的聊天数据库）；
 * - 通知被划走或应用把消息折叠成摘要时，可能只拿到"3 条新消息"这类概括，此时 content 就是概括原文；
 * - 已在同一秒去重（[NotifDao.existsRecent]），避免微信同一消息的更新/重发被记两遍。
 */
@Entity(tableName = "notifications")
data class NotifRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    /** 来源应用包名，如 com.tencent.mm。 */
    val pkg: String = "",
    /** 来源应用显示名，如「微信」。 */
    val appLabel: String = "",
    /** 标题（通常是会话名 / 群名 / 联系人）。 */
    val title: String = "",
    /** 正文（消息内容；被折叠时是摘要）。 */
    val content: String = "",
    /** 细分类：im=聊天消息，other=其它通知。 */
    val kind: String = "other",
    /** 通知时间（系统给的 postTime，拿不到用收到时刻）。 */
    val postedAt: Long = System.currentTimeMillis(),
    /** 收到时刻。 */
    val receivedAt: Long = System.currentTimeMillis(),
    /** 是否已写入向量记忆（0=待写，1=已写；写入失败保持 0，下一轮重试）。 */
    val memorySynced: Int = 0
)
