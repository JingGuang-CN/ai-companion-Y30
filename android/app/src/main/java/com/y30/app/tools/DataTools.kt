package com.y30.app.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.database.Cursor
import android.provider.CallLog
import android.provider.CalendarContract
import android.provider.ContactsContract
import android.provider.Telephony
import androidx.core.content.ContextCompat
import com.y30.app.data.Y30Params
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * 「数据工具」：把用户已授权读取的数据（联系人/日历/短信彩信/通话记录/应用列表）
 * 查询成一行行文本，供 AI 直接读取。
 *
 * 安全边界：每个查询都用 [require] 先校验对应运行时权限；未授权返回明确提示而非报错。
 * 边界（防失控）：每类最多返回前 [limit] 条、每条用 [maxLen] 截断，避免一次灌给模型过多 token。
 * 这两个边界值来自「设置 → 参数调整」，默认值与改造前一致（30 条 / 120 字）。
 */
object DataTools {

    /** 每类数据最多返回多少条（「设置 → 参数调整」）。 */
    private fun rowLimit(context: Context): Int = Y30Params.int(context, Y30Params.DATA_LIMIT)

    /** 每条数据最多保留多少字（「设置 → 参数调整」）。 */
    private fun maxLen(context: Context): Int = Y30Params.int(context, Y30Params.DATA_ITEM_CHARS)

    /** 未授予权限时返回明确提示，授予则返回 null。 */
    private fun require(context: Context, permission: String): String? =
        if (ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED) {
            null
        } else {
            "（未授予「${labelOf(permission)}」权限，无法读取。请到 设置 → 辅助·权限 授权后再试）"
        }

    /** 联系人名称与号码。 */
    fun contacts(context: Context): String {
        require(context, Manifest.permission.READ_CONTACTS)?.let { return it }
        val limit = rowLimit(context)
        val sb = StringBuilder("通讯录（前 $limit 条）：\n")
        var n = 0
        val cursor: Cursor? = try {
            context.contentResolver.query(
                ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
                arrayOf(
                    ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME,
                    ContactsContract.CommonDataKinds.Phone.NUMBER
                ),
                null, null,
                "${ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME} ASC"
            )
        } catch (_: Exception) { null }
        cursor?.use { c ->
            while (c.moveToNext() && n < limit) {
                val name = c.getString(0) ?: "?"
                val num = c.getString(1) ?: ""
                sb.append("· $name：$num\n")
                n++
            }
        }
        return sb.toString().trim().ifEmpty { "（通讯录里没有可读的联系人条目）" }
    }

    /** 近期日历日程（今天起未来一周内）。 */
    fun calendar(context: Context): String {
        require(context, Manifest.permission.READ_CALENDAR)?.let { return it }
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val start = System.currentTimeMillis()
        val end = start + 7L * 24 * 3600 * 1000
        val limit = rowLimit(context)
        val sb = StringBuilder("未来 7 天日程（前 $limit 条）：\n")
        var n = 0
        val cursor: Cursor? = try {
            context.contentResolver.query(
                CalendarContract.Events.CONTENT_URI,
                arrayOf(
                    CalendarContract.Events.TITLE,
                    CalendarContract.Events.DTSTART
                ),
                "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ?",
                arrayOf(start.toString(), end.toString()),
                "${CalendarContract.Events.DTSTART} ASC"
            )
        } catch (_: Exception) { null }
        cursor?.use { c ->
            while (c.moveToNext() && n < limit) {
                val title = c.getString(0)?.take(maxLen(context)) ?: "（无标题）"
                val at = fmt.format(Date(c.getLong(1)))
                sb.append("· [$at] $title\n")
                n++
            }
        }
        return sb.toString().trim().ifEmpty { "（未来 7 天没有日程安排）" }
    }

