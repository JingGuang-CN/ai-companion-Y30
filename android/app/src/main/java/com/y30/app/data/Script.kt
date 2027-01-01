package com.y30.app.data

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.PrimaryKey

/**
 * AI 自己写的常驻脚本。
 *
 * 这里只存**源码和运行元数据**，不存任何预置业务逻辑：脚本内容由模型在对话里生成，
 * 经 write_script 落库。用户可以查看、改写、启停；引擎负责解释执行。
 *
 * 安全默认值：
 * - [enabled] 恒为 false 起步，写入脚本后必须显式启用（避免模型一句话就把常驻点击跑起来）；
 * - [allowPackages] 为空时，脚本只能读屏/收通知/发消息，任何 ui.* 点击都会被拒绝；
 *   只有把目标应用包名列入白名单，且当前前台就是该应用时，才允许模拟操作。
 */
@Entity(tableName = "scripts")
data class ScriptEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val name: String,
    val code: String,
    val enabled: Boolean = false,
    /** 允许 ui.* 操作的前台包名，逗号分隔；空串 = 不允许任何界面操作。 */
    val allowPackages: String = "",
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = System.currentTimeMillis(),
    val lastRunAt: Long = 0L,
    /** 最近一次运行异常；引擎会同时自动停用脚本，避免错误脚本反复触发。 */
    val lastError: String? = null,
    val runCount: Long = 0L,
    /**
     * 触发次数上限：0 = 不限（保留旧脚本的周期性行为）；1 = 一次性；N = 最多触发 N 次。
     * 新脚本由 write_script 显式写 1，避免「一个 TICK 每秒派发一次、永远停不下来」。
     * 数据库旧行迁移后是 0，升级不会静默改变已有脚本的节奏。
     */
    @ColumnInfo(defaultValue = "0") val maxRuns: Int = 0,
    /** 是否已达到上限。重置触发状态会把它与 runCount 一起清零。 */
    @ColumnInfo(defaultValue = "0") val fired: Boolean = false
)

/** 脚本运行日志：既给设置页看，也给 AI 通过 script_logs 工具自查。 */
@Entity(tableName = "script_logs")
data class ScriptLogEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0L,
    val scriptId: Long,
    val at: Long = System.currentTimeMillis(),
    val level: String = "INFO",
    val message: String
)

/** 脚本私有 KV：key 统一为 "<scriptId>:<自定义键>"，各脚本之间互相隔离。 */
@Entity(tableName = "script_state")
data class ScriptStateEntity(
    @PrimaryKey val key: String,
    val value: String
)
