package com.y30.vmem.data

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.TypeConverters
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase

@Database(
    entities = [MemoryEntity::class],
    version = 2,
    exportSchema = false
)
@TypeConverters(Converters::class)
abstract class MemoryDatabase : RoomDatabase() {
    abstract fun memoryDao(): MemoryDao

    companion object {
        const val NAME = "vmem.db"

        @Volatile
        private var INSTANCE: MemoryDatabase? = null

        /**
         * v1 → v2：加 `source`（来源）与 `hitCount`（有效命中次数）两列。
         *
         * 必须显式迁移、不能靠破坏性重建：vmem.db 里是用户的**长期记忆**，
         * 重建等于把记忆全清空。旧数据一律补 source=CHAT（当时只有对话这条写入路径），
         * hitCount=0（此前没有统计）。
         */
        private val MIGRATION_1_2 = object : Migration(1, 2) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE memories ADD COLUMN source INTEGER NOT NULL DEFAULT 0")
                db.execSQL("ALTER TABLE memories ADD COLUMN hitCount INTEGER NOT NULL DEFAULT 0")
            }
        }

        fun get(ctx: Context): MemoryDatabase =
            INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    ctx.applicationContext,
                    MemoryDatabase::class.java,
                    NAME
                )
                    .addMigrations(MIGRATION_1_2)
                    .build().also { INSTANCE = it }
            }
    }
}