    /** 最近收到的短信/彩信。 */
    fun sms(context: Context): String {
        require(context, Manifest.permission.READ_SMS)?.let { return it }
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val limit = rowLimit(context)
        val sb = StringBuilder("最近短信/彩信（前 $limit 条）：\n")
        var n = 0
        val cursor: Cursor? = try {
            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                arrayOf(
                    Telephony.Sms.Inbox.ADDRESS,
                    Telephony.Sms.Inbox.BODY,
                    Telephony.Sms.Inbox.DATE
                ),
                null, null,
                "${Telephony.Sms.Inbox.DATE} DESC"
            )
        } catch (_: Exception) { null }
        cursor?.use { c ->
            while (c.moveToNext() && n < limit) {
                val from = c.getString(0) ?: "?"
                val body = (c.getString(1) ?: "").replace('\n', ' ').take(maxLen(context))
                val at = fmt.format(Date(c.getLong(2)))
                sb.append("· [$at] $from：$body\n")
                n++
            }
        }
        return sb.toString().trim().ifEmpty { "（收件箱里没有可读短信）" }
    }

    /** 最近通话记录。 */
    fun callLog(context: Context): String {
        require(context, Manifest.permission.READ_CALL_LOG)?.let { return it }
        val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
        val limit = rowLimit(context)
        val sb = StringBuilder("最近通话（前 $limit 条）：\n")
        var n = 0
        val cursor: Cursor? = try {
            context.contentResolver.query(
                CallLog.Calls.CONTENT_URI,
                arrayOf(
                    CallLog.Calls.NUMBER,
                    CallLog.Calls.CACHED_NAME,
                    CallLog.Calls.TYPE,
                    CallLog.Calls.DATE,
                    CallLog.Calls.DURATION
                ),
                null, null,
                "${CallLog.Calls.DATE} DESC"
            )
        } catch (_: Exception) { null }
        cursor?.use { c ->
            while (c.moveToNext() && n < limit) {
                val num = c.getString(0) ?: "?"
                val name = c.getString(1) ?: ""
                val type = when (c.getInt(2)) {
                    CallLog.Calls.INCOMING_TYPE -> "来电"
                    CallLog.Calls.OUTGOING_TYPE -> "去电"
                    CallLog.Calls.MISSED_TYPE -> "未接"
                    else -> "其他"
                }
                val at = fmt.format(Date(c.getLong(3)))
                val dur = c.getLong(4)
                sb.append("· [$at] $type ${if (name.isNotBlank()) "$name（$num）" else num} ${dur}s\n")
                n++
            }
        }
        return sb.toString().trim().ifEmpty { "（没有可读的通话记录）" }
    }

    /** 已安装的应用列表（含可直接启动的桌面应用）。 */
    fun apps(context: Context): String {
        val pm = context.packageManager
        val intent = android.content.Intent(android.content.Intent.ACTION_MAIN).addCategory(android.content.Intent.CATEGORY_LAUNCHER)
        val resolvers = try { pm.queryIntentActivities(intent, 0) } catch (_: Exception) { emptyList() }
        val names = resolvers
            .take(200)
            .mapNotNull { it.loadLabel(pm)?.toString() }
            .distinct()
        return if (names.isEmpty()) "（没有可读的应用列表）" else "已安装应用（前 200 个）：\n" + names.joinToString("、")
    }

    /**
     * 查询某个城市的当前天气（联网，Open-Meteo，免 API key）。
     * 两步：先按城市中文名解析经纬度，再查该经纬度的实时天气。
     * 纯网络功能，不需要任何本地权限；解析/网络失败都返回明确提示，绝不编造。
     */
    fun weather(context: Context, city: String = ""): String {
        val cityName = city.trim()
        if (cityName.isBlank()) {
            return "（缺少城市名。请让用户告诉你要查询哪个城市的天气，例如「北京」「广州」，再调用 get_weather(city=城市名)）"
        }
        val geo = geocode(cityName)
            ?: return "（未能解析城市『$cityName』，请确认城市中文名是否正确，或设备是否联网）"
        val (name, lat, lon) = geo
        val w = currentWeather(lat, lon)
            ?: return "（查询『$name』天气失败：可能设备未联网，或天气服务不可达）"
        return buildString {
            append("『$name』当前天气：")
            append("温度 ${w.temperature}℃，体感 ${w.feelsLike}℃，${w.wx}；")
            append("相对湿度 ${w.humidity}%，风速 ${w.windSpeed} km/h，风向 ${w.windDir}°；")
            append("观测时间 ${w.time}。若要更多天预报可再询问。")
        }
    }

    /** Open-Meteo geocoding：城市中文名 → (展示名, 纬度, 经度)。失败返回 null。 */
    private fun geocode(city: String): Triple<String, Double, Double>? {
        val url = "https://geocoding-api.open-meteo.com/v1/search" +
            "?name=${urlenc(city)}&count=1&language=zh&format=json"
        val body = httpGet(url) ?: return null
        return try {
            val results = Json.parseToJsonElement(body).jsonObject["results"]?.jsonArray ?: return null
            if (results.isEmpty()) return null
            val r = results[0].jsonObject
            val name = r["name"]?.jsonPrimitive?.content ?: city
            val lat = r["latitude"]?.jsonPrimitive?.content?.toDouble() ?: return null
            val lon = r["longitude"]?.jsonPrimitive?.content?.toDouble() ?: return null
            Triple(name, lat, lon)
        } catch (_: Exception) {
            null
        }
    }

    /** 某个经纬度的当前天气。失败返回 null。 */
    private fun currentWeather(lat: Double, lon: Double): WeatherInfo? {
        val url = "https://api.open-meteo.com/v1/forecast" +
            "?latitude=$lat&longitude=$lon&timezone=auto" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,weather_code,wind_speed_10m,wind_direction_10m"
        val body = httpGet(url) ?: return null
        return try {
            val cur = Json.parseToJsonElement(body).jsonObject["current"]?.jsonObject ?: return null
            WeatherInfo(
                temperature = cur["temperature_2m"]?.jsonPrimitive?.content ?: "?",
                feelsLike = cur["apparent_temperature"]?.jsonPrimitive?.content ?: "?",
                humidity = cur["relative_humidity_2m"]?.jsonPrimitive?.content ?: "?",
                windSpeed = cur["wind_speed_10m"]?.jsonPrimitive?.content ?: "?",
                windDir = cur["wind_direction_10m"]?.jsonPrimitive?.content ?: "?",
                wx = wxDesc(cur["weather_code"]?.jsonPrimitive?.content?.toIntOrNull() ?: -1),
                time = (cur["time"]?.jsonPrimitive?.content ?: "").substringAfterLast("T", "").take(5)
            )
        } catch (_: Exception) {
            null
        }
    }

    private fun httpGet(url: String): String? {
        return try {
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.connectTimeout = 10_000
            conn.readTimeout = 10_000
            conn.requestMethod = "GET"
            if (conn.responseCode < 200 || conn.responseCode >= 300) null
            else conn.inputStream.bufferedReader().use { it.readText() }
        } catch (_: Exception) {
            null
        }
    }

    private fun urlenc(s: String): String = URLEncoder.encode(s, "UTF-8")

    /** Open-Meteo WMO weather code → 中文天气现象。 */
    private fun wxDesc(code: Int): String = when (code) {
        0 -> "晴"
        1 -> "大致晴朗"
        2 -> "多云"
        3 -> "阴"
        45, 48 -> "雾"
        51, 53, 55 -> "毛毛雨"
        56, 57 -> "冻毛毛雨"
        61, 63, 65 -> "雨"
        66, 67 -> "冻雨"
        71, 73, 75 -> "雪"
        77 -> "米雪"
        80, 81, 82 -> "阵雨"
        85, 86 -> "阵雪"
        95 -> "雷暴"
        96, 99 -> "雷暴（伴冰雹）"
        else -> "未知天气现象（代码 $code）"
    }

    private data class WeatherInfo(
        val temperature: String,
        val feelsLike: String,
        val humidity: String,
        val windSpeed: String,
        val windDir: String,
        val wx: String,
        val time: String
    )

    private fun labelOf(permission: String): String = when (permission) {
        Manifest.permission.READ_CONTACTS -> "通讯录"
        Manifest.permission.READ_CALENDAR -> "日历"
        Manifest.permission.READ_SMS -> "短信/彩信"
        Manifest.permission.READ_CALL_LOG -> "通话记录"
        else -> permission
    }
}