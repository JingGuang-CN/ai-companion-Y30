package com.y30.app.net

import android.content.Context
import android.content.SharedPreferences

/**
 * Token 消耗统计（仪表盘的数据源）。
 *
 * 设计取舍：
 * - **只存 SharedPreferences，不进 Room**。统计数据丢了不心疼，不值得建表和迁移；
 * - 三层分账：**全局累计**（这个 AI 一共吃了多少）、**今日**（跨天自动归零）、
 *   **按用途**（主聊/通话/模型门/L3/记忆/脚本/视觉各自多少）、**按对话**（主聊与通话
 *   带对话 id 时逐对话归集，看哪个对话是吞金兽、最新上下文多大）；
 * - 每条请求独立记账，一次 chatWithThought 里工具循环产生的多轮分别计入。
 *
 * scope 是各客户端已有的 ASCII tag（"MAIN"/"PHONE"/"GATE"/"L3"/"F3"/"MEMSUM"/…），
 * 直接沿用，不再造一套枚举——新用途接进来只要把 tag 传对，仪表盘自动多一行。
 */
object UsageStats {

    private const val FILE = "y30_usage"

    // ==================== 数据模型 ====================

    class Totals(val requests: Long, val prompt: Long, val completion: Long, val hit: Long, val miss: Long) {
        /** 缓存命中率：服务端没给缓存明细时为 null（显示「—」，不当 0% 糊弄人）。 */
        val hitRate: Double?
            get() = if (hit + miss > 0) hit.toDouble() / (hit + miss).toDouble() else null
    }

    class ScopeRow(val scope: String, val totals: Totals)

    /** 一个对话的账目；[lastPrompt] 是最近一次请求的上下文大小（就是“当前占用”）。 */
    class ConvRow(
        val cid: String, val totals: Totals,
        val lastPrompt: Long, val updatedAt: Long
    )

    /** 单日账目（图表数据源）；没有记账的日子 totals 全零，照常占一根零高度的柱。 */
    class DayRow(val date: String, val totals: Totals)

    class Snapshot(
        val today: Totals, val all: Totals,
        val scopes: List<ScopeRow>, val convs: List<ConvRow>,
        /** 近 30 天逐日账目，升序，末位是今天（缺数据的天补零）。 */
        val days: List<DayRow> = emptyList()
    )

    // ==================== 记账 ====================

    /**
     * 记一次请求。任何失败（usage 缺失、存储异常）都静默忽略——
     * 统计是增强功能，绝不能因为它打断聊天。
     */
    fun record(context: Context, scope: String, cid: String, u: LlmUsage) {
        runCatching {
            val p = prefs(context)
            val e = p.edit()
            /** 累加 key 的当前值；所有 bump 共享一次 edit()，apply 原子生效。 */
            fun bump(key: String, delta: Long) {
                if (delta != 0L) e.putLong(key, p.getLong(key, 0) + delta)
            }
            val now = System.currentTimeMillis()

            // 全局累计
            bump("g_n", 1)
            bump("g_p", u.promptTokens)
            bump("g_c", u.completionTokens)
            bump("g_hit", u.cacheHitTokens)
            bump("g_miss", u.cacheMissTokens)
            e.putLong("g_at", now)

            // 今日（跨天自动归零）
            val today = dayKey()
            if (p.getString("d_date", "") != today) {
                e.putString("d_date", today)
                e.putLong("d_n", 0)
                e.putLong("d_p", 0)
                e.putLong("d_c", 0)
                e.putLong("d_hit", 0)
                e.putLong("d_miss", 0)
            }
            bump("d_n", 1)
            bump("d_p", u.promptTokens)
            bump("d_c", u.completionTokens)
            bump("d_hit", u.cacheHitTokens)
            bump("d_miss", u.cacheMissTokens)

            // 按用途（scope = 各客户端已有的 tag）
            val s = "s_${encode(scope)}"
            bump("${s}_n", 1)
            bump("${s}_p", u.promptTokens)
            bump("${s}_c", u.completionTokens)
            bump("${s}_hit", u.cacheHitTokens)
            bump("${s}_miss", u.cacheMissTokens)

            // 按天（近 30 天柱状图的数据源；只留最近 31 天，更早的顺手清掉）
            bumpDay(e, p, today, u)
            pruneOldDays(e, p, today)

            // 按对话（主聊 / 通话带 cid 时）
            val cidEnc = encode(cid)
            if (cidEnc.isNotEmpty()) {
                val k = "c_$cidEnc"
                bump("${k}_n", 1)
                bump("${k}_p", u.promptTokens)
                bump("${k}_c", u.completionTokens)
                bump("${k}_hit", u.cacheHitTokens)
                bump("${k}_miss", u.cacheMissTokens)
                e.putLong("${k}_last", u.promptTokens)
                e.putLong("${k}_at", now)
            }
            e.apply()
        }
    }

    // ==================== 读取 ====================

    /**
     * 某个对话最近一次请求的实测上下文占用（prompt_tokens，账单口径）。
     * 主循环实测调度（TokenScheduler.pickStartMeasured）的读数来源；没有记录返回 0。
     */
    fun lastPromptFor(context: Context, cid: String): Long {
        if (cid.isBlank()) return 0
        return runCatching {
            prefs(context).getLong("c_${encode(cid)}_last", 0)
        }.getOrDefault(0L)
    }

