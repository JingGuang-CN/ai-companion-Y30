package com.yoruprism.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "scripts")
data class ScriptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val code: String,
    val enabled: Boolean = false,
    val allowPackages: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastRunAt: Long = 0L,
    val lastError: String? = null,
    val runCount: Long = 0L,
    @ColumnInfo(defaultValue = "0") val maxRuns: Int = 0,
    @ColumnInfo(defaultValue = "0") val fired: Boolean = false
)

@Entity(tableName = "script_logs")
data class ScriptLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val scriptId: Long,
    val at: Long = System.currentTimeMillis(),
    val level: String = "INFO",
    val message: String
)

@Entity(tableName = "script_state")
data class ScriptStateEntity(
    @PrimaryKey val key: String,
    val value: String
)
