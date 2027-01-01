package com.y30.app.domain.character

import android.content.Context
import com.y30.app.data.ConversationProfile
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ProfileV2
import com.y30.app.data.Y30Params
import com.y30.app.domain.heartbeat.HeartbeatPrefs
import kotlin.math.exp
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import java.util.Calendar

/**
 * 角色黑盒状态引擎。
 *
 * 职责：
 * - 内存持有当前 26 个变量的工作值（从 Room 最新快照恢复，否则用默认值）。
 * - [applyDelta]：消费 L3 通道产出的"增量 + 标签"，经 [CharacterRules] 折算/钳制后落库并写快照+审计。
 * - [tick]：周期性演化生理变量（精力掉、困意随时刻、饥饿涨、健康慢变量、压力缓释），写快照。
 * - [bridgeToHeartbeat]：把派生出的 K（关系健康）与心情 M 折算进 [HeartbeatPrefs]，让现有心跳公式零改动照常工作。
 * - 黑盒/开盒：日常为黑盒（用户不可改）；开发者开盒态仅可在设置页只读查看数值与时间线，不能改。
 */
class CharacterStateEngine(private val ctx: Context) {

    /** 当前工作快照（内存副本；与 Room 最新快照同步恢复）。 */
    val snapshot: CharacterSnapshot = CharacterSnapshot()

    /** 上轮生效的标签。 */
    var activeLabel: CharacterLabel = CharacterLabel.NONE
        private set

    /** 开盒标志：为 true 时开发者设置页才能查看数值时间线。默认 false（黑盒，用户端完全隐藏）。 */
    var openBox: Boolean = false

    @Volatile
    private var initialized = false

    /**
     * 内存里这套数值**属于哪个对话**（-1 = 还没载入过，按 current_id 兜底）。
     *
     * 为什么需要：`current_id` 在切换对话时会先变、数值后载入，两者有短暂错位；
     * 心跳的 K/M 若按 `current_id` 写，切换瞬间会把旧对话的心情记到新对话头上（P3 后各对话独立记账，这个错会留痕）。
     */
    @Volatile
    private var valuesCid: String? = null

    private val dao = com.y30.app.data.Y30Database.get(ctx).let {
        it.characterDao()
    }

    private val prefs = ctx.getSharedPreferences("y30_character", Context.MODE_PRIVATE)