    fun snapshot(context: Context): Snapshot {
        val p = prefs(context)
        val isToday = p.getString("d_date", "") == dayKey()
        val today = if (isToday) Totals(
            p.getLong("d_n", 0), p.getLong("d_p", 0), p.getLong("d_c", 0),
            p.getLong("d_hit", 0), p.getLong("d_miss", 0)
        ) else Totals(0, 0, 0, 0, 0)
        val all = Totals(
            p.getLong("g_n", 0), p.getLong("g_p", 0), p.getLong("g_c", 0),
            p.getLong("g_hit", 0), p.getLong("g_miss", 0)
        )

        val scopes = LinkedHashMap<String, Totals>()
        val convs = LinkedHashMap<String, ConvRow>()
        val dayMap = LinkedHashMap<String, Totals>()
        for ((k, v) in p.all) {
            when {
                k.startsWith("s_") && k.endsWith("_n") -> {
                    // 键格式 s_<enc>_n：剥前缀再剥后缀才是 scope 编码串（decode 后是 ASCII tag）
                    val enc = k.removeSuffix("_n").removePrefix("s_")
                    scopes[enc] = Totals(
                        asLong(v), lng(p, "${enc}_p"), lng(p, "${enc}_c"),
                        lng(p, "${enc}_hit"), lng(p, "${enc}_miss")
                    )
                }
                k.startsWith("c_") && k.endsWith("_n") -> {
                    val enc = k.removeSuffix("_n").removePrefix("c_")
                    convs[enc] = ConvRow(
                        decode(enc),
                        Totals(
                            asLong(v), lng(p, "c_${enc}_p"), lng(p, "c_${enc}_c"),
                            lng(p, "c_${enc}_hit"), lng(p, "c_${enc}_miss")
                        ),
                        lng(p, "c_${enc}_last"), lng(p, "c_${enc}_at")
                    )
                }
                k.startsWith("h_") && k.endsWith("_n") -> {
                    // h_<date>_n → 该日的完整账目
                    val date = k.removeSuffix("_n").removePrefix("h_")
                    val dk = "h_$date"
                    dayMap[date] = Totals(
                        asLong(v), lng(p, "${dk}_p"), lng(p, "${dk}_c"),
                        lng(p, "${dk}_hit"), lng(p, "${dk}_miss")
                    )
                }
            }
        }
        // 近 30 天零填充：没有记账的日子也占位（柱状图 x 轴连续，不至于断轴）
        val days = ArrayList<DayRow>(30)
        val cal = java.util.Calendar.getInstance()
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        repeat(30) {
            val date = fmt.format(cal.time)
            days.add(0, DayRow(date, dayMap[date] ?: Totals(0, 0, 0, 0, 0)))
            cal.add(java.util.Calendar.DAY_OF_MONTH, -1)
        }
        return Snapshot(
            today, all,
            scopes.entries.sortedByDescending { it.value.prompt }.map { ScopeRow(decode(it.key), it.value) },
            convs.values.sortedByDescending { it.updatedAt },
            days
        )
    }

    /** 清零所有统计。对话框里二次确认后才调用。 */
    fun reset(context: Context) {
        runCatching { prefs(context).edit().clear().apply() }
    }

    // ==================== 内部 ====================

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun dayKey(): String =
        java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.getDefault())
            .format(java.util.Date())

    /**
     * SharedPreferences key 只放 ASCII 安全字符；cid / tag 里的中文或特殊字符
     * 逐字符编码成 `uXXXX`，读侧原样展示（解码仅还原常见情形，其余原样显示键）。
     */
    private fun encode(raw: String): String = buildString {
        for (ch in raw) {
            when {
                ch.isLetterOrDigit() || ch == '_' || ch == '-' || ch == '.' -> append(ch)
                else -> append('u').append(ch.code.toString(16))
            }
        }
    }

    /** 编码串还原：`uXXXX` 段解码回字符；无法识别的段原样保留（仅影响展示，不影响记账）。 */
    private fun decode(enc: String): String = Regex("u[0-9a-f]{1,4}").replace(enc) { m ->
        val cp = m.value.substring(1).toIntOrNull(16) ?: return@replace m.value
        cp.toChar().toString()
    }

    private fun lng(p: SharedPreferences, key: String): Long = p.getLong(key, 0)

    private fun asLong(v: Any?): Long = (v as? Number)?.toLong() ?: 0L

    /** 按天记账：key 前缀 `h_<date>_`，与今日/累计同一把 edit 原子生效。 */
    private fun bumpDay(
        e: SharedPreferences.Editor, p: SharedPreferences,
        today: String, u: LlmUsage
    ) {
        val dk = "h_$today"
        fun bumpD(key: String, delta: Long) {
            if (delta != 0L) e.putLong(key, p.getLong(key, 0) + delta)
        }
        bumpD("${dk}_n", 1)
        bumpD("${dk}_p", u.promptTokens)
        bumpD("${dk}_c", u.completionTokens)
        bumpD("${dk}_hit", u.cacheHitTokens)
        bumpD("${dk}_miss", u.cacheMissTokens)
    }

    /** 只留最近 31 天：更早的日账目从同一把 edit 里移除（图表只要 30 天，多留 1 天缓冲）。 */
    private fun pruneOldDays(
        e: SharedPreferences.Editor, p: SharedPreferences,
        today: String
    ) {
        val fmt = java.text.SimpleDateFormat("yyyy-MM-dd", java.util.Locale.US)
        val cal = java.util.Calendar.getInstance()
        cal.add(java.util.Calendar.DAY_OF_MONTH, -31)
        val cutoff = fmt.format(cal.time)
        for (k in p.all.keys) {
            if (k.startsWith("h_") && k.endsWith("_n")) {
                val date = k.removeSuffix("_n").removePrefix("h_")
                if (date < cutoff) {
                    val dk = "h_$date"
                    listOf("_n", "_p", "_c", "_hit", "_miss").forEach { e.remove("$dk$it") }
                }
            }
        }
    }
}
