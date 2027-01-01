package com.y30.app.domain.heartbeat

import android.content.Context
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.Y30Params
import java.util.Calendar

/**
 * 每日额度（DailyQuota）与它的分配方式 —— **按对话记账**（P3，2026-11-08）。
 *
 * 用户定的规矩（2026-10 拍板）：
 * - **按自然日**结算，每天 AI 有 F 句「主动开口」的额度；
 * - **F 永远落在 5 ~ 50 之间**：关系再冷也不少于 5，关系再好也不超过 50；
 * - 日内分布由**时间权重曲线**（[TimeWeights]）与**繁忙时段**（[BusySchedule]）共同决定；
 * - 繁忙时段**只削减权重、不改好感度**：额度攒着不花，出繁忙时段后**欠账回补**。
 *
 * ## P3 变更：为什么额度也要按对话
 *
 * 之前全项目一份 `spent` / `debt`：主对话说了 3 句，codex 对话的「剩余额度」跟着少 3 句。
 * 多对话并行心跳之后这会直接串味——两个对话抢同一个计数器，先开口的吃掉后开口的额度。
 * 现在键前缀 `c<cid>.`，每个对话各记各的（`hb_freq_min/max` 也走本对话参数层）。
 *
 * ## 兼容
 *
 * 老全局键（`spent` / `debt` / `spent_day`）保留不删，[migrateLegacy] 把它们抄给迁移当天的
 * 每个对话（只有当天才抄，隔天本来也该归零）。
 */
object DailyQuota {

    private const val P = "y30_daily_quota"
    private const val MIGRATED = "migrated_per_cid"
    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
    private fun slot(cid: String, name: String) = "c$cid.$name"

    /** 最小/最大每日句数（用户底线，参数可改，但语义就是"再怎样也至少 5、最多 50"）。 */
    fun minPerDay(ctx: Context, cid: String): Double =
        Y30Params.floatFor(ctx, cid, Y30Params.HB_FREQ_MIN).toDouble().coerceIn(1.0, 60.0)

    fun maxPerDay(ctx: Context, cid: String): Double {
        val mx = Y30Params.floatFor(ctx, cid, Y30Params.HB_FREQ_MAX).toDouble().coerceIn(1.0, 60.0)
        return maxOf(mx, minPerDay(ctx, cid))
    }

    /**
     * 该 K 下的每日额度 F：在 [min, max] 之间按关系插值。
     *
     *   F = min + (max-min) · ((K - 0.1) / 0.83)^强度
     *
     * K=0.10（最冷）→ min（默认 5）；K=0.93（最亲）→ max（默认 50）。
     * 注意：**关系只调档位，不下去零** —— 这是与旧实现最本质的差别。
     */
    fun target(ctx: Context, cid: String, k: Float = HeartbeatPrefs.k(ctx, cid)): Double {
        val lo = minPerDay(ctx, cid)
        val hi = maxPerDay(ctx, cid)
        val strength = Y30Params.floatFor(ctx, cid, Y30Params.HB_K_STRENGTH).toDouble().coerceIn(0.2, 3.0)
        val t = ((k - 0.10) / 0.83).coerceIn(0.0, 1.0)
        return lo + (hi - lo) * Math.pow(t, strength)
    }

    // —— 当日状态 ——
    private fun today(ctx: Context): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            .format(java.util.Date())

    fun spent(ctx: Context, cid: String): Double = sp(ctx).getFloat(slot(cid, "spent"), 0f).toDouble()

    fun setSpent(ctx: Context, cid: String, v: Double) {
        sp(ctx).edit()
            .putFloat(slot(cid, "spent"), v.toFloat())
            .putString(slot(cid, "spent_day"), today(ctx))
            .apply()
    }

    fun addSpent(ctx: Context, cid: String, by: Double = 1.0) = setSpent(ctx, cid, spent(ctx, cid) + by)

    /** 欠账：本该说却因为繁忙时段/深夜没说的句数（出繁忙时段后回补）。 */
    fun debt(ctx: Context, cid: String): Double = sp(ctx).getFloat(slot(cid, "debt"), 0f).toDouble()

    fun setDebt(ctx: Context, cid: String, v: Double) {
        sp(ctx).edit().putFloat(slot(cid, "debt"), v.coerceIn(0.0, 50.0).toFloat()).apply()
    }

    /** 跨天自动归零今天的花费与欠账。 */
    fun rollIfNewDay(ctx: Context, cid: String) {
        val saved = sp(ctx).getString(slot(cid, "spent_day"), "") ?: ""
        val d = today(ctx)
        if (saved != d) {
            sp(ctx).edit()
                .putFloat(slot(cid, "spent"), 0f)
                .putFloat(slot(cid, "debt"), 0f)
                .putString(slot(cid, "spent_day"), d)
                .apply()
        }
    }

    /** 今天还剩多少句（可以为 0）。 */
    fun remaining(ctx: Context, cid: String, k: Float = HeartbeatPrefs.k(ctx, cid)): Double =
        (target(ctx, cid, k) - spent(ctx, cid)).coerceAtLeast(0.0)

    /**
     * 当前时刻的「理想已花比例」：一天走到哪个位置，就该花掉多少——按权重曲线的**累计积分**算。
     *
     * 直觉：早上 8 点只该花掉一天额度的一小部分；晚上 20 点该花掉大半。
     * 若实际花费落后于这个理想值（比如刚出了 8:00-16:00 的繁忙时段），差额就是"现在该补的"。
     */
    fun idealSpentByNow(ctx: Context, cid: String, now: Long): Double {
        val w = TimeWeights.load(ctx)
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val hour = cal.get(Calendar.HOUR_OF_DAY)
        val minute = cal.get(Calendar.MINUTE)
        var cum = 0.0
        for (h in 0 until hour) cum += w[h]
        cum += w[hour] * (minute / 60.0)
        val total = w.sum().toDouble().coerceAtLeast(1e-6)
        return (cum / total).coerceIn(0.0, 1.0)
    }

    /** 给日志/状态通知的一句话。 */
    fun describe(ctx: Context, cid: String, now: Long): String {
        val f = target(ctx, cid)
        val rem = remaining(ctx, cid)
        return "额度 %.1f 句/天，已花 %.1f，剩 %.1f，欠账 %.1f"
            .format(f, spent(ctx, cid), rem, debt(ctx, cid))
    }

    // ==================== 迁移 ====================

    /** 把老全局计数抄给迁移当天的每个对话（跨天不抄，本来就该归零）。 */
    fun migrateLegacy(ctx: Context, cids: List<String>) {
        val sp = sp(ctx)
        if (sp.getBoolean(MIGRATED, false)) return
        val saved = sp.getString("spent_day", "") ?: ""
        val sameDay = saved == today(ctx)
        val spentV = sp.getFloat("spent", 0f)
        val debtV = sp.getFloat("debt", 0f)
        val e = sp.edit()
        if (sameDay) {
            cids.forEach { cid ->
                if (!sp.contains(slot(cid, "spent"))) e.putFloat(slot(cid, "spent"), spentV)
                if (!sp.contains(slot(cid, "debt"))) e.putFloat(slot(cid, "debt"), debtV)
                e.putString(slot(cid, "spent_day"), today(ctx))
            }
        }
        e.putBoolean(MIGRATED, true).apply()
    }
}
