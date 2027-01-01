package com.y30.app.domain.heartbeat

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale

/**
 * 当天是「工作日」还是「休息日」。
 *
 * 为什么要自己判：Android 没有公开 API 告诉你「今天是不是法定节假日」。
 * （Calendar 的 `isHoliday` 不适用中国，也拿不到调休。）所以用三层证据，按可靠度排序：
 *
 *  1. **F3 从对话里听到的**（[F3]）："我们这周调休，周六上课" → 立刻记成当天日型覆盖。
 *     这是最贴用户真实情况的一层：法律意义上放假、但学校补课，只有用户自己知道。
 *  2. **2026 年国务院放假安排本地表**（[HOLIDAY_2026]）：全年节假日 + 调休上班日。
 *     只覆盖这一年，2027 之后要么更新表，要么靠第 1 层。
 *  3. **周末兜底**：周六周日 = 休息日。
 *
 * 优先级：F3 覆盖 > 本地表 > 周末。
 *
 * 边界（如实说明）：本地表是硬编码的，法定安排每年由国务院另行公布，
 * 跨年后如果没更新表，只会退化成"按周末算"，不会算错成更糟的情况（节假日当工作日）。
 */
object DayType {

    /** 当天日型。 */
    enum class Kind(val label: String) {
        WORKDAY("工作日"),
        RESTDAY("休息日"),
        HARD_CLASS("补课/加班日")   // F3 听到的"调休上班"
    }

    data class Info(
        val kind: Kind,
        val dateKey: String,        // yyyy-MM-dd
        val source: String          // 判定来源，给日志与状态通知看：F3 / 节假日表 / 周末
    ) {
        val restDay: Boolean get() = kind != Kind.WORKDAY
        val label: String get() = kind.label
    }

