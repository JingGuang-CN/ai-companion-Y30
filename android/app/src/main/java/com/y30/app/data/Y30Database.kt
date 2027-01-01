package com.y30.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.y30.app.domain.character.CharacterAccessEntity
import com.y30.app.domain.character.CharacterDao
import com.y30.app.domain.character.CharacterSnapshotEntity

@Database(
    entities = [
        Message::class,
        Conversation::class,
        Diary::class,
        ToolRecord::class,
        Prompt::class,
        CharacterSnapshotEntity::class,
        CharacterAccessEntity::class,
        NotifRecord::class,
        ScriptEntity::class,
        ScriptLogEntity::class,
        ScriptStateEntity::class
    ],
    version = 13,
    exportSchema = false
)
abstract class Y30Database : RoomDatabase() {

    abstract fun messageDao(): MessageDao
    abstract fun conversationDao(): ConversationDao
    abstract fun diaryDao(): DiaryDao
    abstract fun toolCallDao(): ToolCallDao
    abstract fun promptDao(): PromptDao
    abstract fun characterDao(): CharacterDao
    abstract fun notifDao(): NotifDao
    abstract fun scriptDao(): ScriptDao

    companion object {
        @Volatile
        private var instance: Y30Database? = null

        // v3 → v4：messages 表增加语音消息列 audioPath（AI 单方语音消息）。显式迁移以保留对话历史，
        // 不能只靠 fallbackToDestructiveMigration（否则升级会清空用户聊天）。
        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN audioPath TEXT")
            }
        }

        // v4 → v5：新增角色黑盒状态两张表（character_snapshots 全量快照 / character_access 访问审计）。
        private val MIGRATION_4_5 = object : Migration(4, 5) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `character_snapshots` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`values` TEXT NOT NULL, " +
                        "`reason` TEXT NOT NULL, " +
                        "`label` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `character_access` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`detail` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL)"
                )
            }
        }

        // v5 → v6：新增 notifications 表（"谁来找我了"：通知监听捕获的他人消息）。
        // 显式建表不破坏已有聊天/日记/记忆，升级后旧数据全在。
        //
        // ⚠ 这里**不能**多加索引：Room 打开库时会拿 TableInfo（含索引集合）与实体定义逐字段比对，
        // 实体上没声明 @Index，迁移里多建了索引就会报
        // "Migration didn't properly handle: notifications(...)"，整个库连不上。
        // 需要索引就必须同时给实体加 @Index（两边严格一致）。
        private val MIGRATION_5_6 = object : Migration(5, 6) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `notifications` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`pkg` TEXT NOT NULL, " +
                        "`appLabel` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`content` TEXT NOT NULL, " +
                        "`kind` TEXT NOT NULL, " +
                        "`postedAt` INTEGER NOT NULL, " +
                        "`receivedAt` INTEGER NOT NULL, " +
                        "`memorySynced` INTEGER NOT NULL)"
                )
            }
        }

        // v6 → v7：修复迁移疤痕。
        // 0.2.55 的 MIGRATION_5_6 多建了 3 个实体未声明的索引，导致 Room 结构校验失败
        // （"Migration didn't properly handle: notifications(...)"），凡是装过 0.2.55 的设备
        // 都卡在这个坏结构上。这一步把多余索引删掉，让表结构与实体重新一致；
        // 对没装过 0.2.55 的设备是空操作（DROP INDEX IF EXISTS）。
        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_notifications_postedAt`")
                db.execSQL("DROP INDEX IF EXISTS `index_notifications_pkg`")
                db.execSQL("DROP INDEX IF EXISTS `index_notifications_memorySynced`")
            }
        }

        // v7 → v8：messages 表新增 thought 列（存模型思考过程，供聊天页「展开思考」）。
        // 老用户的聊天记录必须保留，所以走真正的 ALTER 而不是破坏性重建。
        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `thought` TEXT")
            }
        }

        // v8 → v9：多对话。
        // ① messages 加列并给 DEFAULT 1：老聊天记录一条不动，全部归入 id=1 的「主对话」；
        //    实体上写了 @ColumnInfo(defaultValue="1")，两边必须一致，否则 Room 的 TableInfo
        //    校验会报 "Migration didn't properly handle: messages(...)"。
        // ② 新建 conversations 表并插入主对话。索引一律不建（见 MIGRATION_5_6 的教训）。
        private val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `conversationId` INTEGER NOT NULL DEFAULT 1")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversations` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL)"
                )
                insertDefaultConversation(db, legacy = true)
            }
        }

        /**
         * 主对话兜底。v8→v9 建的还是 INTEGER 主键，必须插数字 1；
         * v12 起表是 TEXT 主键，插固定 UUID。两者不能混，否则 SQLite 报 datatype mismatch。
         */
        private fun insertDefaultConversation(db: SupportSQLiteDatabase, legacy: Boolean = false) {
            val now = System.currentTimeMillis()
            val id = if (legacy) "1" else "'${ConversationPrefs.DEFAULT_ID}'"
            db.execSQL(
                "INSERT OR IGNORE INTO `conversations` (`id`,`title`,`createdAt`,`updatedAt`) " +
                    "VALUES ($id, '主对话', $now, $now)"
            )
        }

        // v9 → v10：AI 自写脚本的持久化。只新建三张表，messages / conversations 一行都不动。
        // 索引一律不建（见 MIGRATION_5_6 的教训：实体没声明 @Index，迁移多建索引会让
        // Room 的 TableInfo 校验失败，整个库连不上）。
        private val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `scripts` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`name` TEXT NOT NULL, " +
                        "`code` TEXT NOT NULL, " +
                        "`enabled` INTEGER NOT NULL, " +
                        "`allowPackages` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "`updatedAt` INTEGER NOT NULL, " +
                        "`lastRunAt` INTEGER NOT NULL, " +
                        "`lastError` TEXT, " +
                        "`runCount` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `script_logs` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`scriptId` INTEGER NOT NULL, " +
                        "`at` INTEGER NOT NULL, " +
                        "`level` TEXT NOT NULL, " +
                        "`message` TEXT NOT NULL)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `script_state` (" +
                        "`key` TEXT NOT NULL, " +
                        "`value` TEXT NOT NULL, " +
                        "PRIMARY KEY(`key`))"
                )
            }
        }

        // v10 → v11：脚本触发上限与「已触发」标记。
        // 旧行一律给 0（不限），保证升级不会把用户已有的周期性脚本突然变成一次性。
        // 两列都声明 NOT NULL DEFAULT，且 defaultValue 与实体上的 @ColumnInfo 严格一致，
        // 否则 Room 的 TableInfo 校验会报 "Migration didn't properly handle: scripts(...)"。
        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `scripts` ADD COLUMN `maxRuns` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `scripts` ADD COLUMN `fired` INTEGER NOT NULL DEFAULT 0")
            }
        }

        // v11 → v12：对话 ID 从自增数字改成 UUID 字符串。
        //
        // 为什么必须重建 messages：SQLite 不支持把列从 INTEGER 改成 TEXT，
        // 而 `conversationId` 是逻辑外键，只改 conversations 会让所有历史消息失去归属。
        // 临时表 `_cid_map` 保存「旧数字 → 新 UUID」，用一条 INSERT...SELECT 完成换算，
        // 映射不到（孤儿消息）的统一落到固定 UUID 的主对话，绝不丢消息。
        // [ConversationPrefs.fromLegacy] 是确定性函数，数据库与 SharedPreferences
        // 各自迁移也能得到完全一致的 UUID。迁移结束立刻删掉临时表，不留额外 schema。
        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversations_new` (" +
                        "`id` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE TABLE `_cid_map` (`old` INTEGER PRIMARY KEY, `uuid` TEXT NOT NULL)")

                // 记住当前最大消息 id：DROP 旧表会删掉 sqlite_sequence 里 messages 那行，
                // 而低版本 SQLite 的 RENAME 不会把 messages_new 的计数搬回来，
                // 新消息就可能复用旧 id 触发 UNIQUE 冲突。迁移末尾显式回填。
                val maxMessageId = db.query("SELECT COALESCE(MAX(`id`), 0) FROM `messages`").use { c ->
                    if (c.moveToFirst()) c.getLong(0) else 0L
                }

                val rows = ArrayList<Array<Any>>()
                db.query("SELECT `id`,`title`,`createdAt`,`updatedAt` FROM `conversations`").use { c ->
                    while (c.moveToNext()) {
                        rows.add(arrayOf(c.getLong(0), c.getString(1), c.getLong(2), c.getLong(3)))
                    }
                }
                var hasMain = false
                rows.forEach { r ->
                    val old = r[0] as Long
                    if (old == 1L) hasMain = true
                    val uuid = ConversationPrefs.fromLegacy(old)
                    db.execSQL(
                        "INSERT OR REPLACE INTO `conversations_new` (`id`,`title`,`createdAt`,`updatedAt`) VALUES (?,?,?,?)",
                        arrayOf<Any>(uuid, r[1], r[2], r[3])
                    )
                    db.execSQL(
                        "INSERT OR REPLACE INTO `_cid_map` (`old`,`uuid`) VALUES (?,?)",
                        arrayOf<Any>(old, uuid)
                    )
                }
                if (!hasMain) {
                    val now = System.currentTimeMillis()
                    db.execSQL(
                        "INSERT OR IGNORE INTO `conversations_new` (`id`,`title`,`createdAt`,`updatedAt`) VALUES (?,?,?,?)",
                        arrayOf<Any>(ConversationPrefs.DEFAULT_ID, "主对话", now, now)
                    )
                }

                // 列定义必须与 Message 实体逐字对应（含 NOT NULL / 无默认值），
                // 否则 Room 的 TableInfo 校验会报 "Migration didn't properly handle: messages"。
                db.execSQL(
                    "CREATE TABLE `messages_new` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`role` TEXT NOT NULL, `text` TEXT NOT NULL, " +
                        "`imagePath` TEXT, `audioPath` TEXT, `thought` TEXT, " +
                        "`createdAt` INTEGER NOT NULL, `conversationId` TEXT NOT NULL)"
                )
                db.execSQL(
                    "INSERT INTO `messages_new` " +
                        "(`id`,`role`,`text`,`imagePath`,`audioPath`,`thought`,`createdAt`,`conversationId`) " +
                        "SELECT m.`id`, m.`role`, m.`text`, m.`imagePath`, m.`audioPath`, m.`thought`, m.`createdAt`, " +
                        "COALESCE((SELECT x.`uuid` FROM `_cid_map` x WHERE x.`old` = m.`conversationId`), ?) " +
                        "FROM `messages` m",
                    arrayOf<Any>(ConversationPrefs.DEFAULT_ID)
                )
                db.execSQL("DROP TABLE `messages`")
                db.execSQL("ALTER TABLE `messages_new` RENAME TO `messages`")
                db.execSQL("DROP TABLE `conversations`")
                db.execSQL("ALTER TABLE `conversations_new` RENAME TO `conversations`")

                // 恢复 AUTOINCREMENT 计数；两行都是幂等的，高低版本 SQLite 都安全。
                db.execSQL(
                    "INSERT INTO `sqlite_sequence` (`name`,`seq`) SELECT 'messages', ? " +
                        "WHERE NOT EXISTS (SELECT 1 FROM `sqlite_sequence` WHERE `name` = 'messages')",
                    arrayOf<Any>(maxMessageId)
                )
                db.execSQL(
                    "UPDATE `sqlite_sequence` SET `seq` = MAX(`seq`, ?) WHERE `name` = 'messages'",
                    arrayOf<Any>(maxMessageId)
                )
                db.execSQL("DROP TABLE `_cid_map`")
            }
        }

        // v12 → v13：一条消息可以带多张图 + 用户文字，图片改成带编号的结构化记录。
        //
        // 只加一列即可，不需要重建表：`imageRefs` 是可空 TEXT，ADD COLUMN 无默认值，
        // 与 Room 生成的实体列定义一致（TableInfo 校验比对列名/类型/notNull/defaultValue，不比对顺序）。
        //
        // 顺带把历史单图消息补齐：老实现把「[用户发来一张图片，画面内容：xxx]」写进了 text，
        // 所以那些消息既没有编号、界面也不敢显示文字。这里按 conversationId + id 的时序
        // 给每个对话单独发号，把简介抽进 caption、清空 text，旧图从此也能被 inspect_image 复查。
        private val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `imageRefs` TEXT")

                val rows = ArrayList<Array<Any>>()
                db.query(
                    "SELECT `id`,`conversationId`,`imagePath`,`text` FROM `messages` " +
                        "WHERE `imagePath` IS NOT NULL AND `imagePath` <> '' " +
                        "ORDER BY `conversationId`, `id`"
                ).use { c ->
                    while (c.moveToNext()) {
                        rows.add(
                            arrayOf(
                                c.getLong(0),
                                c.getString(1) ?: "",
                                c.getString(2) ?: "",
                                c.getString(3) ?: ""
                            )
                        )
                    }
                }
                val seq = HashMap<String, Int>()
                rows.forEach { r ->
                    val cid = r[1] as String
                    val no = (seq[cid] ?: 0) + 1
                    seq[cid] = no
                    val ref = ImageRef(
                        no = no,
                        path = r[2] as String,
                        caption = ImageRefs.legacyCaption(r[3] as String)
                    )
                    db.execSQL(
                        "UPDATE `messages` SET `imageRefs` = ?, `text` = '' WHERE `id` = ?",
                        arrayOf<Any>(ImageRefs.encode(listOf(ref)), r[0] as Long)
                    )
                }
            }
        }

        // 全新安装不走迁移，也要有主对话；onOpen 再兜一次底，防止异常升级后表在而记录不在。
        private val DEFAULT_CONVERSATION_CALLBACK = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) = insertDefaultConversation(db)
            override fun onOpen(db: SupportSQLiteDatabase) = insertDefaultConversation(db)
        }

        fun get(context: Context): Y30Database =
            instance ?: synchronized(this) {
                instance ?: run {
                    // 偏好层迁移必须先于任何按 cid 读取的调用：
                    // 四类 SP 键（档案 / 心跳 / 额度 / 审计）里的数字要换成同一个 UUID。
                    ConversationPrefs.ensureMigrated(context.applicationContext)
                    Room.databaseBuilder(
                        context.applicationContext,
                        Y30Database::class.java,
                        "y30.db"
                    )
                        .addMigrations(
                            MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                            MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                            MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
                            MIGRATION_12_13
                        )
                        .addCallback(DEFAULT_CONVERSATION_CALLBACK)
                        // 尚未对外发布，其余 schema 变化仍走破坏性迁移兜底
                        .fallbackToDestructiveMigration()
                        .build()
                        .also { instance = it }
                }
            }
    }
}