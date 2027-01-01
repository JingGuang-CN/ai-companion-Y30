package com.y30.app.domain.heartbeat

import android.content.Context
import kotlin.random.Random

/** 每个心跳 tick 的决策结果（危险率模型：只判「抽中/未抽中」。时代机已废弃）。 */
enum class HeartDecision {
    IDLE,      // 未启用 / 尚无基准时间
    SKIP,      // 概率门未抽中，静默（零成本）
    HIT,       // 概率门抽中 → 进入第二道门（模型门）
    STOPPED,   // 已按 <STOP_HEARTBEAT> 停止，等待用户消息复位
}

/**
 * 心跳决策引擎。对应设计文档第二、三节。
 *
 * 旧实现是一条三段常量状态机（NORMAL → LOW_HB → HIGH → COOLDOWN），像闹钟：15 分钟硬坎一到必响 →
 * 连发几声 → 死寂约 2.6 天 → 重演。现改为**连续危险率 λ**（见 [HazardRate]）：概率永不为 0、
 * 带胖尾，跨天/跨月都可能死灰复燃。本类只负责「是否抽中」这一本地、零成本的判断，
 * 真正的主动消息由上层经「模型门」决定并生成内容。
 *
 * **P3 起所有方法都带 cid**：多个对话各自演化（各自的时间锚、K、心情、停止位），
 * 一次 tick 会为每个允许主动的对话分别调用一遍，互不影响。
 * 状态全部持久化到 [HeartbeatPrefs]，跨重启存续。
 */
class HeartbeatEngine(private val ctx: Context) {

    /** 用户主动发消息：重置该对话的时间锚（静置从此刻重新计时），清除停止位。 */
    fun onUserMessage(cid: String, by: String = "user") {
        val now = System.currentTimeMillis()
        // 只记「用户上次说话」；lastProactive 必须只由真正主动开口时写入（见 HeartbeatRunner），
        // 否则模型门会把「AI 上次主动」误读成刚刚，污染判断依据。
        HeartbeatPrefs.setLastUser(ctx, cid, now, by)
        HeartbeatPrefs.setStoppedUntil(ctx, cid, 0L)
    }

    /** 解析到 AI 输出的 <STOP_HEARTBEAT> 后调用（只停该对话）。 */
    fun onStopSignal(cid: String) {
        HeartbeatPrefs.setStoppedUntil(ctx, cid, System.currentTimeMillis() + 30L * 24 * 3600 * 1000)
    }

    /** 采样一次危险率（纯本地，零 API）。由 [HeartbeatRunner] 用于日志与抽签。 */
    fun sample(cid: String, now: Long, n: Int, tickSec: Float): HazardRate.Sample {
        val anchor = maxOf(HeartbeatPrefs.lastUser(ctx, cid), HeartbeatPrefs.lastProactive(ctx, cid))
        return HazardRate.sample(ctx, cid, now, anchor, n, tickSec)
    }

    /** 依据采样结果给出本次决策。 */
    fun decide(cid: String, now: Long, sample: HazardRate.Sample): HeartDecision {
        if (!HeartbeatPrefs.enabledFor(ctx, cid)) return HeartDecision.IDLE
        if (now < HeartbeatPrefs.stoppedUntil(ctx, cid)) return HeartDecision.STOPPED
        return if (Random.nextFloat() < sample.pTick) HeartDecision.HIT else HeartDecision.SKIP
    }
}
