package com.yoruprism.app.domain.heartbeat

import android.content.Context
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.Message
import com.yoruprism.app.data.ProfileV2
import com.yoruprism.app.data.YoruPrismDatabase
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.domain.character.CharacterHolder
import com.yoruprism.app.notify.Notifier
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

object HeartbeatRunner {

    private const val GATE_COOLDOWN_MS = 20L * 60 * 1000

    private const val PROBE_MIN_INTERVAL_MS = 60_000L

    private const val BASE_LOOP_MS = 1_000L

    private val sleepLogAt = HashMap<String, Long>()

    private const val CID_REFRESH_SEC = 5

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var started = false

    fun start(context: Context) {
        val app = context.applicationContext
        synchronized(this) {
            if (started) return
            started = true
        }
        HeartbeatPrefs.migrateLegacy(app)
        HeartbeatPrefs.migrateLegacy(app)
        scope.launch { loop(app) }
        DebugLogger.log(DebugLevel.INFO, "HB", "心跳循环已随常驻服务启动（多对话并行，各按自己的节奏）")
    }

    private suspend fun loop(app: Context) {
        val engine = HeartbeatEngine(app)
        val dao = YoruPrismDatabase.get(app)
        var counter = 0
        var cids: List<String> = emptyList()
        val lastSampleAt = HashMap<String, Long>()
        val lastProbeAt = HashMap<String, Long>()

        runCatching {
            val all = dao.conversationDao().allIds()
            HeartbeatPrefs.migrateLegacy(app)
            DailyQuota.migrateLegacy(app, all)
        }

        while (true) {
            delay(BASE_LOOP_MS)
            counter++
            val now = System.currentTimeMillis()
            if (cids.isEmpty() || counter % CID_REFRESH_SEC == 0) {
                cids = try {
                    dao.conversationDao().allIds().ifEmpty { listOf(ConversationPrefs.currentId(app)) }
                } catch (e: Exception) {
                    listOf(ConversationPrefs.currentId(app))
                }
            }
            for (cid in cids) {
                val s = try {
                    tickOne(app, engine, cid, now, counter, lastSampleAt, lastProbeAt)
                } catch (e: Exception) {
                    DebugLogger.log(DebugLevel.ERROR, "HB", "心跳循环异常(c$cid，已自动继续): ${e.message}")
                    null
                } ?: continue
                if (s.hit) {
                    maybeGateAndSend(app, cid, now, s.sample)
                }
            }
        }
    }

    private class TickResult(val sample: HazardRate.Sample, val hit: Boolean)

    private suspend fun tickOne(
        app: Context,
        engine: HeartbeatEngine,
        cid: String,
        now: Long,
        counter: Int,
        lastSampleAt: HashMap<String, Long>,
        lastProbeAt: HashMap<String, Long>
    ): TickResult? {
        if (!HeartbeatPrefs.enabledFor(app, cid)) return null
        if (!ProfileV2.proactive(app, cid)) return null

        if (CharacterHolder.get(app).isAsleep(now)) {
            if (now - (sleepLogAt[cid] ?: 0L) >= 5 * PROBE_MIN_INTERVAL_MS) {
                sleepLogAt[cid] = now
                DebugLogger.log(DebugLevel.SKIP, "HB", "c$cid 睡眠时段，本拍不开口（醒来后自动恢复）")
            }
            return null
        }

        val tickSec = YoruPrismParams.intFor(app, cid, YoruPrismParams.HB_TICK_SEC).toFloat().coerceAtLeast(1f)
        val due = lastSampleAt[cid] ?: 0L
        if (now - due < (tickSec * 1000).toLong()) return null
        lastSampleAt[cid] = now

        if (HeartbeatPrefs.lastUser(app, cid) == 0L) {
            HeartbeatPrefs.setLastUser(app, cid, now, "首次基线")
            return null
        }

        val n = unrepliedCount(app, cid)
        val s = engine.sample(cid, now, n, tickSec)

        val lastProbe = lastProbeAt[cid] ?: 0L
        if (now - lastProbe >= PROBE_MIN_INTERVAL_MS) {
            lastProbeAt[cid] = now
            DebugLogger.probe(
                DebugLevel.CALC, "HB",
                "探针#${counter}c$cid 静置=%.1fh 未回=%d 额度=%.1f 已花=%.1f 欠账=%.1f 权重=%.2f 本拍=%.4f%% 峰值=%.4f%% 距峰=%.1fh 日型=%s K=%.2f 锚点=%s".format(
                    s.idleHours, s.n, s.freqPerDay,
                    DailyQuota.spent(app, cid), DailyQuota.debt(app, cid),
                    TimeWeights.at(app, now) * BusySchedule.factor(app, now, DayType.of(app, now)),
                    s.pTick * 100,
                    (s.shape?.peakPTick ?: 0f) * 100, s.shape?.hoursToPeak ?: 0.0,
                    DayType.of(app, now).label,
                    HeartbeatPrefs.k(app, cid), HeartbeatPrefs.lastUserBy(app, cid).ifBlank { "?" }
                )
            )
        }

        if (HeartbeatPrefs.showStatus(app) && cid == ConversationPrefs.currentId(app) && counter % 5 == 0) {
            val dt = DayType.of(app, now)
            val busyF = BusySchedule.factor(app, now, dt)
            val note = when {
                DailyQuota.remaining(app, cid) <= 0.0 -> "今天额度已用完（${"%.0f".format(DailyQuota.target(app, cid))} 句），明天 0 点重置；欠账 %.1f".format(DailyQuota.debt(app, cid))
                busyF <= 0.0 -> "繁忙时段：此刻禁止开口（${dt.label}）"
                busyF < 1.0 -> "繁忙时段：权重×${"%.0f".format(busyF * 100)}%（${dt.label}），额度攒着出时段后回补"
                s.n >= 3 -> "已过峰值，连发未回 ${s.n} 条 → 按退让规则压着不说"
                s.shape != null && s.shape.atPeak -> "已在峰值附近，抽中即进入模型门判断"
                else -> "刚聊过或刚开口，曲线正从头爬"
            }
            runCatching {
                Notifier.heartbeatStatus(
                    app,
                    currentPct = s.pTick * 100.0,
                    peakPct = (s.shape?.peakPTick ?: 0f) * 100.0,
                    idleHours = s.idleHours,
                    n = s.n,
                    remainingHours = s.shape?.hoursToPeak ?: 0.0,
                    note = "$note\n今日额度 %.0f 句，已花 %.0f，欠账 %.1f｜%s".format(
                        DailyQuota.target(app, cid), DailyQuota.spent(app, cid),
                        DailyQuota.debt(app, cid), dt.label
                    )
                )
            }
        }

        return when (engine.decide(cid, now, s)) {
            HeartDecision.HIT -> {
                DebugLogger.log(DebugLevel.HIT, "HB", "c$cid 概率门抽中 → 进入模型门")
                HeartbeatAudit.append(
                    app, cid, "PROB_HIT",
                    "本拍=%.4f%% 静置=%.1fh 未回=%d 额度=%.1f".format(
                        s.pTick * 100, s.idleHours, s.n, s.freqPerDay
                    )
                )
                TickResult(s, true)
            }
            HeartDecision.SKIP -> null
            HeartDecision.STOPPED -> {
                DebugLogger.log(DebugLevel.STATE, "HB", "c$cid 已停止心跳,等待用户消息复位")
                null
            }
            HeartDecision.IDLE -> null
        }
    }