    private companion object {
        /** 旧实现的一个 tick 周期（秒）。下方速率都标注了它对应的旧"每 8 秒"原值，便于核对未走样。 */
        const val LEGACY_STEP_SEC = 8f

        /** 补算时的分段粒度（秒）：段越小昼夜项越准，60 秒足够且循环次数可控。 */
        const val STEP_SEC = 60f

        /** 单次补算上限（秒）= 7 天。各变量早已饱和，再往上算没有意义。 */
        const val MAX_CATCHUP_SEC = 604_800f

        // —— 以下均为"每秒"速率，括号内是对应的旧值（每 8 秒）——
        // 带 ★ 的四个本次调整过：旧速率把"快慢方向"弄反了（饥饿要两天才饿、孤独一小时就顶满）。
        // 调整依据是"希望这个量在多久后到达边界"，不是手感微调，具体时长已在注释里写明。
        const val RATE_ENERGY_SEC = 0.001f            // 旧 0.008；清醒时约 28 小时耗尽
        const val RATE_SLEEPINESS_SEC = 0.00025f      // 旧 0.002；向时段目标值趋近，时间常数约 67 分钟
        const val RATE_HUNGER_SEC = 0.0022f           // ★ 旧 0.004 每秒 0.0005；20 → 100 约 10 小时（旧值需 44 小时）
        const val RATE_HEALTH_RECOVER_SEC = 0.000025f // 旧 0.0002
        const val RATE_HEALTH_ERODE_SEC = 0.000125f   // 旧 0.001
        const val RATE_STRESS_SEC = 0.0011f           // ★ 旧 0.002 每秒 0.00025；20 → 0 约 5 小时（旧值需 22 小时）
        // ★ 用户 2026-11-07 拍板：孤独「30 分钟上升 1 点」，即 1/1800 点每秒。
        // 旧值 0.004/秒（叠上调制系数后约 0.0019/秒 ≈ 每 9 分钟 1 点、约 15 小时顶满）仍然过快。
        // 原来还叠了一层依恋/社交电量调制（系数 0.35~1.0），会让实际速率随状态浮动、不可预期，
        // 且高依恋时又会变快 —— 这次一并去掉，改成可精确核对的定速：0→100 需要 50 小时（约两天）。
        const val LONELINESS_POINT_SEC = 1800f
        const val RATE_LONELINESS_SEC = 1f / LONELINESS_POINT_SEC
        const val RATE_ATTACHMENT_SEC = 0.0001f       // ★ 旧 0.004 每秒 0.0005；约 +8.6/天（旧值 2 天就顶满）

        /** 情绪每"旧 8 秒"的衰减比例（旧 0.015），实际按指数折算到任意步长。 */
        const val EMOTION_DECAY_PER_STEP = 0.015f

        /** 吃饱后的饥饿值（一顿饭吃下去，饥饿降到这个数）。 */
        const val EATEN_HUNGER = 18f

        /**
         * 「不饥饿」对应的 hunger 值。**注意方向：hunger 越高越饿**（100=饿得难受），
         * 所以"不饥饿"是**低值**。20 与默认基线、[EATEN_HUNGER]（刚吃饱的 18）同档，
         * 语义就是"她一直不饿"。
         */
        const val UNHUNGRY = 20f

        /**
         * 隐藏态 hunger 的固定值（[hungerHidden] 打开时生效）。
         *
         * 用户拍板取 [UNHUNGRY]：本意是"她始终不饿"。早前一度取 60，那是把方向记反了——
         * 60 在引擎口径里是"确实饿了"（分档 ≥60 即"肚子在叫"）。
         */
        const val HIDDEN_HUNGER = UNHUNGRY

        /** 每聊一轮，困意上涨多少（长篇聊天会让人犯困，尤其深夜）。 */
        const val CHAT_SLEEPINESS_PER_TURN = 1.0f

        /** 用户每输入一轮，孤独扣多少（用户 2026-11-07 拍板：一轮 -10）。 */
        const val CHAT_LONELINESS_PER_TURN = 10f

        /**
         * 2026-11-13 用户决策：**生理 5 变量只随时间变化**。
         * 它们不再接受聊天轮次、L3 增量、进食事件或任何累积积分 —— 旧模型「只增不减 +
         * coerceIn(0,100)」正是困意一路顶到 100、其它量顶死在 0/100 的根因。
         */
        val TIME_ONLY = setOf("energy", "sleepiness", "stress", "hunger", "health")

        /**
         * 时间曲线端点：Pair(夜间/回落后的值, 白天/上升后的值)。
         * 5:30 起 30 分钟内从「夜间值」走到「白天值」，21:30 起 30 分钟内走回去，中间保持。
         * 困意刻意反相：夜里最困、白天最清醒。
         */
        val TIME_TARGETS = mapOf(
            "energy" to Pair(15f, 90f),
            "sleepiness" to Pair(82f, 12f),
            "stress" to Pair(8f, 38f),
            "hunger" to Pair(20f, 70f),
            "health" to Pair(88f, 95f)
        )

        /** 情绪瞬态向中性回归的基准（孤独略偏 20，代表一个人待着时的常态）。 */
        /**
         * 睡眠段（2026-11-14）：「困」第一次真的接上行为。
         *
         * 此前 sleepiness 只是**形容词**——它不进心跳任何判据，凌晨三点照样能主动发消息；
         * 22:00–05:30 又恒定 82（夜间端点），八小时一格不动，p3（≥85）永远够不到。
         * 现在多一个独立的「入睡/醒来」窗口：睡着时精力压到 [SLEEP_ENERGY]、困意拉到 [SLEEP_SLEEPINESS]，
         * 心跳整段跳过主动开口，行为提示词换成「被叫醒」那一句。
         */
        const val SLEEP_ENERGY = 5f
        const val SLEEP_SLEEPINESS = 95f

        /** 醒来后的过渡（分钟）：从睡着的值线性走到当时的昼夜目标，避免睁眼就满格。 */
        const val WAKE_RAMP_MINUTES = 45f
        val EMOTION_BASELINES = mapOf(
            "valence" to 0f, "arousal" to 0f, "tension" to 0f,
            "anger" to 0f, "affection" to 0f, "loneliness" to 20f
        )

        /** 关系类变量向默认值软回归，时间常数取情绪的 3 倍，保留长期相处的变化。 */
        val RELATION_BASELINES = mapOf(
            "affinity" to 0f, "trust" to 50f, "intimacy" to 10f, "attachment" to 10f,
            "fear_of_target" to 0f, "obsession" to 0f, "possessiveness" to 0f
        )
    }