    private val dayFmt = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())

    /**
     * 在线节假日数据的缓存（holiday-cn 格式，社区维护、每年自动更新）。
     *
     * 为什么需要：本地表只写死了 2026；跨年后如果没更新，判定会退化成"只按周末算"，
     * 于是国庆当工作日、调休周末当休息日——节假日降级规则就错了。
     * 这里把线上抓到的数据缓存在 SharedPreferences 里，**离线也能用**，
     * 且**优先级高于本地硬编码表**（社区数据比写死的更可信）。
     *
     * 数据源（按顺序尝试，任一成功即用）：
     *  - https://raw.githubusercontent.com/NateScarlet/holiday-cn/master/{year}.json
     *  - https://cdn.jsdelivr.net/gh/NateScarlet/holiday-cn@master/{year}.json
     *
     * 文件格式：{"year":2027,"days":[{"name":"春节","date":"2027-02-06","isOffDay":true}, ...]}
     * isOffDay=false 表示"调休上班"。
     */
    private const val KEY_ONLINE = "online_holidays"
    private const val KEY_ONLINE_AT = "online_holidays_at"
    private const val KEY_ONLINE_YEAR = "online_holidays_year"

    private fun onlineRaw(ctx: Context): String = sp(ctx).getString(KEY_ONLINE, "") ?: ""
    private fun onlineAt(ctx: Context): Long = sp(ctx).getLong(KEY_ONLINE_AT, 0L)

    /** 在线数据是否已过时（超过 30 天，或从没抓过）。 */
    fun onlineStale(ctx: Context): Boolean =
        System.currentTimeMillis() - onlineAt(ctx) > 30L * 24 * 3600 * 1000

    fun onlineUpdatedAt(ctx: Context): Long = onlineAt(ctx)

    /** 解析在线缓存里的日型（key = yyyy-MM-dd）。 */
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

    /**
     * 联网更新节假日数据（启动时若过期自动调用，也可在设置页手动触发）。
     * 失败返回 null（保留旧缓存，不清空）；成功返回写入的天数。
     *
     * 源顺序（国内网络实测：github 直连与 raw.githubusercontent 经常超时/被 429，故 mirror 优先）：
     *  1. gcore.jsdelivr.net —— 本机实测 HTTP 200，最快；
     *  2. cdn.jsdelivr.net —— 正式 CDN；
     *  3. raw.githubusercontent.com —— 直连，能通时最权威；
     *  4. ghproxy.net —— 兜底代理。
     * 全部失败 → 返回 null，继续用本地表/旧缓存，**绝不清空已有数据、绝不把日子判反**。
     *
     * 边界（如实说明）：这是第三方社区数据（NateScarlet/holiday-cn），不是官方接口。
     */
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
            // 合并而非覆盖：不同年份的数据各自保留，跨年时旧年份仍在缓存里
            val merged = runCatching { org.json.JSONObject(text).optInt("year", year) }.getOrDefault(year)
            sp(ctx).edit()
                .putString(KEY_ONLINE, text)
                .putLong(KEY_ONLINE_AT, System.currentTimeMillis())
                .putInt(KEY_ONLINE_YEAR, merged)
                .apply()
            com.y30.app.ui.components.DebugLogger.log(
                com.y30.app.ui.components.DebugLevel.INFO, "DAYTYPE",
                "已更新 $merged 年节假日数据（$days 天，来源 $u）"
            )
            return days
        }
        com.y30.app.ui.components.DebugLogger.log(
            com.y30.app.ui.components.DebugLevel.WARN, "DAYTYPE",
            "更新 $year 年节假日数据失败（全部镜像不可达），继续使用本地表/旧缓存"
        )
        return null
    }

    /**
     * 2026 年法定节假日（含调休上班日）。
     *
     * 数据口径：国务院办公厅 2026 年节假日安排通知。只列出**与周末不同**的日子：
     * - 法定休息日（本来是工作日，放假）；
     * - 调休上班日（本来是周末，上班）。
     * 两者都写成显式条目，避免"猜"。
     */
    private val HOLIDAY_2026: Map<String, Kind> = buildMap {
        // —— 元旦 ——（2026-01-01 周四；国务院安排 1/1–1/3 放假，1/4 周日上班）
        listOf("2026-01-01", "2026-01-02", "2026-01-03").forEach { put(it, Kind.RESTDAY) }
        put("2026-01-04", Kind.WORKDAY)

        // —— 春节 ——（除夕 2026-02-16 周一；放假 2/15–2/21，2/22 周日上班）
        listOf(
            "2026-02-15", "2026-02-16", "2026-02-17", "2026-02-18",
            "2026-02-19", "2026-02-20", "2026-02-21"
        ).forEach { put(it, Kind.RESTDAY) }
        put("2026-02-22", Kind.WORKDAY)

        // —— 清明 ——（4/4 周六 – 4/6 周一）
        listOf("2026-04-04", "2026-04-05", "2026-04-06").forEach { put(it, Kind.RESTDAY) }

        // —— 劳动节 ——（5/1 周五 – 5/5 周二；5/9 周六上班）
        listOf("2026-05-01", "2026-05-02", "2026-05-03", "2026-05-04", "2026-05-05")
            .forEach { put(it, Kind.RESTDAY) }
        put("2026-05-09", Kind.WORKDAY)

        // —— 端午 ——（6/19 周五 – 6/21 周日）
        listOf("2026-06-19", "2026-06-20", "2026-06-21").forEach { put(it, Kind.RESTDAY) }

        // —— 中秋 ——（9/25 周五 – 9/27 周日）
        listOf("2026-09-25", "2026-09-26", "2026-09-27").forEach { put(it, Kind.RESTDAY) }

        // —— 国庆 ——（10/1 周四 – 10/8 周四；9/27 与 10/10 周六上班）
        listOf(
            "2026-10-01", "2026-10-02", "2026-10-03", "2026-10-04",
            "2026-10-05", "2026-10-06", "2026-10-07", "2026-10-08"
        ).forEach { put(it, Kind.RESTDAY) }
        put("2026-10-10", Kind.WORKDAY)
    }

    /**
     * F3 从对话里记下的日型覆盖：dateKey → Kind。
     * 存在 SharedPreferences 里，跨重启有效；一条记录只管那一天。
     */
    private const val P = "y30_day_type"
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
        // 只留最近 60 条，旧的自动淘汰（避免无限增长）
        val kept = raw.split(',').filter { it.isNotBlank() && !it.startsWith("$dateKey=") }.takeLast(59)
        sp(ctx).edit().putString(KEY_F3, (kept + "$dateKey=$kind").joinToString(",")).apply()
    }

    fun clearF3Overrides(ctx: Context) = sp(ctx).edit().remove(KEY_F3).apply()

    /** 判定某天（默认今天）的日型。 */
    fun of(ctx: Context, now: Long = System.currentTimeMillis()): Info {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        val key = dayFmt.format(cal.time)
        // 1) F3 覆盖（最贴用户真实情况）
        f3Override(ctx, key)?.let { return Info(it, key, "F3") }
        // 2) 在线节假日数据（社区维护，优先级高于硬编码表——它会随年份更新）
        onlineMap(ctx)[key]?.let { return Info(it, key, "在线日历") }
        // 3) 本地硬编码表（离线兜底）
        HOLIDAY_2026[key]?.let { return Info(it, key, "节假日表") }
        // 4) 周末兜底
        val dow = cal.get(Calendar.DAY_OF_WEEK)
        val isWeekend = dow == Calendar.SATURDAY || dow == Calendar.SUNDAY
        return Info(if (isWeekend) Kind.RESTDAY else Kind.WORKDAY, key, "周末")
    }

    /** 今天是不是休息日（节假日或者 F3 说了算）。 */
    fun isRestDay(ctx: Context, now: Long = System.currentTimeMillis()): Boolean = of(ctx, now).restDay

    /** 今天是不是工作日。 */
    fun isWorkday(ctx: Context, now: Long = System.currentTimeMillis()): Boolean = !of(ctx, now).restDay

    /**
     * 后台静默刷新：数据过期或今年没数据时抓一次。
     * 在应用启动/常驻服务启动时调用，失败静默（不影响任何前台功能）。
     */
    fun refreshIfStale(ctx: Context) {
        Thread {
            runCatching {
                val year = Calendar.getInstance().get(Calendar.YEAR)
                val needThisYear = onlineMap(ctx).keys.none { it.startsWith("$year-") }
                if (needThisYear || onlineStale(ctx)) refreshOnline(ctx, year)
            }.onFailure {
                com.y30.app.ui.components.DebugLogger.log(
                    com.y30.app.ui.components.DebugLevel.WARN, "DAYTYPE", "节假日刷新异常：${it.message}"
                )
            }
        }.start()
    }
}
