package com.yoruprism.app.domain.heartbeat

import java.util.Calendar

object FactorQI {

    private const val DAY_VALLEY_HOUR = 1
    private const val DAY_PEAK_HOUR = 13

    fun p(k: Float, nowMillis: Long, lastActiveMillis: Long, mood: Float): Float {
        if (k <= 0f || lastActiveMillis <= 0L) return 0f
        val omega = daytimeRatio(nowMillis)
        val c = sessionInhibition(nowMillis - lastActiveMillis)
        val v = k * omega * c + mood
        return v.coerceIn(0.01f, 1f)
    }

    fun daytimeRatio(nowMillis: Long): Float {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val hour = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0
        // cos(2π·(x-13)/24)：x=13 → 1，x=1 → -1
        val v = Math.cos(2.0 * Math.PI * (hour - DAY_PEAK_HOUR) / 24.0)
        val t = (v + 1.0) / 2.0
        return (0.2 + 0.8 * t).toFloat().coerceIn(0.2f, 1f)
    }

    fun sessionInhibition(activeMillis: Long): Float {
        val minutes = activeMillis / 60000.0
        if (minutes <= 30) return 1f
        val extra = (minutes - 30) / 10.0
        val v = Math.pow(0.85, extra)
        return Math.max(0.45, v).toFloat()
    }
}
