package com.yoruprism.app.domain.heartbeat

import android.content.Context
import kotlin.random.Random

enum class HeartDecision {
    IDLE,
    SKIP,
    HIT,
    STOPPED,
}

class HeartbeatEngine(private val ctx: Context) {

    fun onUserMessage(cid: String, by: String = "user") {
        val now = System.currentTimeMillis()
        HeartbeatPrefs.setLastUser(ctx, cid, now, by)
        HeartbeatPrefs.setStoppedUntil(ctx, cid, 0L)
    }

    fun onStopSignal(cid: String) {
        HeartbeatPrefs.setStoppedUntil(ctx, cid, System.currentTimeMillis() + 30L * 24 * 3600 * 1000)
    }

    fun sample(cid: String, now: Long, n: Int, tickSec: Float): HazardRate.Sample {
        val anchor = maxOf(HeartbeatPrefs.lastUser(ctx, cid), HeartbeatPrefs.lastProactive(ctx, cid))
        return HazardRate.sample(ctx, cid, now, anchor, n, tickSec)
    }

    fun decide(cid: String, now: Long, sample: HazardRate.Sample): HeartDecision {
        if (!HeartbeatPrefs.enabledFor(ctx, cid)) return HeartDecision.IDLE
        if (now < HeartbeatPrefs.stoppedUntil(ctx, cid)) return HeartDecision.STOPPED
        return if (Random.nextFloat() < sample.pTick) HeartDecision.HIT else HeartDecision.SKIP
    }
}
