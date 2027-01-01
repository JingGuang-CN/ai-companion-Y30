package com.y30.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * AI 自动生成的日记记录。内容只读为主，但允许在详情页编辑并自动保存。
 * @param tags 空格分隔的标签，用于搜索筛选
 */
@Entity(tableName = "diaries")
data class Diary(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val title: String = "",
    val content: String = "",
    val tags: String = "",
    val createdAt: Long = System.currentTimeMillis()
)