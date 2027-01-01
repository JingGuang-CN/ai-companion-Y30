package com.y30.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

// 多对话：每张「会话」各有一条独立时间线，按 id 升序即该会话内的先后。
@Entity(tableName = "messages")
data class Message(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val role: String,                 // "user" | "assistant"
    val text: String = "",            // 纯文本内容
    val imagePath: String? = null,    // 兼容字段：首图路径（旧版单图消息 / 预览 / 外部读库兜底）
    /**
     * 本条消息携带的全部图片（[ImageRefs.encode] 后的 JSON 数组）。
     *
     * v13 起一条消息可以有多张图，且图片简介不再占用 [text]：
     * 用户自己打的字留在 text 里，每张图的编号/路径/速览/复查结论放在这里。
     * 旧版单图消息在 12→13 迁移时被补成一条记录，故正常情况下
     * [imagePath] 非空时这里也非空；两者都读是为了兼容外部改过的库。
     */
    val imageRefs: String? = null,
    val audioPath: String? = null,    // 语音消息(AI单方输出)的本地 wav 路径
    /**
     * 模型本轮的思考过程（DeepSeek 等返回的 reasoning_content）。
     *
     * 为什么要落库：以前 ApiClient 解析出 thought 后只在内存里过一遍、随即丢弃，
     * 于是聊天界面无法像网页端那样提供「展开思考」——重新进入会话时思考内容早已蒸发。
     * 落库后即可在气泡上方做可折叠的思考框。
     */
    val thought: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    /**
     * 所属会话（v12 起为 UUID 字符串）。默认值是固定 UUID 的「主对话」，
     * 保证心跳主动消息、通话、历史导入这些不显式指定的写入也有明确归属。
     * 不再声明 @ColumnInfo(defaultValue)：Kotlin 默认值由 Room 的 INSERT 一并写入，
     * 这样 v12 迁移重建 messages 表时列定义与实体严格一致，TableInfo 校验才不会失败。
     */
    val conversationId: String = ConversationPrefs.DEFAULT_ID
) {
    val isUser: Boolean get() = role == "user"
    val isImage: Boolean get() = !imagePath.isNullOrBlank()
    val isAudio: Boolean get() = !audioPath.isNullOrBlank()
    val hasThought: Boolean get() = !thought.isNullOrBlank()
}
