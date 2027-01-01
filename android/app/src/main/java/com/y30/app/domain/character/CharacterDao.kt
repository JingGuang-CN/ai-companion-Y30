package com.y30.app.domain.character

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

/** 全量快照：每次变量发生变更（L3 增量 / tick 演化）写一行，保留完整演进时间线。 */
@Entity(tableName = "character_snapshots")
data class CharacterSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val values: String,            // CharacterSnapshot.serialize() 结果，含 26 个变量
    val reason: String,            // 本次变更来源描述（如 L3 / tick / 初始化）
    val label: String,             // 生效的病娇例外标签
    val createdAt: Long = System.currentTimeMillis()
)

/** 访问审计：记录"谁在何时读取/写入了角色状态"，供开发开盒态追溯。 */
@Entity(tableName = "character_access")
data class CharacterAccessEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val kind: String,              // READ_AUDIT / APPLY_DELTA / TICK / BRIDGE_K_M / INIT
    val detail: String,
    val createdAt: Long = System.currentTimeMillis()
)

@Dao
interface CharacterDao {

    @Insert
    suspend fun insertSnapshot(row: CharacterSnapshotEntity): Long

    @Insert
    suspend fun insertAccess(row: CharacterAccessEntity): Long

    /** 最新一条快照（当前状态）。 */
    @Query("SELECT * FROM character_snapshots ORDER BY id DESC LIMIT 1")
    fun observeLatest(): Flow<CharacterSnapshotEntity?>

    /** 一次性取最新快照（引擎启动恢复用，非 Flow）。 */
    @Query("SELECT * FROM character_snapshots ORDER BY id DESC LIMIT 1")
    suspend fun firstSnapshot(): CharacterSnapshotEntity?

    /** 最近 N 条快照，用于开发时间线。 */
    @Query("SELECT * FROM character_snapshots ORDER BY id DESC LIMIT :limit")
    fun observeHistory(limit: Int): Flow<List<CharacterSnapshotEntity>>

    @Query("SELECT * FROM character_access ORDER BY id DESC LIMIT :limit")
    fun observeAccess(limit: Int): Flow<List<CharacterAccessEntity>>

    /** 快照只保留最近 N 条，避免无限增长。 */
    @Query("DELETE FROM character_snapshots WHERE id NOT IN (SELECT id FROM character_snapshots ORDER BY id DESC LIMIT :keep)")
    suspend fun trimSnapshots(keep: Int)

    @Query("DELETE FROM character_access WHERE id NOT IN (SELECT id FROM character_access ORDER BY id DESC LIMIT :keep)")
    suspend fun trimAccess(keep: Int)
}