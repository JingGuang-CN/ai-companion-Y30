package com.y30.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * AI 调用外部工具 / 执行命令的审查记录。
 * 含调用时间、工具名、输入参数与返回结果；在界面中可展开查看详情。
 */
@Entity(tableName = "tool_calls")
data class ToolRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val toolName: String = "",
    val time: Long = System.currentTimeMillis(),
    val input: String = "",
    val output: String = ""
)