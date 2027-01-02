package com.yoruprism.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "notifications")
data class NotifRecord(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val pkg: String = "",
    val appLabel: String = "",
    val title: String = "",
    val content: String = "",
    val kind: String = "other",
    val postedAt: Long = System.currentTimeMillis(),
    val receivedAt: Long = System.currentTimeMillis(),
    val memorySynced: Int = 0
)
