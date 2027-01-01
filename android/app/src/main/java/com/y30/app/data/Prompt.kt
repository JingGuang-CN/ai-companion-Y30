package com.y30.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * 用户自撰的提示词模板。
 * 可在「提示词」页增删改，聊天输入框旁的提示词入口可一键选用并发送给 AI。
 */
@Entity(tableName = "prompts")
data class Prompt(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String = "",
    val content: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)