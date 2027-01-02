package com.yoruprism.vmem.data

import androidx.room.Entity
import androidx.room.PrimaryKey

object MemoryState {
    const val ACTIVE = 0
    const val DORMANT = 1
    const val OVER = 2
}

object MemoryType {
    const val FACT = 0
    const val PREF = 1
    const val EVENT = 2
}

object MemorySource {
    const val CHAT = 0
    const val NOTIF = 1
    const val PHONE = 2
    const val SEED = 3
    const val MANUAL = 4
}

@Entity(tableName = "memories")
data class MemoryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val content: String,
    val type: Int,              // MemoryType
    var imp: Float,
    val vec: ByteArray? = null,
    var state: Int,             // MemoryState
    var kp: Float,
    val source: Int = MemorySource.CHAT,
    var hitCount: Int = 0,
    val createdAt: Long = 0,
    var touchedAt: Long = 0
) {
    @Transient
    @androidx.room.Ignore
    var vecF: FloatArray? = null
}
