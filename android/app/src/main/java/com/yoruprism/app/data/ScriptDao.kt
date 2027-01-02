package com.yoruprism.app.data

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface ScriptDao {

    @Query("SELECT * FROM scripts ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ScriptEntity>>

    @Query("SELECT * FROM scripts ORDER BY updatedAt DESC")
    suspend fun getAll(): List<ScriptEntity>

    @Query("SELECT * FROM scripts WHERE enabled = 1")
    suspend fun enabled(): List<ScriptEntity>

    @Query("SELECT * FROM scripts WHERE id = :id")
    suspend fun getById(id: Long): ScriptEntity?

    @Query("SELECT * FROM scripts WHERE name = :name LIMIT 1")
    suspend fun getByName(name: String): ScriptEntity?

    @Insert
    suspend fun insert(script: ScriptEntity): Long

    @Query("UPDATE scripts SET name = :name, code = :code, lastError = NULL, updatedAt = :t WHERE id = :id")
    suspend fun updateCode(id: Long, name: String, code: String, t: Long)

    @Query("UPDATE scripts SET allowPackages = :pkgs, updatedAt = :t WHERE id = :id")
    suspend fun updateAllowPackages(id: Long, pkgs: String, t: Long)

    @Query("UPDATE scripts SET enabled = :on, lastError = NULL, updatedAt = :t WHERE id = :id")
    suspend fun setEnabled(id: Long, on: Boolean, t: Long)

    @Query("UPDATE scripts SET lastRunAt = :t, runCount = runCount + 1 WHERE id = :id")
    suspend fun markRun(id: Long, t: Long)

    @Query("UPDATE scripts SET fired = 1, updatedAt = :t WHERE id = :id")
    suspend fun markFired(id: Long, t: Long)

    @Query("UPDATE scripts SET fired = 0, runCount = 0, lastError = NULL, updatedAt = :t WHERE id = :id")
    suspend fun resetTrigger(id: Long, t: Long)

    @Query("UPDATE scripts SET fired = 0, runCount = 0, lastError = NULL, updatedAt = :t")
    suspend fun resetAllTriggers(t: Long)

    @Query("UPDATE scripts SET maxRuns = :n, fired = 0, updatedAt = :t WHERE id = :id")
    suspend fun setMaxRuns(id: Long, n: Int, t: Long)

    @Query("DELETE FROM script_state")
    suspend fun clearAllState()

    @Query("UPDATE scripts SET enabled = 0, lastError = :err, updatedAt = :t WHERE id = :id")
    suspend fun fail(id: Long, err: String, t: Long)

    @Query("UPDATE scripts SET enabled = 0")
    suspend fun stopAll()

    @Query("DELETE FROM scripts WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Insert
    suspend fun insertLog(log: ScriptLogEntity)

    @Query("SELECT * FROM script_logs WHERE scriptId = :id ORDER BY id DESC LIMIT :limit")
    suspend fun logs(id: Long, limit: Int): List<ScriptLogEntity>

    @Query("SELECT * FROM script_logs ORDER BY id DESC LIMIT :limit")
    suspend fun recentLogs(limit: Int): List<ScriptLogEntity>

    @Query("DELETE FROM script_logs WHERE scriptId = :id")
    suspend fun clearLogs(id: Long)

    @Query("DELETE FROM script_logs WHERE id NOT IN (SELECT id FROM script_logs ORDER BY id DESC LIMIT :keep)")
    suspend fun pruneLogs(keep: Int)

    @Query("SELECT `value` FROM script_state WHERE `key` = :key")
    suspend fun stateGet(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun stateSet(state: ScriptStateEntity)

    @Query("DELETE FROM script_state WHERE `key` LIKE :like")
    suspend fun stateClear(like: String)
}
