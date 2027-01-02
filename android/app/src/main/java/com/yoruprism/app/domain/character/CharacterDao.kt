package com.yoruprism.app.domain.character

import androidx.room.Dao
import androidx.room.Entity
import androidx.room.Insert
import androidx.room.PrimaryKey
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Entity(tableName = "character_snapshots")
data class CharacterSnapshotEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val values: String,
    val reason: String,
    val label: String,
    val createdAt: Long = System.currentTimeMillis()
)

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

    @Query("SELECT * FROM character_snapshots ORDER BY id DESC LIMIT 1")
    fun observeLatest(): Flow<CharacterSnapshotEntity?>

    @Query("SELECT * FROM character_snapshots ORDER BY id DESC LIMIT 1")
    suspend fun firstSnapshot(): CharacterSnapshotEntity?

    @Query("SELECT * FROM character_snapshots ORDER BY id DESC LIMIT :limit")
    fun observeHistory(limit: Int): Flow<List<CharacterSnapshotEntity>>

    @Query("SELECT * FROM character_access ORDER BY id DESC LIMIT :limit")
    fun observeAccess(limit: Int): Flow<List<CharacterAccessEntity>>

    @Query("DELETE FROM character_snapshots WHERE id NOT IN (SELECT id FROM character_snapshots ORDER BY id DESC LIMIT :keep)")
    suspend fun trimSnapshots(keep: Int)

    @Query("DELETE FROM character_access WHERE id NOT IN (SELECT id FROM character_access ORDER BY id DESC LIMIT :keep)")
    suspend fun trimAccess(keep: Int)
}