    /**
     * 上次 tick 的时刻（毫秒）。跨进程死亡 / 手机重启后据此补算，见 [init]。
     *
     * 为什么必须落盘而不能放内存：进程被杀时内存里的值一起没了，而那恰恰是最需要补算的场景。
     */
    private fun lastTickAt(): Long = prefs.getLong("last_tick_at", 0L)
    private fun setLastTickAt(ms: Long) { prefs.edit().putLong("last_tick_at", ms).apply() }

    /**
     * 开关的按对话读取：本对话档案里有这个键就用它，否则回落全局 SP。
     *
     * 为什么不用 `isComplete()` 门槛：缺键时 [ProfileV2.bool] 的默认值就是全局值，
     * 两种情况结果一样，少一次判断；而写入必须区分（见 [setFlag]），否则会把半个档案写脏。
     */
    private fun flag(path: String, key: String, def: Boolean): Boolean =
        ProfileV2.bool(ctx, ConversationPrefs.currentId(ctx), path, prefs.getBoolean(key, def))

    /** 开关的按对话写入：档案完整（套过预设 / 迁移过）时只改本对话，否则沿用全局。 */
    private fun setFlag(path: String, key: String, v: Boolean) {
        val cid = ConversationPrefs.currentId(ctx)
        if (ProfileV2.isComplete(ctx, cid)) ProfileV2.putBool(ctx, cid, path, v)
        else prefs.edit().putBoolean(key, v).apply()
    }

    /**
     * 时间驱动开关：是否启用 tick 演化生理变量。**默认开**（2026-10 改为默认开）。
     *
     * 为什么改：用户问"困意真的会随真实时间变化吗"，答案是"会，但前提是开着"。
     * 而它原来默认关，于是所有"随时间自然变化"（精力下降、饥饿上涨、夜里犯困）
     * 在默认配置下**全都不存在**，只剩 L3 一次 ±12 的抖动。这跟"角色是活的"这个核心设定相矛盾。
     * 现在默认开：角色会随时间真实衰老；想暂停可在设置里关掉（关掉期间不补算）。
     *
     * v2：按对话。codex 类对话把 `character.tick` 置 0 后，该对话不演化、也不补算。
     */
    var tickEnabled: Boolean
        get() = flag(ProfileV2.C_TICK, "tick_enabled", true)
        set(v) {
            setFlag(ProfileV2.C_TICK, "tick_enabled", v)
            // 开启的那一刻重置基准时间：之前关着的时段不该被追认为"角色在活着"——
            // 用户是现在才让它开始活的，补算那段会把积压的时间一口气算进去。
            if (v) setLastTickAt(System.currentTimeMillis())
        }

    /** L3 通道开关：是否在每轮主回复后调用 LLM 产出变量增量。默认关，避免未经确认而吃 API。 */
    var l3Enabled: Boolean
        get() = flag(ProfileV2.C_L3, "l3_enabled", false)
        set(v) = setFlag(ProfileV2.C_L3, "l3_enabled", v)

    /** 行为指示注入开关：是否在生成回复时把「当前心理状态」折算成文字拼进系统提示。零 API 开销，默认开。 */
    var behaviorEnabled: Boolean
        get() = flag(ProfileV2.C_BEHAVIOR, "behavior_enabled", true)
        set(v) = setFlag(ProfileV2.C_BEHAVIOR, "behavior_enabled", v)

