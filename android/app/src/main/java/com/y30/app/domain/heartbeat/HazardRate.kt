package com.y30.app.domain.heartbeat

import android.content.Context
import com.y30.app.data.Y30Params

/**
 * 第一道门：危险率 λ（每秒的"此刻想开口"强度）。
 *
 * ## 口径（2026-10 用户拍板，取代早期"5×K^强度"的面积锚定）
 *
 * 1. **总量**：每天 F 句，F ∈ [5, 50]，按关系 K 在区间内插值（[DailyQuota.target]）。
 *    关系再冷也不低于 5，再好也不高于 50。
 * 2. **日内形状**：由 [TimeWeights] 的 24 段权重曲线决定（早高峰、晚饭后最活跃、深夜打压），
 *    再乘 **繁忙时段的削减系数**（[BusySchedule]，默认 ×0.1，可设禁止）。
 * 3. **欠账回补**：繁忙时段里几乎不花额度，出了这段就按"落后理想进度"回补 ——
 *    这就是"50 句被平摊到剩下那几个小时"。
 * 4. **连发退让**：连发未回 n 条时压瞬时概率（不刷屏），但**不许把日均压到 5 句以下**。
 * 5. **昼夜**：复用 Ω(t) 做一层平滑，但它已经被 24 段权重曲线覆盖，故权重很轻。
 *
 * 所有状态都在 [HeartbeatPrefs] / [DailyQuota] 里持久化，进程被杀不丢。
 */
object HazardRate {

    /** 一次采样的中间量，既用于抽签，也用于日志（可观测）。 */
    data class Sample(
        val lambdaPerSec: Double,   // 瞬时危险率（次/秒）
        val pTick: Float,           // 本次心跳 tick 抽中的概率
        val freqPerDay: Double,     // 该 K 下的每日额度 F（句/天）
        val idleHours: Double,      // 静置时长 Δ（小时）
        val n: Int,                 // 未回条数
        val shape: Shape? = null    // 曲线形状（峰值/距峰），供状态展示
    )

    /** 形状函数里「抬头」一项的幂次（决定爬坡陡缓）。 */
    private const val SHAPE_POW = 1.6

    /** 采样结果里额外带出的「曲线形状」信息，供心跳状态通知/日志解释「为什么是现在这个数」。 */
    data class Shape(
        val peakPTick: Float,        // 一天内曲线最高处的本拍概率（峰值，纯形状决定）
        val hoursToPeak: Double,     // 按当前静置时长，还要多久爬到峰值（已过峰则为 0）
        val atPeak: Boolean
    )

    /**
     * 采样一次危险率。
     *
     * @param cid        对话 id：K / 心情 / 额度 / 节奏参数全部取该对话自己的那份（P3 起按对话隔离）
     * @param now        当前时间（epoch 毫秒）
     * @param lastContact 距上次「任何人说话」的时间锚（= max(用户最后发言, AI 最后主动)）
     * @param n          连发未回条数（末尾连续 assistant 消息）
     * @param tickSec    心跳间隔（秒）
     */
    fun sample(ctx: Context, cid: String, now: Long, lastContact: Long, n: Int, tickSec: Float): Sample {
        DailyQuota.rollIfNewDay(ctx, cid)

        val k = HeartbeatPrefs.k(ctx, cid).toDouble()
        val mood = HeartbeatPrefs.mood(ctx, cid).toDouble()
        val retire = Y30Params.floatFor(ctx, cid, Y30Params.HB_RETIRE).toDouble()
        val reopen = Y30Params.floatFor(ctx, cid, Y30Params.HB_REOPEN).toDouble()
        val peakHours = Y30Params.floatFor(ctx, cid, Y30Params.HB_PEAK_HOURS).toDouble().coerceAtLeast(0.1)

        val tauSec = peakHours * 3600.0
        val xDay = 86400.0 / tauSec
        val c = 0.03 * reopen
        val idleSec = (now - lastContact).coerceAtLeast(0L) / 1000.0
        val x = idleSec / tauSec

        val shape = shape(x, c)
        val z = integrate(xDay, c).coerceAtLeast(1e-6)

        // —— 1) 总量：今天该说多少句 ——
        val f = DailyQuota.target(ctx, cid, k.toFloat())

        // —— 2) 日内权重：时间曲线 × 繁忙时段（繁忙时段不改好感度，只削这一刻的权重）——
        val hourW = TimeWeights.at(ctx, now)
        val dayType = DayType.of(ctx, now)
        val busyF = BusySchedule.factor(ctx, now, dayType)
        val weight = hourW * busyF

        // 权重为 0（用户把这一小时关了，或落在"禁止"的繁忙时段）→ 完全不开口，
        // 但把"本应说的量"记成欠账，等权重恢复后回补。
        if (weight <= 0.0) {
            accrueDebt(ctx, cid, now, f)
            return Sample(0.0, 0f, f, idleSec / 3600.0, n, Shape(0f, 0.0, true))
        }

        // —— 3) 欠账回补：实际进度落后于"理想进度"多少 ——
        val ideal = DailyQuota.idealSpentByNow(ctx, cid, now)          // 0~1
        val targetSpent = f * ideal
        val actualSpent = DailyQuota.spent(ctx, cid)
        val behind = (targetSpent - actualSpent).coerceAtLeast(0.0)   // 落后多少句
        val catchUp = if (behind > 0.05) 1.0 + minOf(behind / 2.0, 2.0) else 1.0  // 最多 3 倍加速追

        // —— 4) 连发退让：几何衰减但保底 ——
        val retireFactor = Math.pow(
            1.0 / (1.0 + retire * 0.5),
            (n - 1).coerceAtLeast(0).toDouble()
        ).coerceAtLeast(0.25)

        // —— 5) 情绪与昼夜（曲线已含昼夜，这里只做轻量修正）——
        val moodFactor = (1.0 + mood).coerceIn(0.2, 2.0)

        // 归一化：权重曲线全天的积分为 Σw；用 f 句/天 × 当前权重 ÷ 全天权重和 ≈ 这一小时该说的句数/小时
        val wSum = TimeWeights.load(ctx).sum().toDouble().coerceAtLeast(1e-6)
        // 每天 86400 秒，把"这一天该说的 f 句"按权重分到当前这一小时
        val perHourRate = f * weight / wSum            // 句/小时（满权重时）
        val lambdaPerSec = (perHourRate / 3600.0) * catchUp * retireFactor * moodFactor

        // 额度用完了就不再说（硬闸只针对"当天已超上限"，与设计文档"不设硬上限"的冲突已按用户要求改为额度制）
        val quotaLeft = (f - actualSpent).coerceAtLeast(0.0)
        val quotaFactor = if (quotaLeft <= 0.0) 0.0 else minOf(1.0, quotaLeft / 3.0 + 0.15)

        val lambda = lambdaPerSec * quotaFactor * shape / z
        val pTick = (lambda * tickSec).coerceIn(0.0, 0.9)
        val s = Sample(lambda, pTick.toFloat(), f, idleSec / 3600.0, n)
        val sh = shapeInfo(ctx, cid, s, tickSec)
        return s.copy(shape = sh)
    }

