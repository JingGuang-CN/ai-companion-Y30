package com.yoruprism.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "tool_calls")
data class ToolRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val toolName: String = "",
    val time: Long = System.currentTimeMillis(),
    val input: String = "",
    val output: String = ""
)
