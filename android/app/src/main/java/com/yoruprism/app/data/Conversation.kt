package com.yoruprism.app.data

import android.content.Context
import androidx.room.Entity
import androidx.room.PrimaryKey
import java.util.UUID

@Entity(tableName = "conversations")
data class Conversation(
    @PrimaryKey val id: String = ConversationPrefs.newId(),
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

data class ConversationSummary(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val preview: String?,
    val messageCount: Int
)

object ConversationPrefs {

    const val DEFAULT_ID = "3f8a1c2e-5b47-4d90-a6e1-9c2b7d0f4a83"

    const val NEW_TITLE = "新对话"
    private const val FILE = "yoruprism_conversations"
    private const val KEY_CURRENT = "current_id"
    private const val KEY_UUID_MIGRATED = "uuid_migrated_v12"

    fun newId(): String = UUID.randomUUID().toString()

    fun fromLegacy(old: Long): String =
        if (old == 1L) DEFAULT_ID
        else UUID.nameUUIDFromBytes("yoruprism-conversation-$old".toByteArray(Charsets.UTF_8)).toString()

    fun isUuid(value: String?): Boolean = !value.isNullOrBlank() && value.contains('-')

    fun currentId(context: Context): String {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (!sp.getBoolean(KEY_UUID_MIGRATED, false)) ensureMigrated(context)
        return when (val v = sp.all[KEY_CURRENT]) {
            is String -> v.takeIf { it.isNotBlank() } ?: DEFAULT_ID
            is Long -> fromLegacy(v).also { setCurrentId(context, it) }
            else -> DEFAULT_ID
        }
    }

    fun setCurrentId(context: Context, id: String) {
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
            .edit().putString(KEY_CURRENT, id).apply()
    }

    fun ensureMigrated(context: Context) {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_UUID_MIGRATED, false)) return
        synchronized(this) {
            if (sp.getBoolean(KEY_UUID_MIGRATED, false)) return
            val e = sp.edit()
            when (val cur = sp.all[KEY_CURRENT]) {
                is Long -> e.putString(KEY_CURRENT, fromLegacy(cur))
                is String -> if (cur.isNotBlank() && !isUuid(cur)) {
                    e.putString(KEY_CURRENT, fromLegacy(cur.toLongOrNull() ?: 1L))
                }
            }
            e.commit()

            migrateKeys(context, "yoruprism_conversation_profiles") { key ->
                Regex("^p:(\\d+)$").matchEntire(key)?.let { "p:" + fromLegacy(it.groupValues[1].toLong()) }
            }
            val perCid = Regex("^c(\\d+)\\.(.+)$")
            val rewritePerCid: (String) -> String? = { key ->
                perCid.matchEntire(key)?.let { "c" + fromLegacy(it.groupValues[1].toLong()) + "." + it.groupValues[2] }
            }
            migrateKeys(context, "yoruprism_heartbeat", rewritePerCid)
            migrateKeys(context, "yoruprism_daily_quota", rewritePerCid)
            migrateKeys(context, "yoruprism_hb_audit") { key ->
                Regex("^lines\\.c(\\d+)$").matchEntire(key)?.let {
                    "lines.c" + fromLegacy(it.groupValues[1].toLong())
                }
            }

            sp.edit().putBoolean(KEY_UUID_MIGRATED, true).commit()
        }
    }

    private fun migrateKeys(context: Context, file: String, transform: (String) -> String?) {
        val sp = context.getSharedPreferences(file, Context.MODE_PRIVATE)
        val snapshot = HashMap(sp.all)
        val e = sp.edit()
        var changed = false
        for ((key, value) in snapshot) {
            val next = transform(key) ?: continue
            if (next == key) continue
            e.remove(key)
            when (value) {
                is String -> e.putString(next, value)
                is Boolean -> e.putBoolean(next, value)
                is Long -> e.putLong(next, value)
                is Int -> e.putInt(next, value)
                is Float -> e.putFloat(next, value)
                is Set<*> -> @Suppress("UNCHECKED_CAST") e.putStringSet(next, value as Set<String>)
            }
            changed = true
        }
        if (changed) e.commit()
    }
}
