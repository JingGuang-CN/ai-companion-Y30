package com.y30.app.domain.heartbeat

import android.content.Context
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.Message
import com.y30.app.data.ProfileV2
import com.y30.app.data.Y30Database
import com.y30.app.data.Y30Params
import com.y30.app.domain.character.CharacterHolder
import com.y30.app.notify.Notifier
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 心跳循环的宿主（常驻前台服务持有，非 UI）。**P3：多对话并行。**
 *
 * ## 为什么改
 *
 * P3 之前只有一条循环，`cid` 取 `ConversationPrefs.currentId()`。于是「对话各有各的心跳」并不成立：
 * 你切到 codex 对话干活，主对话的曲线不是"继续跑、只是发不出去"，而是**整条循环被闸门跳过**。
 *
 * 现在一次 tick 遍历所有对话，每个对话各自：
 *  - 判断自己是否允许主动（`heartbeat.enabled` ∧ `heartbeat.proactive`）；
 *  - 按自己的 `hb_tick_sec` 到点采样（互不拖累，也不共用一个 tick 计数）；
 *  - 用自己的 K / 心情 / 额度 / 时间锚算危险率；
 *  - 抽中后走自己的模型门，把消息落进**自己的**消息时间线。
 *
 * 基准轮询固定 1 秒（不是参数）：各对话的真实采样间隔仍由 `hb_tick_sec` 决定，
 * 把循环间隔与采样间隔解耦，才能在"对话 A 设 2 秒、对话 B 设 30 秒"时两个都对。
 * 未到点的对话只做一次整数比较，成本可忽略。
 *
 * ## 每个 tick（对每个对话）
 *  1. 第一道门（纯本地、零成本）：抽 [HazardRate] 的 λ —— 未中则静默返回；
 *  2. 抽中 → 第二道门（[ProactiveGate.decide]）：调 1 次 AI 判断「此刻该不该开口」；
 *  3. 放行 → 生成一条 ≤上限字数的主动消息（[ProactiveGate.compose]），落库 + 通知（走 AppVisibility 闸门）。
 *
 * 旧实现（15 分钟硬坎 + 高潮连发 + 长冷却）已废弃，见设计文档《心跳时序设计·危险率与两道门.md》。
 */
object HeartbeatRunner {

    /**
     * 模型门冷却：一次判定后这段时间内不再重复调模型。**按对话独立**。
     * 曲线锚点不再因「判否」而重置，靠这个键防止同一个冲动被反复拿去问模型。
     */
    private const val GATE_COOLDOWN_MS = 20L * 60 * 1000

    /**
     * 探针最小间隔：hb_tick_sec 可被调到 2 秒，逐拍写 logcat 会把
     * `[GATE]` / `概率门抽中` 这些低频但关键的日志直接冲出缓冲区。
     * 只节流**输出**，不改变采样与抽签频率。按对话各自节流。
     */
    private const val PROBE_MIN_INTERVAL_MS = 60_000L

    /** 基准轮询间隔：与采样间隔解耦，见类注释。 */
    private const val BASE_LOOP_MS = 1_000L

    /**
     * 睡眠段日志节流（按对话）。睡着是常态，不必每秒刷一条；
     * 只在进入/维持睡眠的每 5 分钟记一次，避免把 [GATE] 这类低频关键日志冲出缓冲区。
     */
    private val sleepLogAt = HashMap<String, Long>()

    /** 对话列表刷新间隔（秒）：新建/删除对话最多等这么久被心跳接管。 */
    private const val CID_REFRESH_SEC = 5

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Volatile
    private var started = false

    /** 幂等启动：由常驻前台服务在 onCreate 调用；重复调用不会起第二个循环。 */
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

