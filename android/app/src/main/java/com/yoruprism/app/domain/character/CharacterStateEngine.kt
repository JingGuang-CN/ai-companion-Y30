package com.yoruprism.app.domain.character

import android.content.Context
import com.yoruprism.app.data.ConversationProfile
import com.yoruprism.app.data.ConversationPrefs
import com.yoruprism.app.data.ProfileV2
import com.yoruprism.app.data.YoruPrismParams
import com.yoruprism.app.domain.heartbeat.HeartbeatPrefs
import kotlin.math.exp
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Calendar

class CharacterStateEngine(private val ctx: Context) {

    val snapshot: CharacterSnapshot = CharacterSnapshot()

    var activeLabel: CharacterLabel = CharacterLabel.NONE
        private set

    var openBox: Boolean = false

    @Volatile
    private var initialized = false

    @Volatile
    private var valuesCid: String? = null

    private val dao = com.yoruprism.app.data.YoruPrismDatabase.get(ctx).let {
        it.characterDao()
    }

    private val prefs = ctx.getSharedPreferences("yoruprism_character", Context.MODE_PRIVATE)

    private companion object {
        const val LEGACY_STEP_SEC = 8f

        const val STEP_SEC = 60f

        const val MAX_CATCHUP_SEC = 604_800f

        const val RATE_ENERGY_SEC = 0.001f
        const val RATE_SLEEPINESS_SEC = 0.00025f
        const val RATE_HUNGER_SEC = 0.0022f
        const val RATE_HEALTH_RECOVER_SEC = 0.000025f
        const val RATE_HEALTH_ERODE_SEC = 0.000125f
        const val RATE_STRESS_SEC = 0.0011f
        const val LONELINESS_POINT_SEC = 1800f
        const val RATE_LONELINESS_SEC = 1f / LONELINESS_POINT_SEC
        const val RATE_ATTACHMENT_SEC = 0.0001f

        const val EMOTION_DECAY_PER_STEP = 0.015f

        const val EATEN_HUNGER = 18f

        const val UNHUNGRY = 20f

        const val HIDDEN_HUNGER = UNHUNGRY

        const val CHAT_SLEEPINESS_PER_TURN = 1.0f

        const val CHAT_LONELINESS_PER_TURN = 10f

        val TIME_ONLY = setOf("energy", "sleepiness", "stress", "hunger", "health")

        val TIME_TARGETS = mapOf(
            "energy" to Pair(15f, 90f),
            "sleepiness" to Pair(82f, 12f),
            "stress" to Pair(8f, 38f),
            "hunger" to Pair(20f, 70f),
            "health" to Pair(88f, 95f)
        )

        const val SLEEP_ENERGY = 5f
        const val SLEEP_SLEEPINESS = 95f

        const val WAKE_RAMP_MINUTES = 45f
        val EMOTION_BASELINES = mapOf(
            "valence" to 0f, "arousal" to 0f, "tension" to 0f,
            "anger" to 0f, "affection" to 0f, "loneliness" to 20f
        )

        val RELATION_BASELINES = mapOf(
            "affinity" to 0f, "trust" to 50f, "intimacy" to 10f, "attachment" to 10f,
            "fear_of_target" to 0f, "obsession" to 0f, "possessiveness" to 0f
        )
    }

    private fun lastTickAt(): Long = prefs.getLong("last_tick_at", 0L)
    private fun setLastTickAt(ms: Long) { prefs.edit().putLong("last_tick_at", ms).apply() }

    private fun flag(path: String, key: String, def: Boolean): Boolean =
        ProfileV2.bool(ctx, ConversationPrefs.currentId(ctx), path, prefs.getBoolean(key, def))

