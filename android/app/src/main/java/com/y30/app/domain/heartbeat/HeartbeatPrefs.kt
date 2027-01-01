package com.y30.app.domain.heartbeat

import android.content.Context
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ConversationProfile
import com.y30.app.data.ProfileV2

/**
 * 心跳引擎状态的持久化 —— **按对话隔离**（P3，2026-11-08）。
 *
 * ## 为什么改
 *
 * P3 之前这里只有一个全局槽位：K、心情、时间锚、放行率计数全项目一份。
 * 后果是「多对话」只在消息层面成立——你切到 codex 对话干活，心跳循环读的仍是同一个
 * `current_id`，等于「心跳只属于你正在看的那个对话」；而 K 又全对话共享，codex 里不注入情感，
 * K 却照常演化（只关了显示屏没关主机）。
 *
 * 现在每个对话一套独立状态，键前缀 `c<cid>.`，于是：
 * - 对话 1 说话不影响对话 3 的静置计时；
 * - 各对话的 K / 心情按自己的情感变量演化；
 * - 放行率统计不再把两个对话的判定混成一个数（那会让「谄媚是否被压住」永远无法证伪）。
 *
 * ## 兼容
 *
 * 老版本的全局键（`k` / `mood` / `last_user` …）**保留不删**，由 [migrateLegacy] 一次性抄给
 * 迁移那一刻存在的每个对话，之后各写各的。没有档案的新对话走默认值，并在首拍立基线。
 */
object HeartbeatPrefs {

    private const val P = "y30_heartbeat"
    private const val MIGRATED = "migrated_per_cid"

    /** 需要按对话隔离的运行时键（迁移时按此清单逐个抄）。 */
    private val PER_CID_KEYS = listOf(
        "k", "mood",
        "last_user", "last_user_by", "last_proactive", "last_gate_at",
        "stopped_until", "gate_attempts", "gate_allowed"
    )

    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    /** 按对话的键名。 */
    private fun slot(cid: String, name: String) = "c$cid.$name"

    // ==================== 全局层（兜底 / 迁移前） ====================

    /**
     * 全局开关。**只作为「本对话尚未落档」时的兜底**，真正的读写入口是
     * [enabledFor] / [setEnabledFor]（落在 `对话档案.heartbeat.enabled`）。
     */
    fun enabled(ctx: Context): Boolean = sp(ctx).getBoolean("enabled", false)
    fun setEnabled(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean("enabled", v).apply() }

    /** 本对话心跳是否在跑：档案有值用档案，没有回落到全局开关（升级零行为变化）。 */
    fun enabledFor(ctx: Context, cid: String): Boolean =
        ProfileV2.bool(ctx, cid, ProfileV2.H_ENABLED, enabled(ctx))

    fun isEnabled(ctx: Context, cid: String): Boolean = enabledFor(ctx, cid)

