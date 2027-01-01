package com.y30.app.data

import android.content.Context
import androidx.room.Entity
import androidx.room.PrimaryKey
import java.util.UUID

/**
 * 多对话：一条会话 = 一条独立的消息时间线。
 *
 * v12 起 id 是 **UUID 字符串**（例如 `db30f42f-7efe-46bc-a785-bad7c203dd71`），不再是自增数字：
 * 数字 id 会暴露对话数量、跨设备导出必然撞号，也容易和「列表第几个」混淆。
 * id = [ConversationPrefs.DEFAULT_ID] 的「主对话」是固定 UUID 常量，行为不变（不可删、只能清空），
 * 老版本 id=1 的主对话在升级时映射到它，历史消息一条不丢。
 * 心跳主动消息、电话通话写入的都是「当前会话」（见 ConversationPrefs）。
 */
@Entity(tableName = "conversations")
data class Conversation(
    @PrimaryKey val id: String = ConversationPrefs.newId(),
    val title: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis()
)

/** 抽屉列表项：会话本身 + 最后一条消息预览 + 消息数，后两项由 SQL 子查询给出。 */
data class ConversationSummary(
    val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val preview: String?,
    val messageCount: Int
)

/**
 * 当前正在看的会话（跨进程可读：常驻心跳服务与电话引擎也据此决定消息归属）。
 *
 * 同时承担 v12 的「数字 id → UUID」一次性迁移：
 * 老版本把 cid 拼进了四类 SharedPreferences 的键名（`p:<cid>`、`c<cid>.*`、`lines.c<cid>`），
 * 只改数据库不改这些键，升级后每个对话的情感档案、心跳额度、K/M 与审计会集体失联。
 * 迁移放在 [ensureMigrated]，由 [currentId] 和 [Y30Database.get] 双重触发，幂等。
 */
object ConversationPrefs {

    /** 主对话的固定 UUID。老版本数字 id=1 升级时映射到这里；不可删除，只能清空记录。 */
    const val DEFAULT_ID = "3f8a1c2e-5b47-4d90-a6e1-9c2b7d0f4a83"

    const val NEW_TITLE = "新对话"
    private const val FILE = "y30_conversations"
    private const val KEY_CURRENT = "current_id"
    private const val KEY_UUID_MIGRATED = "uuid_migrated_v12"

    /** 新建对话：随机 v4 UUID。 */
    fun newId(): String = UUID.randomUUID().toString()

    /**
     * 旧数字 id → 稳定 UUID。数据库迁移和 SP 键迁移共用这一份映射，
     * 保证「同一条老对话」在两张表里落到同一个 UUID 上（确定性，不存映射表也能重算）。
     */
    fun fromLegacy(old: Long): String =
        if (old == 1L) DEFAULT_ID
        else UUID.nameUUIDFromBytes("y30-conversation-$old".toByteArray(Charsets.UTF_8)).toString()

    /** 是否已经是 UUID 形态（含 '-' 即认为新格式；旧格式全是数字）。 */
    fun isUuid(value: String?): Boolean = !value.isNullOrBlank() && value.contains('-')

    fun currentId(context: Context): String {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (!sp.getBoolean(KEY_UUID_MIGRATED, false)) ensureMigrated(context)
        // 不能直接用 getString：老版本写的是 Long，跨进程 SP 缓存没刷新时
        // getString 会抛 ClassCastException（心跳服务和 UI 是两个进程）。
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

    /**
     * v11 → v12 的偏好层迁移，只跑一次。
     *
     * ① `current_id` 由 Long 改 String（旧值经 [fromLegacy] 映射）；
     * ② 四类按 cid 命名的键整体改名，值类型原样保留。
     * 用 commit 而非 apply：常驻心跳服务与 UI 进程可能几乎同时读到这份 SP，
     * 迁移没落盘就被另一进程读到会写出两套键。
     */
    fun ensureMigrated(context: Context) {
        val sp = context.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        if (sp.getBoolean(KEY_UUID_MIGRATED, false)) return
        synchronized(this) {
            if (sp.getBoolean(KEY_UUID_MIGRATED, false)) return
            // ① 先把 current_id 从 Long 转成 String 并落盘，之后所有读取路径都安全。
            val e = sp.edit()
            when (val cur = sp.all[KEY_CURRENT]) {
                is Long -> e.putString(KEY_CURRENT, fromLegacy(cur))
                is String -> if (cur.isNotBlank() && !isUuid(cur)) {
                    e.putString(KEY_CURRENT, fromLegacy(cur.toLongOrNull() ?: 1L))
                }
            }
            e.commit()

            // ② 再迁其它四个 SP 文件。migrateKeys 只认纯数字旧键，本身幂等，
            //    所以中途被杀后重跑不会重复搬、也不会覆盖已迁移过的键。
            migrateKeys(context, "y30_conversation_profiles") { key ->
                Regex("^p:(\\d+)$").matchEntire(key)?.let { "p:" + fromLegacy(it.groupValues[1].toLong()) }
            }
            val perCid = Regex("^c(\\d+)\\.(.+)$")
            val rewritePerCid: (String) -> String? = { key ->
                perCid.matchEntire(key)?.let { "c" + fromLegacy(it.groupValues[1].toLong()) + "." + it.groupValues[2] }
            }
            migrateKeys(context, "y30_heartbeat", rewritePerCid)
            migrateKeys(context, "y30_daily_quota", rewritePerCid)
            migrateKeys(context, "y30_hb_audit") { key ->
                Regex("^lines\\.c(\\d+)$").matchEntire(key)?.let {
                    "lines.c" + fromLegacy(it.groupValues[1].toLong())
                }
            }

            // ③ 全部搬完才写完成标记；任何一步被打断，下次启动会从头重跑（幂等）。
            sp.edit().putBoolean(KEY_UUID_MIGRATED, true).commit()
        }
    }

    /** 把某个 SP 文件里所有旧键改名，值按原类型写回。 */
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