    /**
     * 权重为 0 的时段：把"这一小时本应说的句数"记进欠账。
     * 只在采样时调用（8 秒一次），因此按 tickSec 摊算。
     */
    private fun accrueDebt(ctx: Context, cid: String, now: Long, f: Double) {
        val tickSec = Y30Params.intFor(ctx, cid, Y30Params.HB_TICK_SEC).toDouble().coerceAtLeast(1.0)
        val wSum = TimeWeights.load(ctx).sum().toDouble().coerceAtLeast(1e-6)
        val hourW = TimeWeights.at(ctx, now)
        // 这一拍本该说多少：f · 权重/权重和 · (tick/3600)
        val perTick = f * (hourW.coerceAtLeast(0.1) / wSum) * (tickSec / 3600.0)
        DailyQuota.setDebt(ctx, cid, DailyQuota.debt(ctx, cid) + perTick)
    }

    /**
     * 曲线形状：峰值概率 + 距峰还有多久。
     *
     * 为什么需要：用户看到的永远是「此刻」的瞬时值，而这条曲线是
     * 「从 0 爬到峰（默认 3 小时附近）→ 胖尾缓慢回落」。不告诉他峰值是多少、还要爬多久，
     * 就必然得出「概率从不涨」的错误结论。
     */
    private fun shapeInfo(ctx: Context, cid: String, s: Sample, tickSec: Float): Shape {
        val peakHours = Y30Params.floatFor(ctx, cid, Y30Params.HB_PEAK_HOURS).toDouble().coerceAtLeast(0.1)
        val reopen = Y30Params.floatFor(ctx, cid, Y30Params.HB_REOPEN).toDouble()
        val tauSec = peakHours * 3600.0
        val xDay = 86400.0 / tauSec
        val c = 0.03 * reopen
        var bestX = 0.0
        var bestShape = -1.0
        for (i in 1..600) {
            val u = xDay * i / 600
            val v = shape(u, c)
            if (v > bestShape) { bestShape = v; bestX = u }
        }
        val pPeak = if (s.lambdaPerSec > 0.0) {
            val cur = shape(s.idleHours * 3600.0 / tauSec, c).coerceAtLeast(1e-9)
            (s.lambdaPerSec / cur * bestShape * tickSec).coerceIn(0.0, 0.9).toFloat()
        } else 0f
        val toPeak = ((bestX * tauSec - s.idleHours * 3600.0) / 3600.0).coerceAtLeast(0.0)
        return Shape(peakPTick = pPeak, hoursToPeak = toPeak, atPeak = toPeak <= 0.05)
    }

    /** 形状项：抬头峰 + 胖尾底。x 小 ≈ 0（刚聊完）；x 大只余低底（死灰复燃）。 */
    private fun shape(x: Double, c: Double): Double =
        Math.pow(x, SHAPE_POW) * Math.exp(-x) + c * x / (x + 1.0)

    /** ∫₀^xDay shape(u) du 的数值积分。 */
    private fun integrate(xDay: Double, c: Double): Double {
        val steps = 240
        val dx = xDay / steps
        var s = 0.0
        for (i in 0 until steps) s += shape((i + 0.5) * dx, c) * dx
        return s
    }
}
