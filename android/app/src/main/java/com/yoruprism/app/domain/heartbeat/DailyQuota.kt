package com.yoruprism.app.domain.heartbeat

import android.content.Context
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.YoruPrismParams
import java.util.Calendar

object DailyQuota {

    private const val P = "yoruprism_daily_quota"
    private const val MIGRATED = "migrated_per_cid"
    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)
    private fun slot(cid: String, name: String) = "c$cid.$name"

    fun minPerDay(ctx: Context, cid: String): Double =
        YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_FREQ_MIN).toDouble().coerceIn(1.0, 60.0)

    fun maxPerDay(ctx: Context, cid: String): Double {
        val mx = YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_FREQ_MAX).toDouble().coerceIn(1.0, 60.0)
        return maxOf(mx, minPerDay(ctx, cid))
    }

    fun target(ctx: Context, cid: String, k: Float = HeartbeatPrefs.k(ctx, cid)): Double {
        val lo = minPerDay(ctx, cid)
        val hi = maxPerDay(ctx, cid)
        val strength = YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_K_STRENGTH).toDouble().coerceIn(0.2, 3.0)
        val t = ((k - 0.10) / 0.83).coerceIn(0.0, 1.0)
        return lo + (hi - lo) * Math.pow(t, strength)
    }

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

    fun debt(ctx: Context, cid: String): Double = sp(ctx).getFloat(slot(cid, "debt"), 0f).toDouble()

    fun setDebt(ctx: Context, cid: String, v: Double) {
        sp(ctx).edit().putFloat(slot(cid, "debt"), v.coerceIn(0.0, 50.0).toFloat()).apply()
    }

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

    fun remaining(ctx: Context, cid: String, k: Float = HeartbeatPrefs.k(ctx, cid)): Double =
        (target(ctx, cid, k) - spent(ctx, cid)).coerceAtLeast(0.0)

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

    fun describe(ctx: Context, cid: String, now: Long): String {
        val f = target(ctx, cid)
        val rem = remaining(ctx, cid)
        return "额度 %.1f 句/天，已花 %.1f，剩 %.1f，欠账 %.1f"
            .format(f, spent(ctx, cid), rem, debt(ctx, cid))
    }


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