    private fun setFlag(path: String, key: String, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, path, v)
        else prefs.edit().putBoolean(key, v).apply()
    }

    var tickEnabled: Boolean
        get() = flag(ProfileV2.C_TICK, "tick_enabled", true)
        set(v) {
            setFlag(ProfileV2.C_TICK, "tick_enabled", v)
            if (v) setLastTickAt(System.currentTimeMillis())
        }

    var l3Enabled: Boolean
        get() = flag(ProfileV2.C_L3, "l3_enabled", false)
        set(v) = setFlag(ProfileV2.C_L3, "l3_enabled", v)

    var behaviorEnabled: Boolean
        get() = flag(ProfileV2.C_BEHAVIOR, "behavior_enabled", true)
        set(v) = setFlag(ProfileV2.C_BEHAVIOR, "behavior_enabled", v)

    var openBoxPref: Boolean
        get() = flag(ProfileV2.D_OPEN_BOX, "open_box", false)
        set(v) = setFlag(ProfileV2.D_OPEN_BOX, "open_box", v)

    var hungerHidden: Boolean
        get() = flag(ProfileV2.C_HUNGER, "hunger_hidden", true)
        set(v) = setFlag(ProfileV2.C_HUNGER, "hunger_hidden", v)

    private fun clampHidden() {
    }

    fun init(scope: CoroutineScope, tickMillis: Long = 8_000L) {
        if (initialized) return
        initialized = true
        scope.launch(Dispatchers.IO) {
            dao.firstSnapshot()?.let { snap ->
                snapshot.deserialize(snap.values)
                activeLabel = parseLabel(snap.label)
            }
            loadConversationValues(ctx, ConversationPrefs.currentId(ctx))
            val now = System.currentTimeMillis()
            val last = lastTickAt()
            if (tickEnabled && last > 0L && now - last > 60_000L) {
                val dtSec = (now - last) / 1000f
                val before = snapshot.toMap()
                tick(dtSec)
                persistSnapshot("补算 ${(dtSec / 60f).toInt()} 分钟", activeLabel)
                bridgeToHeartbeat()
                DebugLogger.log(
                    DebugLevel.CALC, "CHAR",
                    "补算 ${(dtSec / 60f).toInt()} 分钟：精力 %.0f→%.0f 困意 %.0f→%.0f 饥饿 %.0f→%.0f 孤独 %.0f→%.0f".format(
                        before["energy"] ?: 0f, snapshot["energy"],
                        before["sleepiness"] ?: 0f, snapshot["sleepiness"],
                        before["hunger"] ?: 0f, snapshot["hunger"],
                        before["loneliness"] ?: 0f, snapshot["loneliness"]
                    )
                )
            }
            setLastTickAt(now)
            val first = CharacterAccessEntity(kind = "INIT", detail = "引擎启动，恢复 ${CharacterVariable.all.size} 个变量")
            dao.insertAccess(first)
            audit("INIT", "引擎启动")
        }
        startTick(scope, tickMillis)
    }

    private fun parseLabel(s: String): CharacterLabel =
        CharacterLabel.entries.firstOrNull { it.name == s } ?: CharacterLabel.NONE

    private fun audit(kind: String, detail: String) {
        val scope = CoroutineScope(Dispatchers.IO)
        scope.launch {
            dao.insertAccess(CharacterAccessEntity(kind = kind, detail = detail.take(300)))
            dao.trimAccess(keep = 400)
        }
    }

    fun currentMap(): Map<String, Float> {
        val out = HashMap(snapshot.toMap())
        out.putAll(CharacterRules.computeDerived(snapshot))
        return out
    }

    fun snapshotSerialized(): String = snapshot.serialize()

    fun loadConversationValues(c: Context, cid: String) {
        valuesCid = cid
        val saved = ConversationProfile.values(c, cid)
        if (saved != null) {
            snapshot.deserialize(saved)
            recomputeDerived()
        } else {
            ConversationProfile.setValues(c, cid, snapshot.serialize())
        }
    }

    fun resetConversationValues(c: Context, cid: String) {
        valuesCid = cid
        for (d in CharacterVariable.all) snapshot[d.name] = d.def
        recomputeDerived()
        ConversationProfile.setValues(c, cid, snapshot.serialize())
    }

    private fun recomputeDerived() {
        for ((k, v) in CharacterRules.computeDerived(snapshot)) snapshot[k] = v
    }

    suspend fun applyDelta(
        delta: Map<String, Float>,
        important: Boolean,
        label: CharacterLabel,
        reason: String,
        ate: Boolean = false
    ) {
        if (delta.isEmpty() && label == CharacterLabel.NONE && !ate) return

        val labelAffinity = CharacterRules.labelForcesAffinity(label)

        for ((name, d) in delta) {
            if (name in TIME_ONLY) continue
            if (CharacterVariable.def(name)?.mutable != true) continue
            val scaled = CharacterRules.scaleDelta(name, d, important)
            snapshot[name] = snapshot[name] + scaled
        }

        if (ate) audit("EAT", "进食事件已记录（饥饿由时间曲线决定，不再被进食改写）")
        clampHidden()

        if (label == CharacterLabel.NONE) {
            val inh = CharacterRules.affinityInhibition(snapshot)
            if (inh != 0f) snapshot["affinity"] = snapshot["affinity"] + inh
        }

        if (labelAffinity != null) snapshot["affinity"] = labelAffinity

        if (label == CharacterLabel.NONE) {
            if (snapshot["obsession"] > 0f) snapshot["obsession"] = snapshot["obsession"] * 0.98f
            if (snapshot["possessiveness"] > 0f) snapshot["possessiveness"] = snapshot["possessiveness"] * 0.98f
        }

        activeLabel = label
        recomputeDerived()
        persistSnapshot("L3：$reason", label)
        bridgeToHeartbeat()
        audit("APPLY_DELTA", "增量${delta.size}项 标签=${label.name} ${reason}")
    }

    fun onChatTurn() {
        recomputeDerived()
    }

    suspend fun onUserInput() {
        val before = snapshot["loneliness"]
        snapshot["loneliness"] = before - CHAT_LONELINESS_PER_TURN
        recomputeDerived()
        persistSnapshot("用户输入：孤独 -${CHAT_LONELINESS_PER_TURN.toInt()}", activeLabel)
        audit("USER_INPUT", "孤独 %.0f→%.0f".format(before, snapshot["loneliness"]))
        DebugLogger.log(
            DebugLevel.CALC, "CHAR",
            "用户输入：孤独 %.0f→%.0f（每轮 -${CHAT_LONELINESS_PER_TURN.toInt()}，独处 30 分钟 +1）".format(
                before, snapshot["loneliness"]
            )
        )
    }

    fun tick(dtSec: Float) {
        if (!tickEnabled) return
        val dt = dtSec.coerceAtMost(MAX_CATCHUP_SEC)

        val now = System.currentTimeMillis()
        val phase = dayPhase(now)
        for ((name, ends) in TIME_TARGETS) {
            snapshot[name] = ends.first + (ends.second - ends.first) * phase
        }
        if (isAsleep(now)) {
            snapshot["energy"] = SLEEP_ENERGY
            snapshot["sleepiness"] = SLEEP_SLEEPINESS
        } else {
            applyWakeRamp(now)
        }

        val hours = YoruPrismParams.float(ctx, YoruPrismParams.CHAR_REGRESS_HOURS).coerceAtLeast(1f)
        if (dt > 0f) {
            val kEmo = (1f - exp(-dt / (hours * 3600f))).coerceIn(0f, 1f)
            val kRel = (1f - exp(-dt / (hours * 3f * 3600f))).coerceIn(0f, 1f)
            for ((name, base) in EMOTION_BASELINES) {
                snapshot[name] = snapshot[name] + (base - snapshot[name]) * kEmo
            }
            for ((name, base) in RELATION_BASELINES) {
                snapshot[name] = snapshot[name] + (base - snapshot[name]) * kRel
            }
            snapshot["loneliness"] = snapshot["loneliness"] + RATE_LONELINESS_SEC * dt
            snapshot["attachment"] = snapshot["attachment"] + RATE_ATTACHMENT_SEC * dt
        }

        clampHidden()
        recomputeDerived()
    }

    fun isAsleep(now: Long = System.currentTimeMillis()): Boolean {
        val sleep = YoruPrismParams.float(ctx, YoruPrismParams.CHAR_SLEEP_HOUR)
        val wake = YoruPrismParams.float(ctx, YoruPrismParams.CHAR_WAKE_HOUR)
        if (sleep == wake) return false
        val h = hourF(now)
        return if (sleep < wake) h >= sleep && h < wake else h >= sleep || h < wake
    }

    private fun applyWakeRamp(now: Long) {
        val sleep = YoruPrismParams.float(ctx, YoruPrismParams.CHAR_SLEEP_HOUR)
        val wake = YoruPrismParams.float(ctx, YoruPrismParams.CHAR_WAKE_HOUR)
        if (sleep == wake) return
        val sinceMin = ((hourF(now) - wake + 24f) % 24f) * 60f
        if (sinceMin >= WAKE_RAMP_MINUTES) return
        val w = (sinceMin / WAKE_RAMP_MINUTES).coerceIn(0f, 1f)
        snapshot["energy"] = SLEEP_ENERGY + (snapshot["energy"] - SLEEP_ENERGY) * w
        snapshot["sleepiness"] = SLEEP_SLEEPINESS + (snapshot["sleepiness"] - SLEEP_SLEEPINESS) * w
    }

    private fun hourF(millis: Long): Float {
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        return cal.get(Calendar.HOUR_OF_DAY) +
            cal.get(Calendar.MINUTE) / 60f + cal.get(Calendar.SECOND) / 3600f
    }

    private fun dayPhase(millis: Long): Float {
        val rise = YoruPrismParams.float(ctx, YoruPrismParams.CHAR_RISE_HOUR)
        val rampHours = YoruPrismParams.int(ctx, YoruPrismParams.CHAR_RAMP_MINUTES).coerceAtLeast(1) / 60f
        val riseEnd = rise + rampHours
        val fall = maxOf(YoruPrismParams.float(ctx, YoruPrismParams.CHAR_FALL_HOUR), riseEnd + 0.01f)
        val fallEnd = fall + rampHours
        val h = hourF(millis)
        return when {
            h < rise -> 0f
            h < riseEnd -> (h - rise) / rampHours
            h < fall -> 1f
            h < fallEnd -> 1f - (h - fall) / rampHours
            else -> 0f
        }.coerceIn(0f, 1f)
    }

    private fun hourOf(millis: Long): Int =
        Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.HOUR_OF_DAY)

    private suspend fun persistSnapshot(reason: String, label: CharacterLabel) {
        dao.insertSnapshot(
            CharacterSnapshotEntity(
                values = snapshot.serialize(),
                reason = reason,
                label = label.name
            )
        )
        dao.trimSnapshots(keep = 500)
    }

    fun bridgeToHeartbeat() {
        val map = currentMap()
        val affinity011 = CharacterVariable.normalized("affinity", map["affinity"] ?: 0f)
        val trust011 = CharacterVariable.normalized("trust", map["trust"] ?: 0.5f)
        val intimacy011 = CharacterVariable.normalized("intimacy", map["intimacy"] ?: 0.1f)
        val k = (0.10f + 0.83f * (0.55f * affinity011 + 0.30f * trust011 + 0.15f * intimacy011)).coerceIn(0.10f, 0.93f)
        val cid = valuesCid ?: ConversationPrefs.currentId(ctx)
        HeartbeatPrefs.setK(ctx, cid, k)

        val valence011 = CharacterVariable.normalized("valence", map["valence"] ?: 0f)
        val tension011 = CharacterVariable.normalized("tension", map["tension"] ?: 0.5f)
        val anger011 = CharacterVariable.normalized("anger", map["anger"] ?: 0.5f)
        val mood = ((valence011 - tension011 * 0.3f - anger011 * 0.2f) * 2f - 1f).coerceIn(-1f, 1f) * 0.5f
        HeartbeatPrefs.setMood(ctx, cid, mood)

        audit("BRIDGE_K_M", "c$cid K=%.2f M=%+.2f".format(k, mood))
    }

    private fun startTick(scope: CoroutineScope, tickMillis: Long) {
        scope.launch(Dispatchers.IO) {
            var lastPersist = 0L
            while (true) {
                kotlinx.coroutines.delay(tickMillis)
                try {
                    if (!tickEnabled) continue
                    val now = System.currentTimeMillis()
                    val last = lastTickAt().let { if (it <= 0L) now else it }
                    val dtSec = (now - last) / 1000f
                    if (dtSec > 0f) {
                        tick(dtSec)
                        setLastTickAt(now)
                    }
                    if (now - lastPersist >= 60_000L) {
                        lastPersist = now
                        persistSnapshot("tick 生理+情绪/关系演化", activeLabel)
                        bridgeToHeartbeat()
                    }
                } catch (e: Exception) {
                    DebugLogger.log(DebugLevel.ERROR, "CHAR", "tick 异常: ${e.message}")
                }
            }
        }
    }
}

object CharacterHolder {
    @Volatile
    private var _e: CharacterStateEngine? = null

    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun current(): CharacterStateEngine? = _e

    fun get(ctx: Context): CharacterStateEngine =
        _e ?: synchronized(this) {
            _e ?: CharacterStateEngine(ctx.applicationContext).also { _e = it }
        }

    fun ensureInitialized(ctx: Context) = get(ctx).init(appScope)
}
