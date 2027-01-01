package com.y30.app.data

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

    /** 引擎每次重载时取一次：只跑启用了的脚本。 */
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

    /** 达到触发上限：打上标记，后续派发直接跳过，不再出现「每秒一拍无限触发」。 */
    @Query("UPDATE scripts SET fired = 1, updatedAt = :t WHERE id = :id")
    suspend fun markFired(id: Long, t: Long)

    /** 重置触发状态：计数与标记清零、清掉上次错误；私有 KV 由调用方一并 stateClear。 */
    @Query("UPDATE scripts SET fired = 0, runCount = 0, lastError = NULL, updatedAt = :t WHERE id = :id")
    suspend fun resetTrigger(id: Long, t: Long)

    /** 一键重置全部脚本的触发状态（不动启用开关、不删日志）。 */
    @Query("UPDATE scripts SET fired = 0, runCount = 0, lastError = NULL, updatedAt = :t")
    suspend fun resetAllTriggers(t: Long)

    /** 修改触发上限；顺手清掉已触发标记，便于「从一次性改成周期性」立即生效。 */
    @Query("UPDATE scripts SET maxRuns = :n, fired = 0, updatedAt = :t WHERE id = :id")
    suspend fun setMaxRuns(id: Long, n: Int, t: Long)

    /** 清掉全部脚本的私有 KV（与 resetAllTriggers 配套，让脚本从干净状态重跑）。 */
    @Query("DELETE FROM script_state")
    suspend fun clearAllState()

    /** 运行异常：自动停用 + 留错误，防止坏脚本每拍刷屏。 */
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

    /** 只保留最近 N 条，避免常驻脚本把库撑大。 */
    @Query("DELETE FROM script_logs WHERE id NOT IN (SELECT id FROM script_logs ORDER BY id DESC LIMIT :keep)")
    suspend fun pruneLogs(keep: Int)

    @Query("SELECT `value` FROM script_state WHERE `key` = :key")
    suspend fun stateGet(key: String): String?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun stateSet(state: ScriptStateEntity)

    @Query("DELETE FROM script_state WHERE `key` LIKE :like")
    suspend fun stateClear(like: String)
}
