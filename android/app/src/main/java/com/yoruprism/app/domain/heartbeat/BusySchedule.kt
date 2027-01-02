package com.yoruprism.app.domain.heartbeat

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class BusyWindow(
    val id: Long,
    val startHour: Int,
    val endHour: Int,
    val factor: Float = 0.1f,
    val offOnHoliday: Boolean = true,
    val weekdays: Set<Int> = emptySet(),
    val label: String = ""
) {
    fun covers(hour: Int): Boolean = when {
        startHour == endHour -> false
        startHour < endHour -> hour in startHour until endHour
        else -> hour >= startHour || hour < endHour
    }

    fun covers(hour: Int, dayOfWeekIso: Int): Boolean {
        if (weekdays.isNotEmpty() && dayOfWeekIso !in weekdays) return false
        return covers(hour)
    }
}

object BusySchedule {

    private const val P = "yoruprism_busy_schedule"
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

    fun factor(ctx: Context, now: Long, dayType: DayType.Info): Double {
        val cal = java.util.Calendar.getInstance().apply { timeInMillis = now }
        val hour = cal.get(java.util.Calendar.HOUR_OF_DAY)
        val dow = cal.get(java.util.Calendar.DAY_OF_WEEK)
        val iso = if (dow == java.util.Calendar.SUNDAY) 7 else dow - 1
        var f = 1.0
        for (w in load(ctx)) {
            if (!w.covers(hour, iso)) continue
            if (w.offOnHoliday && dayType.restDay) continue
            f = minOf(f, w.factor.toDouble())
        }
        return f
    }

    fun blocked(ctx: Context, now: Long, dayType: DayType.Info): Boolean = factor(ctx, now, dayType) <= 0.0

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
