package com.yoruprism.app.domain.heartbeat

import android.content.Context
import java.util.Calendar

object TimeWeights {

    val DEFAULT = floatArrayOf(
        0.10f, // 0
        0.08f, // 1
        0.08f, // 2
        0.08f, // 3
        0.08f, // 4
        0.10f, // 5
        0.55f,
        0.80f,
        0.45f,
        0.45f, // 9
        0.45f, // 10
        0.45f, // 11
        0.60f,
        0.55f, // 13
        0.45f, // 14
        0.45f, // 15
        0.85f,
        1.00f,
        1.00f, // 18
        0.90f, // 19
        0.65f, // 20
        0.45f, // 21
        0.25f, // 22
        0.15f  // 23
    )

    private const val P = "yoruprism_time_weights"
    private const val KEY = "hour_weights"

    private fun sp(ctx: Context) = ctx.getSharedPreferences(P, Context.MODE_PRIVATE)

    fun load(ctx: Context): FloatArray {
        val raw = sp(ctx).getString(KEY, null) ?: return DEFAULT.copyOf()
        val parts = raw.split(',')
        if (parts.size != 24) return DEFAULT.copyOf()
        val out = FloatArray(24)
        for (i in 0 until 24) {
            out[i] = parts[i].toFloatOrNull()?.coerceIn(0f, 1f) ?: return DEFAULT.copyOf()
        }
        return out
    }

    fun save(ctx: Context, w: FloatArray) {
        require(w.size == 24)
        sp(ctx).edit().putString(KEY, w.joinToString(",") { (it.coerceIn(0f, 1f)).toString() }).apply()
    }

    fun reset(ctx: Context) = sp(ctx).edit().remove(KEY).apply()

    fun at(ctx: Context, now: Long): Double {
        val cal = Calendar.getInstance().apply { timeInMillis = now }
        return load(ctx)[cal.get(Calendar.HOUR_OF_DAY)].toDouble()
    }

    fun hourDisabled(ctx: Context, now: Long): Boolean = at(ctx, now) <= 0.0
}