    /** 心跳循环：基准 1 秒轮询，每个对话到自己节奏才采样。异常仅记日志、继续下一轮。 */
    private suspend fun loop(app: Context) {
        val engine = HeartbeatEngine(app)
        val dao = Y30Database.get(app)
        var counter = 0
        var cids: List<String> = emptyList()
        val lastSampleAt = HashMap<String, Long>()
        val lastProbeAt = HashMap<String, Long>()

        // 一次性迁移：把「全局一份」的 K / 心情 / 锚点 / 额度抄给迁移那一刻存在的每个对话。
        // 放在这里而不是 Application.onCreate：需要对话列表（Room suspend 查询），且必须在第一次采样之前完成。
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
                // 模型门在 tickOne 内部处理（需要 suspend + SendGate 串行）
                if (s.hit) {
                    maybeGateAndSend(app, cid, now, s.sample)
                }
            }
        }
    }

    /** 一次采样结果 + 是否抽中。 */
    private class TickResult(val sample: HazardRate.Sample, val hit: Boolean)

    /**
     * 单个对话的一次 tick。返回 null 表示「本对话这一拍不动」（未启用 / 免打扰 / 未到点）。
     */
    private suspend fun tickOne(
        app: Context,
        engine: HeartbeatEngine,
        cid: String,
        now: Long,
        counter: Int,
        lastSampleAt: HashMap<String, Long>,
        lastProbeAt: HashMap<String, Long>
    ): TickResult? {
        // 本对话是否在跑
        if (!HeartbeatPrefs.enabledFor(app, cid)) return null
        // 本对话是否允许主动开口（codex 类对话 = 0）。
        // 必须在**抽中之前**跳过：若等抽中再丢弃，`gate_attempts` 会继续涨，
        // 把「放行率」这个唯一能证伪谄媚的指标搅成一锅粥。
        if (!ProfileV2.proactive(app, cid)) return null

        // 睡眠时段：整段不主动。这是「困」第一次真的接上行为——
        // 此前 sleepiness 只是形容词（不进心跳任何判据），凌晨三点照样能来消息。
        // 必须拦在**概率门之前**：若等抽中再丢弃，gate_attempts 会被整夜灌满，放行率这个唯一能证伪谄媚的指标就废了。
        if (CharacterHolder.get(app).isAsleep(now)) {
            if (now - (sleepLogAt[cid] ?: 0L) >= 5 * PROBE_MIN_INTERVAL_MS) {
                sleepLogAt[cid] = now
                DebugLogger.log(DebugLevel.SKIP, "HB", "c$cid 睡眠时段，本拍不开口（醒来后自动恢复）")
            }
            return null
        }

        // 按本对话自己的 tick 节奏决定这一秒要不要真的采样
        val tickSec = Y30Params.intFor(app, cid, Y30Params.HB_TICK_SEC).toFloat().coerceAtLeast(1f)
        val due = lastSampleAt[cid] ?: 0L
        if (now - due < (tickSec * 1000).toLong()) return null
        lastSampleAt[cid] = now

        // 首次启动只立基准，不补算（每个对话各有一份基线）
        if (HeartbeatPrefs.lastUser(app, cid) == 0L) {
            HeartbeatPrefs.setLastUser(app, cid, now, "首次基线")
            return null
        }

        val n = unrepliedCount(app, cid)
        val s = engine.sample(cid, now, n, tickSec)

        // 探针：证明循环在跑，并展示危险率形状（λ 折算成「句/天」便于读）。
        // 走 DebugLogger.probe → 独立缓冲 + 独立 logcat tag(Y30Probe) + 连续相同内容自动折叠。
        // 每个对话各自至少 60 秒一条，避免多对话同时把关键日志刷掉。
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

        // 状态通知（默认关）：只对「你正在看的那个对话」显示，否则多对话会叠出好几条通知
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
            HeartDecision.SKIP -> null                            // 未抽中：静默，零成本
            HeartDecision.STOPPED -> {
                DebugLogger.log(DebugLevel.STATE, "HB", "c$cid 已停止心跳,等待用户消息复位")
                null
            }
            HeartDecision.IDLE -> null
        }
    }

    /** 抽中后的模型门 + 生成轮（同一个对话内串行，跨对话由 SendGate 串行）。 */
    private suspend fun maybeGateAndSend(app: Context, cid: String, now: Long, s: HazardRate.Sample) {
        val sinceGate = now - HeartbeatPrefs.lastGateAt(app, cid)
        if (sinceGate in 0 until GATE_COOLDOWN_MS) {
            // 冷却期：不调模型，也**不动曲线锚点** —— 这次冲动沉默掉，
            // 危险率继续按真实静置时长演化，不会像旧实现那样从 0 重爬。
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

    /** 第二道门 + 生成轮：判断放行则生成一句主动消息并落库通知；无论放行与否都记日志与滚动放行率。 */
    private suspend fun runGateAndSend(app: Context, cid: String, now: Long, s: HazardRate.Sample) {
        val dao = Y30Database.get(app).messageDao()
        // 上下文只取**这个对话自己**的时间线。
        // P3 之前这里取的是 currentId —— 于是给对话 A 生成的主动消息读的是对话 B 的上下文。
        val recent = dao.getByConversation(cid).takeLast(6)
        // 冷却键先落盘：即便后面抛异常，也不会在同一分钟里被反复拉去问模型。
        HeartbeatPrefs.setLastGateAt(app, cid, now)
        val verdict = ProactiveGate.decide(
            app, cid, now, s.idleHours, s.n,
            HeartbeatPrefs.k(app, cid), HeartbeatPrefs.mood(app, cid), recent
        )
        HeartbeatPrefs.bumpGate(app, cid, verdict.allowed)
        HeartbeatAudit.append(app, cid, "GATE_VERDICT", "allowed=${verdict.allowed} reason=${verdict.reason}")
        if (!verdict.allowed) {
            // 2026-11-07 起：判否**不再**写 lastProactive。
            // 旧实现把「冲动被消耗」当成「AI 说过话」，把危险率时间锚重置到此刻，
            // 曲线从零重爬；配合窄峰参数几乎形成自锁，这是 15 天 0 条的结构性原因之一。
            // 现在曲线继续按真实静置时长演化，重复调模型由 lastGateAt 冷却挡住。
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
        Y30Database.get(app).conversationDao().touch(cid, System.currentTimeMillis())
        // 只有真正把消息发出去了才重置曲线锚点。
        HeartbeatPrefs.setLastProactive(app, cid, System.currentTimeMillis())
        // 额度记账：这一句算在**这个对话**头上（按自然日结算，见 DailyQuota）。
        DailyQuota.addSpent(app, cid, 1.0)
        // 通知带 cid：点开通知会切到这条消息所属的对话，而不是"当前正在看的那个"。
        Notifier.notifyMessage(app, reply, cid)
        HeartbeatAudit.append(app, cid, "SENT", reply.take(200))
        DebugLogger.log(
            DebugLevel.API, "GATE",
            "c$cid 模型门：是｜${verdict.reason} → 已发(${reply.length}字)　${rateText(app, cid)}　${DailyQuota.describe(app, cid, System.currentTimeMillis())}"
        )
    }

    /** 滚动放行率文本：allowed/attempts（唯一能证伪「谄媚是否被压住」的证据），按对话统计。 */
    private fun rateText(app: Context, cid: String): String {
        val a = HeartbeatPrefs.gateAttempts(app, cid)
        val al = HeartbeatPrefs.gateAllowed(app, cid)
        val pct = if (a > 0) al * 100.0 / a else 0.0
        return "放行率=$al/$a=%.0f%%".format(pct)
    }

    /** 连发未回条数：末尾连续的 assistant 消息数（按对话）。 */
    private suspend fun unrepliedCount(app: Context, cid: String): Int =
        Y30Database.get(app).messageDao().getByConversation(cid)
            .takeLastWhile { it.role == "assistant" }.size
}
