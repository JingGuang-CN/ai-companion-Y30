package com.yoruprism.app.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.yoruprism.app.domain.character.CharacterAccessEntity
import com.yoruprism.app.domain.character.CharacterDao
import com.yoruprism.app.domain.character.CharacterSnapshotEntity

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
abstract class YoruPrismDatabase : RoomDatabase() {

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
        private var instance: YoruPrismDatabase? = null

        private val MIGRATION_3_4 = object : Migration(3, 4) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE messages ADD COLUMN audioPath TEXT")
            }
        }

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

        private val MIGRATION_6_7 = object : Migration(6, 7) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP INDEX IF EXISTS `index_notifications_postedAt`")
                db.execSQL("DROP INDEX IF EXISTS `index_notifications_pkg`")
                db.execSQL("DROP INDEX IF EXISTS `index_notifications_memorySynced`")
            }
        }

        private val MIGRATION_7_8 = object : Migration(7, 8) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `messages` ADD COLUMN `thought` TEXT")
            }
        }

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

        private fun insertDefaultConversation(db: SupportSQLiteDatabase, legacy: Boolean = false) {
            val now = System.currentTimeMillis()
            val id = if (legacy) "1" else "'${ConversationPrefs.DEFAULT_ID}'"
            db.execSQL(
                "INSERT OR IGNORE INTO `conversations` (`id`,`title`,`createdAt`,`updatedAt`) " +
                    "VALUES ($id, '主对话', $now, $now)"
            )
        }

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

        private val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `scripts` ADD COLUMN `maxRuns` INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE `scripts` ADD COLUMN `fired` INTEGER NOT NULL DEFAULT 0")
            }
        }

        private val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `conversations_new` (" +
                        "`id` TEXT NOT NULL, `title` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, `updatedAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE TABLE `_cid_map` (`old` INTEGER PRIMARY KEY, `uuid` TEXT NOT NULL)")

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

        private val DEFAULT_CONVERSATION_CALLBACK = object : RoomDatabase.Callback() {
            override fun onCreate(db: SupportSQLiteDatabase) = insertDefaultConversation(db)
            override fun onOpen(db: SupportSQLiteDatabase) = insertDefaultConversation(db)
        }

        fun get(context: Context): YoruPrismDatabase =
            instance ?: synchronized(this) {
                instance ?: run {
                    ConversationPrefs.ensureMigrated(context.applicationContext)
                    Room.databaseBuilder(
                        context.applicationContext,
                        YoruPrismDatabase::class.java,
                        "yoruprism.db"
                    )
                        .addMigrations(
                            MIGRATION_3_4, MIGRATION_4_5, MIGRATION_5_6,
                            MIGRATION_6_7, MIGRATION_7_8, MIGRATION_8_9,
                            MIGRATION_9_10, MIGRATION_10_11, MIGRATION_11_12,
                            MIGRATION_12_13
                        )
                        .addCallback(DEFAULT_CONVERSATION_CALLBACK)
                        .fallbackToDestructiveMigration()
                        .build()
                        .also { instance = it }
                }
            }
    }
}
