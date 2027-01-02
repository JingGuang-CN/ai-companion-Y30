package com.yoruprism.app.data

import androidx.room.Entity
import androidx.room.PrimaryKey

@Entity(tableName = "messages")
data class Message(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val role: String,                 // "user" | "assistant"
    val text: String = "",
    val imagePath: String? = null,
    val imageRefs: String? = null,
    val audioPath: String? = null,
    val thought: String? = null,
    val createdAt: Long = System.currentTimeMillis(),
    val conversationId: String = ConversationPrefs.DEFAULT_ID
) {
    val isUser: Boolean get() = role == "user"
    val isImage: Boolean get() = !imagePath.isNullOrBlank()
    val isAudio: Boolean get() = !audioPath.isNullOrBlank()
    val hasThought: Boolean get() = !thought.isNullOrBlank()
}
