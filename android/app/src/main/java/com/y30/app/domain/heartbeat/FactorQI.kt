package com.y30.app.domain.heartbeat

import java.util.Calendar

/**
 * 因子 QI 公式（回复概率）。对应设计文档第一步。
 *
 *   P = clamp( K·Ω(t)·C(s) + M(mod) , 0.01, 1 )
 *
 *   K    关系健康度 [0.10,0.93]（本轮先用常量/用户配置，后续可由记忆推导）
 *   Ω(t) 昼夜倍率    谷底凌晨1点 0.20，白天峰值 1.0
 *   C(s) 连续时长抑制 30 分钟后指数下滑，[0.45, 1.0]
 *   M    心情        [-0.5, +0.5]
 *
 * 全部为纯函数，便于单元测试与在 8s 心跳循环中零成本调用。
 */
object FactorQI {

    private const val DAY_VALLEY_HOUR = 1   // 凌晨1点为谷底
    private const val DAY_PEAK_HOUR = 13    // 午后为峰值

    /** 完整 P 值。nowMillis 与 lastActiveMillis 均为 epoch 毫秒。 */
    fun p(k: Float, nowMillis: Long, lastActiveMillis: Long, mood: Float): Float {
        if (k <= 0f || lastActiveMillis <= 0L) return 0f
        val omega = daytimeRatio(nowMillis)
        val c = sessionInhibition(nowMillis - lastActiveMillis)
        val v = k * omega * c + mood
        return v.coerceIn(0.01f, 1f)
    }

    /** 昼夜倍率 Ω(t)：以当前小时为连续值，谷底在 1 点(0.2)、峰值在 13 点(1.0)。 */
    fun daytimeRatio(nowMillis: Long): Float {
        val cal = Calendar.getInstance().apply { timeInMillis = nowMillis }
        val hour = cal.get(Calendar.HOUR_OF_DAY) + cal.get(Calendar.MINUTE) / 60.0
        // cos(2π·(x-13)/24)：x=13 → 1，x=1 → -1
        val v = Math.cos(2.0 * Math.PI * (hour - DAY_PEAK_HOUR) / 24.0)
        val t = (v + 1.0) / 2.0          // 0..1，13点为1，1点为0
        return (0.2 + 0.8 * t).toFloat().coerceIn(0.2f, 1f)
    }

    /** 连续时长抑制 C(s)：30 分钟前为1，超过后每 10 分钟 ×0.85，下限 0.45。 */
    fun sessionInhibition(activeMillis: Long): Float {
        val minutes = activeMillis / 60000.0
        if (minutes <= 30) return 1f
        val extra = (minutes - 30) / 10.0
        val v = Math.pow(0.85, extra)
        return Math.max(0.45, v).toFloat()
    }
}