    /** 黑盒/开盒开关。 */
    var openBoxPref: Boolean
        get() = flag(ProfileV2.D_OPEN_BOX, "open_box", false)
        set(v) = setFlag(ProfileV2.D_OPEN_BOX, "open_box", v)

    /**
     * 「隐藏饥饿」开关（默认开）：
     * - 对 AI：hunger 不再出现在状态正文（[CharacterBehavior.factualState]）与 L3 提示词
     *   （[CharacterJudge.judge] 的允许调整清单 + 当前值）里——AI 完全读不到它；
     * - 对后台：变量照常存在，tick 照常按 [RATE_HUNGER_SEC] 演化，派生公式（专注/耐心）
     *   照常引用它，但对外快照里的值被钳在 [HIDDEN_HUNGER]；开关关掉即完全恢复真实演化。
     *
     * 为什么不是从变量表里删掉：模型只是"看不到"，不改变 tick 与公式的接线，随时可逆。
     */
    var hungerHidden: Boolean
        get() = flag(ProfileV2.C_HUNGER, "hunger_hidden", true)
        set(v) = setFlag(ProfileV2.C_HUNGER, "hunger_hidden", v)

    /**
     * 「隐藏饥饿」只影响**给 AI 的提示词**，不改后台数值。
     *
     * 旧实现每拍把 `snapshot["hunger"]` 钳回 20，等于把生理变量焊死在固定值 ——
     * 这与「只随时间变化」直接冲突。现在由 CharacterBehavior.factualState 与
     * CharacterJudge 的可见变量过滤负责隐身，后台照常跑时间曲线与派生公式。
     */
    private fun clampHidden() {
        // 保留函数体为空：调用点是历史接线，去掉调用会牵动多处；语义已改为「不钳制」。
    }

