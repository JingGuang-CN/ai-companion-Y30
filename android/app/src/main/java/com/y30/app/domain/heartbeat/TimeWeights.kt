package com.y30.app.domain.heartbeat

import android.content.Context
import java.util.Calendar

/**
 * 一天的「时间权重曲线」：24 个小时段，每段一个 0~1 的权重。
 *
 * 设计口径（用户拍板）：
 * - 日内分布**不是**固定抛物线，而是一条可编辑的不规则曲线 —— 早晨起来想说话、晚饭后最活跃、
 *   深夜被打压，这些都由这条曲线表达；
 * - 曲线决定的是「一天的话往哪些时段撒」，不决定总量。总量由 [DailyQuota] 管。
 *
 * 为什么默认值是一小组而不是全 1：全 1 等于「任何时候都等概率」，凌晨 3 点来消息和晚饭后来消息一样多，
 * 那不叫有人味，叫骚扰。默认值只描述一个普通学生/上班族的一天，你随时可以在设置里改。
 */
object TimeWeights {

    /** 24 段默认权重：下标 = 小时（0 点 → 23 点）。 */
    val DEFAULT = floatArrayOf(
        0.10f, // 0
        0.08f, // 1
        0.08f, // 2
        0.08f, // 3
        0.08f, // 4
        0.10f, // 5
        0.55f, // 6  起床
        0.80f, // 7  早高峰
        0.45f, // 8  上课/上班
        0.45f, // 9
        0.45f, // 10
        0.45f, // 11
        0.60f, // 12 午休
        0.55f, // 13
        0.45f, // 14
        0.45f, // 15
        0.85f, // 16 放学/下班
        1.00f, // 17 晚高峰最高
        1.00f, // 18
        0.90f, // 19
        0.65f, // 20
        0.45f, // 21
        0.25f, // 22
        0.15f  // 23
    )

    private const val P = "y30_time_weights"
    private const val KEY = "hour_weights"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    /** 读取 24 段权重（用户改过的），格式 "w0,w1,...,w23"；没存过或格式坏掉就回默认。 */
    fun load(ctx: Context): FloatArray {
        val raw = sp(ctx).getString(KEY, null) ?: return DEFAULT.copyOf()
        val parts = raw.split(',')
        if (parts.size != 24) return DEFAULT.copyOf()
        val out = FloatArray(24)
        for (i in 0 until 24) {
            out[i] = parts[i].toFloatOrNull()?.coerceIn(0f, 1f) ?: return DEFAULT.copyOf()
        }
        return out
    }

    fun save(ctx: Context, w: FloatArray) {
        require(w.size == 24)
        sp(ctx).edit().putString(KEY, w.joinToString(",") { (it.coerceIn(0f, 1f)).toString() }).apply()
    }

    fun reset(ctx: Context) = sp(ctx).edit().remove(KEY).apply()

    /** 某个时刻的小时权重。 */
    fun at(ctx: Context, now: Long): Double {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        return load(ctx)[cal.get(Calendar.HOUR_OF_DAY)].toDouble()
    }

    /** 当前小时权重是否为 0（等于这一小时被彻底关掉）。 */
    fun hourDisabled(ctx: Context, now: Long): Boolean = at(ctx, now) <= 0.0
}
