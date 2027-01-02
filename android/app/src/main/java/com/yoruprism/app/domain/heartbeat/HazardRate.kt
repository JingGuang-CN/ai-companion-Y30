package com.yoruprism.app.domain.heartbeat

import android.content.Context
import com.yoruprism.app.data.YoruPrismParams

object HazardRate {

    data class Sample(
        val lambdaPerSec: Double,
        val pTick: Float,
        val freqPerDay: Double,
        val idleHours: Double,
        val n: Int,
        val shape: Shape? = null
    )

    private const val SHAPE_POW = 1.6

    data class Shape(
        val peakPTick: Float,
        val hoursToPeak: Double,
        val atPeak: Boolean
    )

    fun sample(ctx: Context, cid: String, now: Long, lastContact: Long, n: Int, tickSec: Float): Sample {
        DailyQuota.rollIfNewDay(ctx, cid)

        val k = HeartbeatPrefs.k(ctx, cid).toDouble()
        val mood = HeartbeatPrefs.mood(ctx, cid).toDouble()
        val retire = YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_RETIRE).toDouble()
        val reopen = YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_REOPEN).toDouble()
        val peakHours = YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_PEAK_HOURS).toDouble().coerceAtLeast(0.1)

        val tauSec = peakHours * 3600.0
        val xDay = 86400.0 / tauSec
        val c = 0.03 * reopen
        val idleSec = (now - lastContact).coerceAtLeast(0L) / 1000.0
        val x = idleSec / tauSec

        val shape = shape(x, c)
        val z = integrate(xDay, c).coerceAtLeast(1e-6)

        val f = DailyQuota.target(ctx, cid, k.toFloat())

        val hourW = TimeWeights.at(ctx, now)
        val dayType = DayType.of(ctx, now)
        val busyF = BusySchedule.factor(ctx, now, dayType)
        val weight = hourW * busyF

        if (weight <= 0.0) {
            accrueDebt(ctx, cid, now, f)
            return Sample(0.0, 0f, f, idleSec / 3600.0, n, Shape(0f, 0.0, true))
        }

        val ideal = DailyQuota.idealSpentByNow(ctx, cid, now)          // 0~1
        val targetSpent = f * ideal
        val actualSpent = DailyQuota.spent(ctx, cid)
        val behind = (targetSpent - actualSpent).coerceAtLeast(0.0)
        val catchUp = if (behind > 0.05) 1.0 + minOf(behind / 2.0, 2.0) else 1.0

        val retireFactor = Math.pow(
            1.0 / (1.0 + retire * 0.5),
            (n - 1).coerceAtLeast(0).toDouble()
        ).coerceAtLeast(0.25)

        val moodFactor = (1.0 + mood).coerceIn(0.2, 2.0)

        val wSum = TimeWeights.load(ctx).sum().toDouble().coerceAtLeast(1e-6)
        val perHourRate = f * weight / wSum
        val lambdaPerSec = (perHourRate / 3600.0) * catchUp * retireFactor * moodFactor

        val quotaLeft = (f - actualSpent).coerceAtLeast(0.0)
        val quotaFactor = if (quotaLeft <= 0.0) 0.0 else minOf(1.0, quotaLeft / 3.0 + 0.15)

        val lambda = lambdaPerSec * quotaFactor * shape / z
        val pTick = (lambda * tickSec).coerceIn(0.0, 0.9)
        val s = Sample(lambda, pTick.toFloat(), f, idleSec / 3600.0, n)
        val sh = shapeInfo(ctx, cid, s, tickSec)
        return s.copy(shape = sh)
    }

    private fun accrueDebt(ctx: Context, cid: String, now: Long, f: Double) {
        val tickSec = YoruPrismParams.intFor(ctx, cid, YoruPrismParams.HB_TICK_SEC).toDouble().coerceAtLeast(1.0)
        val wSum = TimeWeights.load(ctx).sum().toDouble().coerceAtLeast(1e-6)
        val hourW = TimeWeights.at(ctx, now)
        val perTick = f * (hourW.coerceAtLeast(0.1) / wSum) * (tickSec / 3600.0)
        DailyQuota.setDebt(ctx, cid, DailyQuota.debt(ctx, cid) + perTick)
    }

    private fun shapeInfo(ctx: Context, cid: String, s: Sample, tickSec: Float): Shape {
        val peakHours = YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_PEAK_HOURS).toDouble().coerceAtLeast(0.1)
        val reopen = YoruPrismParams.floatFor(ctx, cid, YoruPrismParams.HB_REOPEN).toDouble()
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

    private fun shape(x: Double, c: Double): Double =
        Math.pow(x, SHAPE_POW) * Math.exp(-x) + c * x / (x + 1.0)

    private fun integrate(xDay: Double, c: Double): Double {
        val steps = 240
        val dx = xDay / steps
        var s = 0.0
        for (i in 0 until steps) s += shape((i + 0.5) * dx, c) * dx
        return s
    }
}