    fun init(scope: CoroutineScope, tickMillis: Long = 8_000L) {
        if (initialized) return
        initialized = true
        // 从 Room 恢复最新快照
        scope.launch(Dispatchers.IO) {
            dao.firstSnapshot()?.let { snap ->
                snapshot.deserialize(snap.values)
                activeLabel = parseLabel(snap.label)
            }
            // 按对话独立数值：Room 恢复完成后再叠加「当前对话」档案。
            // 放在恢复之后很关键 —— 若用户在协程跑起来之前就切了对话，这里读到的
            // current_id 已是最新值，载入的也就是最新对话的数值，不会被旧 Room 快照覆盖。
            loadConversationValues(ctx, ConversationPrefs.currentId(ctx))
            // —— 时间差补算 ——
            // tick 的语义是「过了多少真实时间，就演化多少」，而循环只在进程活着时才转：
            // 进程被杀、手机重启、doze 把 delay 推到几十分钟，都会让它少转很多圈。
            // 所以这里不看「转了多少圈」，只读上次落盘的时间戳，按 Δt 一次性补足。
            // 开关关着时不补算 —— 关掉即「暂停」，暂停期间的时间不再追溯。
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

    /** 全量当前值（可变 + 派生）Map，供 L3 提示词与开发页展示。 */
    fun currentMap(): Map<String, Float> {
        val out = HashMap(snapshot.toMap())
        out.putAll(CharacterRules.computeDerived(snapshot))
        return out
    }

    /** 导出当前 26 变量的序列化快照，供按对话存档与 SHA-256 结算使用。 */
    fun snapshotSerialized(): String = snapshot.serialize()

    /**
     * 载入某个对话的独立数值。
     *
     * 没有档案时（新对话第一次进入）**以当前状态为起点**给它建档：她是同一个人，
     * 换个话题窗口不该突然从默认值重来；建档之后各对话各自独立演化、互不干扰。
     * 需要彻底重来时由开盒页调 [resetConversationValues]。
     *
     * tick 按真实时间补算只作用于「当前活跃对话」的数值；被切走的对话冻结在离开那一刻，
     * 回来时接着演化，不会在后台偷偷变化 —— 这样退出时的 SHA-256 对比才有意义。
     */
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

    /** 把本对话的数值重置回变量表默认值。 */
    fun resetConversationValues(c: Context, cid: String) {
        valuesCid = cid
        for (d in CharacterVariable.all) snapshot[d.name] = d.def
        recomputeDerived()
        ConversationProfile.setValues(c, cid, snapshot.serialize())
    }

    /**
     * 重算派生变量并**写回快照**。每次演化（tick / L3 增量）后调用。
     *
     * 原实现只把派生值放在返回值里、从不写回，于是 computeDerived 里
     * `s["willpower"] * 0.6f` 这类"读上一轮自己"的项永远读到 def 常数 ——
     * 一阶平滑退化成常数偏置。写回后平滑才真正生效，派生值也会随快照一起落库。
     */
    private fun recomputeDerived() {
        for ((k, v) in CharacterRules.computeDerived(snapshot)) snapshot[k] = v
    }

    /**
     * 应用一次 L3 增量。所有具体步进 / 钳制 / 标签覆盖都经由 [CharacterRules]。
     * @param delta 变量名 → 增量（为正升高，为负降低）
     * @param important 本增量是否属于"伤害/背叛类"重大负事件（触发信任急跌等）
     * @param label 本条要激活的病娇例外标签
     * @param reason 变更理由（落库与审计用）
     */
    suspend fun applyDelta(
        delta: Map<String, Float>,
        important: Boolean,
        label: CharacterLabel,
        reason: String,
        ate: Boolean = false
    ) {
        if (delta.isEmpty() && label == CharacterLabel.NONE && !ate) return

        // 1) 标签覆盖：病娇好感倒挂等，直接改写好感来源；基线抑制之后再处置。
        val labelAffinity = CharacterRules.labelForcesAffinity(label)

        // 2) 应用各可变变量的增量（按基线步进缩放 + 范围钳制）。
        //    TIME_ONLY 五项已改为纯时间函数，L3 的增减一律忽略，避免「只随时间变化」被旁路。
        for ((name, d) in delta) {
            if (name in TIME_ONLY) continue
            if (CharacterVariable.def(name)?.mutable != true) continue   // 派生变量不接受 L3 直达
            val scaled = CharacterRules.scaleDelta(name, d, important)
            snapshot[name] = snapshot[name] + scaled
        }

        // 2.5) 进食事件同样不再改 hunger：它现在只由钟点决定。保留 ate 参数是为了不破坏
        //      L3 裁决的结构，这里只如实记一条审计，不写数值。
        if (ate) audit("EAT", "进食事件已记录（饥饿由时间曲线决定，不再被进食改写）")
        // 隐藏态：以上增量/进食写入的 hunger 一律钳回固定值（对外不可见，也不允许被 L3 改动）
        clampHidden()

        // 3) 常规基线：信任低压制好感（病娇标签激活时豁免该抑制）
        if (label == CharacterLabel.NONE) {
            val inh = CharacterRules.affinityInhibition(snapshot)
            if (inh != 0f) snapshot["affinity"] = snapshot["affinity"] + inh
        }

        // 4) 若标签强制了好感值，直接写入
        if (labelAffinity != null) snapshot["affinity"] = labelAffinity

        // 5) 病娇类变量仅当标签激活时才允许增长（执念/占有欲门控）
        if (label == CharacterLabel.NONE) {
            if (snapshot["obsession"] > 0f) snapshot["obsession"] = snapshot["obsession"] * 0.98f // 自然缓慢回落
            if (snapshot["possessiveness"] > 0f) snapshot["possessiveness"] = snapshot["possessiveness"] * 0.98f
        }

        activeLabel = label
        recomputeDerived()   // 派生值写回，让下一轮的自引用项读到本轮结果
        persistSnapshot("L3：$reason", label)
        bridgeToHeartbeat()
        audit("APPLY_DELTA", "增量${delta.size}项 标签=${label.name} ${reason}")
    }

    /**
     * 聊了一轮：困意小幅上升（并顺带压精力）。
     *
     * 修的是用户提的问题——"困意会不会随聊天时长变化"。旧实现里困意**只**由 tick 按钟点演化，
     * 你和它聊三小时，困意一分不动。真实的人聊久了会累，尤其深夜。
     *
     * 幅度刻意保守：每轮 +1（约 100 轮顶满），深夜（23:00-05:00）翻倍。
     * 不让它盖过钟点主导的时间演化——毕竟"凌晨一点很困"主要是钟点的功劳。
     */
    fun onChatTurn() {
        // 2026-11-13 决策：生理 5 变量只随时间变化，聊天轮次不再 +困意 / -精力。
        // 旧实现每轮 +1、深夜翻倍，正是「困意只增不减」的另一个来源（白天没有反向项抵消）。
        // 保留这个方法是为了不改动 runCharacterL3 的调用结构，这里只重算派生值。
        recomputeDerived()
    }

    /**
     * 用户输入一轮（聊天文字 / 图片 / 通话里说完一句）：孤独按 [CHAT_LONELINESS_PER_TURN] 扣减。
     *
     * 用户 2026-11-07 拍板："只要用户输入，就以每轮 -10 的速度扣除"。
     *
     * 为什么不挂在 [onChatTurn] 上：那个方法目前只在 L3 通道开启（默认关）时由
     * ChatViewModel.runCharacterL3() 调用，挂在那里等于默认配置下完全不生效。
     * 这里由各输入入口直接调用，与 L3、心跳、AI 主动消息解耦 —— AI 主动开口不算用户输入，不扣。
     *
     * 落库：立即写一次快照，避免"发完消息就杀进程"把扣减丢掉（tick 要 60 秒才落一次）。
     * 孤独不参与 [bridgeToHeartbeat] 的 K/M 公式，所以这里不需要折算心跳。
     */
    suspend fun onUserInput() {
        val before = snapshot["loneliness"]
        // CharacterSnapshot.set 会自动钳到变量量程 [-100, 100]，无需手动 clamp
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

    /**
     * tick 演化（2026-11-13 重写）：**生理 5 变量是钟点的纯函数**，不再做累积积分。
     *
     * 旧模型的问题：`energy -= rate*dt`（只减）、`sleepiness` 向目标缓慢趋近且聊天每轮 +1、
     * `hunger/loneliness/attachment` 只增，最后统一 `coerceIn(0,100)` —— 于是困意只增不减、
     * 多个变量长期钉死在 0 或 100。现在直接按当前时刻算目标值并赋值：
     * 无论离线多久、Doze 推迟了多少次，结果只取决于「现在是几点」，可核对、无漂移。
     *
     * 关系/情绪变量保留「随对话内容变化」的陪伴感，但各自加一个指数软回归项，
     * 使它们在无人互动时缓慢回到基准，而不是永远停在极限值。
     *
     * @param dtSec 真实经过的秒数，只用于软回归的积分；对生理变量无影响。
     */
    fun tick(dtSec: Float) {
        if (!tickEnabled) return          // 关掉 = 暂停，不演化也不补算
        val dt = dtSec.coerceAtMost(MAX_CATCHUP_SEC)

        // 1) 生理：5:30 起 30 分钟升到白天值、21:30 起 30 分钟回落到夜间值，中间保持。
        val now = System.currentTimeMillis()
        val phase = dayPhase(now)
        for ((name, ends) in TIME_TARGETS) {
            snapshot[name] = ends.first + (ends.second - ends.first) * phase
        }
        // 1b) 睡眠段覆盖：睡着时不再走昼夜曲线，精力/困意直接取睡眠值；
        //     刚醒的前 45 分钟再从睡眠值线性走回当时的昼夜目标（否则醒来会从 5 一步跳到 90）。
        if (isAsleep(now)) {
            snapshot["energy"] = SLEEP_ENERGY
            snapshot["sleepiness"] = SLEEP_SLEEPINESS
        } else {
            applyWakeRamp(now)
        }

        // 2) 软回归：指数逼近基准，dt 越大逼近越多（用 1-e^(-dt/τ) 而非"每段固定乘一次"，
        //    避免大步长补算时因分段数不同而得到不同结果）。
        val hours = Y30Params.float(ctx, Y30Params.CHAR_REGRESS_HOURS).coerceAtLeast(1f)
        if (dt > 0f) {
            val kEmo = (1f - exp(-dt / (hours * 3600f))).coerceIn(0f, 1f)
            val kRel = (1f - exp(-dt / (hours * 3f * 3600f))).coerceIn(0f, 1f)
            for ((name, base) in EMOTION_BASELINES) {
                snapshot[name] = snapshot[name] + (base - snapshot[name]) * kEmo
            }
            for ((name, base) in RELATION_BASELINES) {
                snapshot[name] = snapshot[name] + (base - snapshot[name]) * kRel
            }
            // 独处仍让孤独/依恋缓慢上浮，但被上面的回归项拉住，最终稳定在基准附近而非 100。
            snapshot["loneliness"] = snapshot["loneliness"] + RATE_LONELINESS_SEC * dt
            snapshot["attachment"] = snapshot["attachment"] + RATE_ATTACHMENT_SEC * dt
        }

        clampHidden()                     // 语义已改为「不钳制」，仅保留接线
        recomputeDerived()
    }

    /**
     * 是否处于睡眠段（入睡时刻 ≤ 现在 < 醒来时刻，允许跨零点）。
     *
     * 睡眠窗口与「开始回落 / 开始上升」**解耦**：回落只表示精力降到当日最低，
     * 入睡才表示「停止主动、被叫醒才回话」。两者故意不做联动——回落 21:30 之后
     * 仍有一个多小时可以清醒着聊天，这是真人也会有的状态。
     *
     * 入睡时刻与醒来时刻相同 = 不睡（该功能等于关闭），避免长度为零的窗口反复抖动。
     */
    fun isAsleep(now: Long = System.currentTimeMillis()): Boolean {
        val sleep = Y30Params.float(ctx, Y30Params.CHAR_SLEEP_HOUR)
        val wake = Y30Params.float(ctx, Y30Params.CHAR_WAKE_HOUR)
        if (sleep == wake) return false
        val h = hourF(now)
        return if (sleep < wake) h >= sleep && h < wake else h >= sleep || h < wake
    }

    /** 醒来后的线性过渡：醒来时刻起 [WAKE_RAMP_MINUTES] 内，精力/困意从睡眠值走到昼夜目标。 */
    private fun applyWakeRamp(now: Long) {
        val sleep = Y30Params.float(ctx, Y30Params.CHAR_SLEEP_HOUR)
        val wake = Y30Params.float(ctx, Y30Params.CHAR_WAKE_HOUR)
        if (sleep == wake) return
        val sinceMin = ((hourF(now) - wake + 24f) % 24f) * 60f
        if (sinceMin >= WAKE_RAMP_MINUTES) return
        val w = (sinceMin / WAKE_RAMP_MINUTES).coerceIn(0f, 1f)
        snapshot["energy"] = SLEEP_ENERGY + (snapshot["energy"] - SLEEP_ENERGY) * w
        snapshot["sleepiness"] = SLEEP_SLEEPINESS + (snapshot["sleepiness"] - SLEEP_SLEEPINESS) * w
    }

    /** 某时刻的小时数（0..24 浮点，含分秒）。 */
    private fun hourF(millis: Long): Float {
        val cal = Calendar.getInstance().apply { timeInMillis = millis }
        return cal.get(Calendar.HOUR_OF_DAY) +
            cal.get(Calendar.MINUTE) / 60f + cal.get(Calendar.SECOND) / 3600f
    }

    /**
     * 昼夜相位：0 = 夜间端点，1 = 白天端点。
     * 上升锚点默认 5:30、回落锚点默认 21:30，过渡时长默认 30 分钟，均可在
     * 「设置 → 参数调整 → 情感时钟」调整。
     */
    private fun dayPhase(millis: Long): Float {
        val rise = Y30Params.float(ctx, Y30Params.CHAR_RISE_HOUR)
        val rampHours = Y30Params.int(ctx, Y30Params.CHAR_RAMP_MINUTES).coerceAtLeast(1) / 60f
        val riseEnd = rise + rampHours
        // 回落锚点必须晚于上升结束；用户填反时自动顺延，避免出现负长度的过渡段。
        val fall = maxOf(Y30Params.float(ctx, Y30Params.CHAR_FALL_HOUR), riseEnd + 0.01f)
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

    /** 取某时刻的钟点（0-23）。 */
    private fun hourOf(millis: Long): Int =
        Calendar.getInstance().apply { timeInMillis = millis }.get(Calendar.HOUR_OF_DAY)

    /** 落库当前快照并节流。 */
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

    /** 把派生结果折算成心跳所需 K / M。K=关系健康，M=心情。 */
    fun bridgeToHeartbeat() {
        val map = currentMap()
        // K：由好感/信任/亲密复合而成，映射到心跳原文范围 [0.10, 0.93]
        val affinity011 = CharacterVariable.normalized("affinity", map["affinity"] ?: 0f)
        val trust011 = CharacterVariable.normalized("trust", map["trust"] ?: 0.5f)
        val intimacy011 = CharacterVariable.normalized("intimacy", map["intimacy"] ?: 0.1f)
        val k = (0.10f + 0.83f * (0.55f * affinity011 + 0.30f * trust011 + 0.15f * intimacy011)).coerceIn(0.10f, 0.93f)
        // 写到**这套数值所属的对话**头上（见 [valuesCid]），不是「此刻正在看的对话」——
        // 切换对话时两者会短暂错位，写错会把 A 的心情记到 B 的心跳上。
        val cid = valuesCid ?: ConversationPrefs.currentId(ctx)
        HeartbeatPrefs.setK(ctx, cid, k)

        // M：效价复合（含紧张/愤怒反向），映射 [ -0.5, +0.5 ]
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
                    // 按"真实流逝"推进，而不是假定的固定周期：Doze 会把上面的 delay 一路推迟，
                    // 若按固定 8s 累加就会漏算。以上次落盘时刻为基准，这种漂移自动被吸收。
                    val last = lastTickAt().let { if (it <= 0L) now else it }
                    val dtSec = (now - last) / 1000f
                    if (dtSec > 0f) {
                        tick(dtSec)
                        setLastTickAt(now)
                    }
                    if (now - lastPersist >= 60_000L) { // 每 60s 落库一次
                        lastPersist = now
                        persistSnapshot("tick 生理+情绪/关系演化", activeLabel)
                        bridgeToHeartbeat() // 孤独/依恋/情绪漂移折算回 K/M，驱动心跳主动性
                    }
                } catch (e: Exception) {
                    DebugLogger.log(DebugLevel.ERROR, "CHAR", "tick 异常: ${e.message}")
                }
            }
        }
    }
}

/**
 * 角色状态引擎的单例持有者：让聊天（驱动 L3/心跳折算）与设置页（开发开盒只读）共用同一个实例与状态。
 */
object CharacterHolder {
    @Volatile
    private var _e: CharacterStateEngine? = null

    /**
     * 引擎初始化专用作用域：**进程级**，不随任何页面退出而取消。
     *
     * 为什么不能用页面的 rememberCoroutineScope：[CharacterStateEngine.init] 是
     * 「先同步置 initialized=true，再在协程里读库恢复快照」。若传入页面作用域，
     * 用户点进设置页又立刻返回时协程会被取消 —— 状态没载入、标志却已置位，
     * 之后再也不会重试，情感数值就永久停在默认值。初始化只依赖 Context，不依赖页面，
     * 所以放进程级作用域是正确归属。
     */
    private val appScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    fun current(): CharacterStateEngine? = _e

    fun get(ctx: Context): CharacterStateEngine =
        _e ?: synchronized(this) {
            _e ?: CharacterStateEngine(ctx.applicationContext).also { _e = it }
        }

    /** 幂等初始化（init 内部有 initialized 闸门）。设置页只读展示前调用。 */
    fun ensureInitialized(ctx: Context) = get(ctx).init(appScope)
}