    private suspend fun maybeGateAndSend(app: Context, cid: String, now: Long, s: HazardRate.Sample) {
        val sinceGate = now - HeartbeatPrefs.lastGateAt(app, cid)
        if (sinceGate in 0 until GATE_COOLDOWN_MS) {
            DebugLogger.log(
                DebugLevel.SKIP, "GATE",
                "c$cid 模型门冷却中（距上次 %.1f 分钟），本拍跳过".format(sinceGate / 60000.0)
            )
            return
        }
        if (!SendGate.tryAcquireProactive()) {
            DebugLogger.log(DebugLevel.SKIP, "HB", "c$cid 用户正在交互，放弃这一拍")
            return
        }
        try { runGateAndSend(app, cid, now, s) } finally { SendGate.release() }
    }

    private suspend fun runGateAndSend(app: Context, cid: String, now: Long, s: HazardRate.Sample) {
        val dao = YoruPrismDatabase.get(app).messageDao()
        val recent = dao.getByConversation(cid).takeLast(6)
        HeartbeatPrefs.setLastGateAt(app, cid, now)
        val verdict = ProactiveGate.decide(
            app, cid, now, s.idleHours, s.n,
            HeartbeatPrefs.k(app, cid), HeartbeatPrefs.mood(app, cid), recent
        )
        HeartbeatPrefs.bumpGate(app, cid, verdict.allowed)
        HeartbeatAudit.append(app, cid, "GATE_VERDICT", "allowed=${verdict.allowed} reason=${verdict.reason}")
        if (!verdict.allowed) {
            DebugLogger.log(
                DebugLevel.STATE, "GATE",
                "c$cid 模型门：否｜${verdict.reason}　曲线锚点保持不动　${rateText(app, cid)}"
            )
            return
        }
        val reply = ProactiveGate.compose(app, cid, verdict.reason, recent)
        if (reply.isBlank()) {
            DebugLogger.log(DebugLevel.ERROR, "GATE", "c$cid 模型门放行但生成失败，本轮不发")
            HeartbeatAudit.append(app, cid, "SEND_FAIL", "生成结果为空")
            return
        }
        dao.insert(Message(role = "assistant", text = reply, conversationId = cid))
        YoruPrismDatabase.get(app).conversationDao().touch(cid, System.currentTimeMillis())
        HeartbeatPrefs.setLastProactive(app, cid, System.currentTimeMillis())
        DailyQuota.addSpent(app, cid, 1.0)
        Notifier.notifyMessage(app, reply, cid)
        HeartbeatAudit.append(app, cid, "SENT", reply.take(200))
        DebugLogger.log(
            DebugLevel.API, "GATE",
            "c$cid 模型门：是｜${verdict.reason} → 已发(${reply.length}字)　${rateText(app, cid)}　${DailyQuota.describe(app, cid, System.currentTimeMillis())}"
        )
    }

    private fun rateText(app: Context, cid: String): String {
        val a = HeartbeatPrefs.gateAttempts(app, cid)
        val al = HeartbeatPrefs.gateAllowed(app, cid)
        val pct = if (a > 0) al * 100.0 / a else 0.0
        return "放行率=$al/$a=%.0f%%".format(pct)
    }

    private suspend fun unrepliedCount(app: Context, cid: String): Int =
        YoruPrismDatabase.get(app).messageDao().getByConversation(cid)
            .takeLastWhile { it.role == "assistant" }.size
}
