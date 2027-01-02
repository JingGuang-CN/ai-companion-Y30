package com.yoruprism.app.domain.heartbeat

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

object DayType {

    enum class Kind(val label: String) {
        WORKDAY("工作日"),
        RESTDAY("休息日"),
        HARD_CLASS("补课/加班日")
    }

    data class Info(
        val kind: Kind,
        val dateKey: String,        // yyyy-MM-dd
        val source: String
    ) {
        val restDay: Boolean get() = kind != Kind.WORKDAY
        val label: String get() = kind.label
    }

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    private const val KEY_ONLINE = "online_holidays"
    private const val KEY_ONLINE_AT = "online_holidays_at"
    private const val KEY_ONLINE_YEAR = "online_holidays_year"

    private fun onlineRaw(ctx: Context): String = sp(ctx).getString(KEY_ONLINE, "") ?: ""
    private fun onlineAt(ctx: Context): Long = sp(ctx).getLong(KEY_ONLINE_AT, 0L)

    fun onlineStale(ctx: Context): Boolean =
        System.currentTimeMillis() - onlineAt(ctx) > 30L * 24 * 3600 * 1000

    fun onlineUpdatedAt(ctx: Context): Long = onlineAt(ctx)

    private fun onlineMap(ctx: Context): Map<String, Kind> {
        val raw = onlineRaw(ctx)
        if (raw.isBlank()) return emptyMap()
        return runCatching {
            val days = org.json.JSONObject(raw).optJSONArray("days") ?: return emptyMap()
            buildMap {
                for (i in 0 until days.length()) {
                    val d = days.getJSONObject(i)
                    val date = d.optString("date")
                    if (date.isBlank()) continue
                    put(date, if (d.optBoolean("isOffDay", false)) Kind.RESTDAY else Kind.WORKDAY)
                }
            }
        }.getOrDefault(emptyMap())
    }

    fun refreshOnline(ctx: Context, year: Int = Calendar.getInstance().get(Calendar.YEAR)): Int? {
        val mirrors = listOf(
            "https://gcore.jsdelivr.net/gh/NateScarlet/holiday-cn@master/$year.json",
            "https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master/$year.json",
            "https://raw.githubusercontent.com/NateScarlet/holiday-cn/master/$year.json",
            "https://ghproxy.net/https://raw.githubusercontent.com/NateScarlet/holiday-cn/master/$year.json",
            "https://gcore.jsdelivr.net/gh/NateScarlet/holiday-cn@master/${year - 1}.json",
            "https://gcore.jsdelivr.net/gh/NateScarlet/holiday-cn@master/${year + 1}.json"
        )
        for (u in mirrors) {
            val text = runCatching {
                val conn = java.net.URL(u).openConnection() as java.net.HttpURLConnection
                conn.connectTimeout = 6_000
                conn.readTimeout = 10_000
                conn.requestMethod = "GET"
                if (conn.responseCode !in 200..299) return@runCatching null
                conn.inputStream.bufferedReader().use { it.readText() }
            }.getOrNull() ?: continue
            val days = runCatching { org.json.JSONObject(text).optJSONArray("days")?.length() ?: 0 }
                .getOrDefault(0)
            if (days <= 0) continue
            val merged = runCatching { org.json.JSONObject(text).optInt("year", year) }.getOrDefault(year)
            sp(ctx).edit()
                .putString(KEY_ONLINE, text)
                .putLong(KEY_ONLINE_AT, System.currentTimeMillis())
                .putInt(KEY_ONLINE_YEAR, merged)
                .apply()
            com.yoruprism.app.ui.components.DebugLogger.log(
                com.yoruprism.app.ui.components.DebugLevel.INFO, "DAYTYPE",
                "已更新 $merged 年节假日数据（$days 天，来源 $u）"
            )
            return days
        }
        com.yoruprism.app.ui.components.DebugLogger.log(
            com.yoruprism.app.ui.components.DebugLevel.WARN, "DAYTYPE",
            "更新 $year 年节假日数据失败（全部镜像不可达），继续使用本地表/旧缓存"
        )
        return null
    }

    private val HOLIDAY_2026: Map<String, Kind> = buildMap {
        listOf("2026-01-01", "2026-01-02", "2026-01-03").forEach { put(it, Kind.RESTDAY) }
        put("2026-01-04", Kind.WORKDAY)

        listOf(
            "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18",
            "2026-02-19", "2026-02-20", "2026-02-21"
        ).forEach { put(it, Kind.RESTDAY) }
        put("2026-02-22", Kind.WORKDAY)

        listOf("2026-04-04", "2026-04-05", "2026-04-06").forEach { put(it, Kind.RESTDAY) }

        listOf("2026-05-01", "2026-05-02", "2026-05-03", "2026-05-04", "2026-05-05")
            .forEach { put(it, Kind.RESTDAY) }
        put("2026-05-09", Kind.WORKDAY)

        listOf("2026-06-19", "2026-06-20", "2026-06-21").forEach { put(it, Kind.RESTDAY) }

        listOf("2026-09-25", "2026-09-26", "2026-09-27").forEach { put(it, Kind.RESTDAY) }

        listOf(
            "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04",
            "2026-10-05", "2026-10-06", "2026-10-07", "2026-10-08"
        ).forEach { put(it, Kind.RESTDAY) }
        put("2026-10-10", Kind.WORKDAY)
    }

    private const val P = "yoruprism_day_type"
    private const val KEY_F3 = "f3_overrides"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    fun f3Override(ctx: Context, dateKey: String): Kind? {
        val raw = sp(ctx).getString(KEY_F3, null) ?: return null
        val m = raw.split(',').lastOrNull { it.startsWith("$dateKey=") } ?: return null
        val v = m.substringAfter('=')
        return runCatching { Kind.valueOf(v) }.getOrNull()
    }

    fun setF3Override(ctx: Context, dateKey: String, kind: Kind) {
        val raw = sp(ctx).getString(KEY_F3, null) ?: ""
        val kept = raw.split(',').filter { it.isNotBlank() && !it.startsWith("$dateKey=") }.takeLast(59)
        sp(ctx).edit().putString(KEY_F3, (kept + "$dateKey=$kind").joinToString(",")).apply()
    }

    fun clearF3Overrides(ctx: Context) = sp(ctx).edit().remove(KEY_F3).apply()

    fun of(ctx: Context, now: Long = System.currentTimeMillis()): Info {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val key = dayFmt.format(cal.time)
        f3Override(ctx, key)?.let { return Info(it, key, "F3") }
        onlineMap(ctx)[key]?.let { return Info(it, key, "在线日历") }
        HOLIDAY_2026[key]?.let { return Info(it, key, "节假日表") }
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
        return Info(if (isWeekend) Kind.RESTDAY else Kind.WORKDAY, key, "周末")
    }

    fun isRestDay(ctx: Context, now: Long = System.currentTimeMillis()): Boolean = of(ctx, now).restDay

    fun isWorkday(ctx: Context, now: Long = System.currentTimeMillis()): Boolean = !of(ctx, now).restDay

    fun refreshIfStale(ctx: Context) {
        Thread {
            runCatching {
                val year = Calendar.getInstance().get(Calendar.YEAR)
                val needThisYear = onlineMap(ctx).keys.none { it.startsWith("$year-") }
                if (needThisYear || onlineStale(ctx)) refreshOnline(ctx, year)
            }.onFailure {
                com.yoruprism.app.ui.components.DebugLogger.log(
                    com.yoruprism.app.ui.components.DebugLevel.WARN, "DAYTYPE", "节假日刷新异常：${it.message}"
                )
            }
        }.start()
    }
}
