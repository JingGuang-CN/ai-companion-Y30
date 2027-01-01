package com.y30.app.domain.heartbeat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一个「繁忙时段」：某段时间里 AI 的开口权重被削减（默认降到 10%），或者干脆禁止开口。
 *
 * [weekdays] 用 1~7 表示周一~周日（0 或空 = 每天）。[holidayActive] 控制节假日是否也降级：
 * 用户说「法定休息日不降级」——学生周末不上课，8:00-16:00 就不该再被当成上课时间。
 * 这条规则由 [DayType] 判定「今天是不是休息日」，再由 [BusySchedule.factor] 应用。
 */
data class BusyWindow(
    val id: Long,
    /** 起始小时（含），0~23。 */
    val startHour: Int,
    /** 结束小时（不含），1~24；可跨零点（如 23 → 7 表示 23:00-次日 07:00）。 */
    val endHour: Int,
    /** 该时段内的权重系数：0 = 完全禁止；0.1 = 削减到一成（推荐）。 */
    val factor: Float = 0.1f,
    /** 是否在「休息日」停用这条（法定节假日与周末都算休息日，判定见 [DayType]）。 */
    val offOnHoliday: Boolean = true,
    /** 限定星期（空 = 每天）；1=周一 … 7=周日。 */
    val weekdays: Set<Int> = emptySet(),
    val label: String = ""
) {
    fun covers(hour: Int): Boolean = when {
        startHour == endHour -> false
        startHour < endHour -> hour in startHour until endHour
        else -> hour >= startHour || hour < endHour     // 跨零点
    }

    fun covers(hour: Int, dayOfWeekIso: Int): Boolean {
        if (weekdays.isNotEmpty() && dayOfWeekIso !in weekdays) return false
        return covers(hour)
    }
}

/**
 * 用户配置的多个繁忙时段（比如「周一到周五 8:00-16:00 上课」「每天 23:00-7:00 睡觉」）。
 *
 * 关键取舍（用户拍板）：繁忙时段**只削减、不改变好感度权重**——
 * 也就是每日额度 F 不变，只是这半天 AI 几乎不花额度，等到出繁忙时段时欠账一次性回补。
 * 这就是「哪怕关系最好每天 50 句，也会被平摊到剩下那几个小时」的实现方式。
 */
object BusySchedule {

    private const val P = "y30_busy_schedule"
    private const val KEY = "windows"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    fun load(ctx: Context): List<BusyWindow> {
        val raw = sp(ctx).getString(KEY, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                BusyWindow(
                    id = o.optLong("id", i.toLong()),
                    startHour = o.optInt("start", 0).coerceIn(0, 23),
                    endHour = o.optInt("end", 0).coerceIn(1, 24),
                    factor = o.optDouble("factor", 0.1).toFloat().coerceIn(0f, 1f),
                    offOnHoliday = o.optBoolean("offOnHoliday", true),
                    weekdays = o.optJSONArray("weekdays")?.let { a ->
                        (0 until a.length()).map { a.getInt(it) }.toSet()
                    } ?: emptySet(),
                    label = o.optString("label", "")
                )
            }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun save(ctx: Context, windows: List<BusyWindow>) {
        val arr = JSONArray()
        windows.forEach { w ->
            arr.put(JSONObject().apply {
                put("id", w.id)
                put("start", w.startHour)
                put("end", w.endHour)
                put("factor", w.factor.toDouble())
                put("offOnHoliday", w.offOnHoliday)
                put("weekdays", JSONArray(w.weekdays.sorted()))
                put("label", w.label)
            })
        }
        sp(ctx).edit().putString(KEY, arr.toString()).apply()
    }

    fun add(ctx: Context, w: BusyWindow): List<BusyWindow> {
        val cur = load(ctx)
        val withId = if (w.id <= 0L) w.copy(id = System.currentTimeMillis()) else w
        val next = cur + withId
        save(ctx, next)
        return next
    }

    fun remove(ctx: Context, id: Long): List<BusyWindow> {
        val next = load(ctx).filterNot { it.id == id }
        save(ctx, next)
        return next
    }

    fun clear(ctx: Context) = sp(ctx).edit().remove(KEY).apply()

    /**
     * 此刻的繁忙系数（1 = 不受影响；0 = 完全禁止；0.1 = 削减到一成）。
     *
     * @param dayType 当天的日型（工作日/休息日），决定带「节假日停用」的时段是否生效。
     *                多个时段重叠时取**最小的那个系数**（最严格的规则优先）。
     */
    fun factor(ctx: Context, now: Long, dayType: DayType.Info): Double {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)      // Calendar：1=周日 … 7=周六
        val iso = if (dow == java.util.Calendar.SUNDAY) 7 else dow - 1
        var f = 1.0
        for (w in load(ctx)) {
            if (!w.covers(hour, iso)) continue
            if (w.offOnHoliday && dayType.restDay) continue
            f = minOf(f, w.factor.toDouble())
        }
        return f
    }

    /** 此刻是否处于某个「完全禁止」的时段。 */
    fun blocked(ctx: Context, now: Long, dayType: DayType.Info): Boolean = factor(ctx, now, dayType) <= 0.0

    /** 给界面/日志用的一句话描述。 */
    fun describe(w: BusyWindow): String {
        val days = when {
            w.weekdays.isEmpty() -> "每天"
            w.weekdays.size == 7 -> "每天"
            else -> w.weekdays.sorted().joinToString("") { "周${"一二三四五六日"[it - 1]}" }
        }
        val endDesc = if (w.endHour == 24) "24" else "%02d".format(w.endHour)
        val tail = when {
            w.factor <= 0f -> "禁止开口"
            else -> "权重×%.0f%%".format(w.factor * 100)
        }
        val hol = if (w.offOnHoliday) "（节假日不生效）" else ""
        return "$days %02d".format(w.startHour) + ":00–$endDesc:00　$tail$hol" + if (w.label.isNotBlank()) "，${w.label}" else ""
    }
}