    fun setEnabledFor(ctx: Context, cid: String, v: Boolean) {
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, ProfileV2.H_ENABLED, v)
        else setEnabled(ctx, v)
    }

    /** 状态通知开关：纯界面偏好，不分对话（同一时刻只有一条状态通知）。 */
    fun showStatus(ctx: Context): Boolean = sp(ctx).getBoolean("show_status", false)
    fun setShowStatus(ctx: Context, v: Boolean) { sp(ctx).edit().putBoolean("show_status", v).apply() }

    // ==================== 按对话的运行时状态 ====================

    /** 关系健康度 K（由 [com.y30.app.domain.character.CharacterStateEngine.bridgeToHeartbeat] 按对话折算写入）。 */
    fun k(ctx: Context, cid: String): Float = sp(ctx).getFloat(slot(cid, "k"), 0.6f)
    fun setK(ctx: Context, cid: String, v: Float) { sp(ctx).edit().putFloat(slot(cid, "k"), v).apply() }

    /** 心情 M（-0.5 ~ +0.5）。 */
    fun mood(ctx: Context, cid: String): Float = sp(ctx).getFloat(slot(cid, "mood"), 0f)
    fun setMood(ctx: Context, cid: String, v: Float) { sp(ctx).edit().putFloat(slot(cid, "mood"), v).apply() }

    fun lastUser(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_user"), 0L)

    /**
     * 写入「用户最后说话时间」，并记录**是谁改的**（last_user_by）。
     *
     * 为什么要记来源：这个值就是心跳曲线的时间锚，它一旦被莫名改写，「静置时长」就从 0 重新爬，
     * 概率永远停在底部——用户看到的正是这个现象。没有来源标记就只能靠猜，故每次写入都记下来。
     */
    fun setLastUser(ctx: Context, cid: String, v: Long, by: String = "unknown") {
        sp(ctx).edit().putLong(slot(cid, "last_user"), v).putString(slot(cid, "last_user_by"), by).apply()
    }

    /** 最近一次改写时间锚的来源（排障用）。 */
    fun lastUserBy(ctx: Context, cid: String): String =
        sp(ctx).getString(slot(cid, "last_user_by"), "") ?: ""

    /**
     * 「设置页碰过心跳」的时间：**只做排障记录，不参与静置计算**。
     *
     * 旧实现把「打开心跳开关」写进 `last_user`，于是你每进一次设置页看她，静置计时就归零，
     * 概率回到最低——越观察越不开口（P2 观察者效应）。现在观察行为有自己的槽位。
     */
    fun lastSettingsTouch(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_settings_touch"), 0L)
    fun setLastSettingsTouch(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "last_settings_touch"), v).apply()
    }

    /** AI 最后一次主动开口的时间（与 lastUser 取 max 作为「静置」锚点：说过话就重新计时）。 */
    fun lastProactive(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_proactive"), 0L)
    fun setLastProactive(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "last_proactive"), v).apply()
    }

    /**
     * 最近一次**问过模型门**的时间（与被拒绝/放行无关）。
     *
     * 以前「模型门判否」也写 lastProactive，把危险率的时间锚一并重置到 0，
     * 曲线从零重爬；配合窄峰参数（峰值 0.8h）几乎等于自锁 —— 15 天 0 条的结构性原因之一。
     * 现在曲线锚点只在真正发出消息时动，改由这个独立冷却键抑制「同一冲动反复调模型」。
     */
    fun lastGateAt(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "last_gate_at"), 0L)
    fun setLastGateAt(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "last_gate_at"), v).apply()
    }

    /** 停止心跳：<STOP_HEARTBEAT> 后到该时间为止不启动（0 = 未停止）。按对话独立。 */
    fun stoppedUntil(ctx: Context, cid: String): Long = sp(ctx).getLong(slot(cid, "stopped_until"), 0L)
    fun setStoppedUntil(ctx: Context, cid: String, v: Long) {
        sp(ctx).edit().putLong(slot(cid, "stopped_until"), v).apply()
    }

    // ==================== 模型门「放行率」滚动统计 ====================

    fun gateAttempts(ctx: Context, cid: String): Int = sp(ctx).getInt(slot(cid, "gate_attempts"), 0)
    fun gateAllowed(ctx: Context, cid: String): Int = sp(ctx).getInt(slot(cid, "gate_allowed"), 0)

    /** 记录一次模型门判定结果；计数超阈值时整体折半，避免溢出并保留近期比例。 */
    fun bumpGate(ctx: Context, cid: String, allowed: Boolean) {
        var a = gateAttempts(ctx, cid)
        var al = gateAllowed(ctx, cid)
        if (a >= 1_000_000) { a /= 2; al /= 2 }
        sp(ctx).edit()
            .putInt(slot(cid, "gate_attempts"), a + 1)
            .putInt(slot(cid, "gate_allowed"), al + if (allowed) 1 else 0)
            .apply()
    }

    // ==================== 迁移 v1（全局一份）→ v2（按对话） ====================

    /**
     * 一次性迁移：把全局槽位抄给**迁移那一刻存在的每个对话**。
     *
     * 为什么抄给全部而不是只给当前对话：改造前所有对话共享同一份 K / 心情 / 锚点，
     * 抄给每个对话才等于「升级零行为变化」；只给当前对话会让其余对话突然回落到默认值。
     * 迁移后各个对话独立演化，新对话按默认值起步并在首拍立基线。
     */
    fun migrateLegacy(ctx: Context): Int {
        val sp = sp(ctx)
        if (sp.getBoolean(MIGRATED, false)) return 0
        val legacy = sp.all
        val cids = (ConversationProfile.allCids(ctx) + ConversationPrefs.currentId(ctx)).distinct()
        val now = System.currentTimeMillis()
        val e = sp.edit()
        var n = 0
        cids.forEach { cid ->
            var copiedAnchor = false
            PER_CID_KEYS.forEach { name ->
                if (sp.contains(slot(cid, name))) return@forEach
                when (val v = legacy[name]) {
                    is Float -> e.putFloat(slot(cid, name), v)
                    is Long -> e.putLong(slot(cid, name), v)
                    is Int -> e.putInt(slot(cid, name), v)
                    is String -> e.putString(slot(cid, name), v)
                    is Boolean -> e.putBoolean(slot(cid, name), v)
                    else -> return@forEach
                }
                if (name == "last_user") copiedAnchor = true
                n++
            }
            // 没有任何锚点的对话：立一个基线，否则首次采样会把静置算成「1970 年至今」。
            // 注意不能用 `sp.contains` 判定——同一份 Editor 的写入在 apply 之前是看不到的，
            // 那会把刚抄过来的真实锚点覆盖成「现在」，等于凭空清零静置（升级后第一次开口被推迟）。
            if (!copiedAnchor) {
                e.putLong(slot(cid, "last_user"), now)
                e.putString(slot(cid, "last_user_by"), "迁移基线")
            }
        }
        e.putBoolean(MIGRATED, true).apply()
        return n
    }
}
