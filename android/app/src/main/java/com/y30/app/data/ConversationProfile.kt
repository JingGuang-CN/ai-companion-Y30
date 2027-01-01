package com.y30.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 按对话隔离的配置档案。
 *
 * 为什么用 SharedPreferences + JSON 而不是 Room：
 * - [Y30Database] 仍挂着 `fallbackToDestructiveMigration()`，新增 entity/改版本只要漏写一条
 *   MIGRATION 就会在升级时清库（聊天记录、日记、脚本、角色快照全丢）。档案属于"配置"，
 *   走 SP 完全不碰 schema，零迁移风险。
 * - 档案每次读写都很小（一个 JSON 串），不需要索引与关联查询。
 *
 * 一个 cid 对应一条 JSON。字段缺失一律按默认处理，方便将来加字段而不必写迁移。
 * 注意：和 [ConversationPrefs] 一样是跨进程可读的 SP；常驻心跳服务与 UI 进程各自持有
 * SP 实例缓存，极端情况下可能短暂不一致，因此结算写入用 commit() 而非 apply()。
 */
object ConversationProfile {

    private const val PREFS = "y30_conversation_profiles"
    private const val PREFIX = "p:"

    /** 通用覆盖层的作用域。key 一律用 `domain:key` 拼接，见 [overrideKey]。 */
    const val DOMAIN_PARAM = "param"      // 参数调整 / 多轮对话
    const val DOMAIN_API = "api"          // API 配置
    const val DOMAIN_TTS = "tts"          // 语音合成
    const val DOMAIN_SCRIPT = "script"    // 脚本启用名单
    const val DOMAIN_PERM = "perm"        // 工具 / 脚本权限白名单

    val DOMAINS = listOf(DOMAIN_PARAM, DOMAIN_API, DOMAIN_TTS, DOMAIN_SCRIPT, DOMAIN_PERM)

    /**
     * @param inject           是否向系统提示注入情感状态文本（按对话）。
     * @param whitelistMode    false = 全部内置提示词照常生效；true = 只放行 [whitelist] 里的 key。
     *                         单独留这个标志，是为了区分「没设置白名单」与「用户一条都不选」。
     * @param whitelist        启用的内置提示词 key（例如 behavior.sleepiness.p1）。
     * @param values           26 个情感变量的序列化快照，格式见 [CharacterRules.CharacterSnapshot.serialize]。
     * @param overrides        各作用域的按对话覆盖值，key = `domain:key`。
     * @param lastConfigHash   上次退出时「配置」部分的 SHA-256（不含会随时间演化的数值）。
     * @param lastFullHash     上次退出时的完整 SHA-256（配置 + 数值快照）。
     * @param lastExitAt       上次结算时间戳，仅用于幂等去重，不参与哈希。
     * @param preset           v2 预设来源（companion / codex / custom）；空串 = 还没套过预设的老档案。
     * @param cfg              v2 扁平配置（点分路径 → 字符串），见 [ProfileV2]。与 v1 字段并存，
     *                         过渡期各读取点先改读 cfg、读不到再回落 v1，不存在「一半新一半旧」的坏状态。
     */
    data class Profile(
        val inject: Boolean = true,
        val whitelistMode: Boolean = false,
        val whitelist: Set<String> = emptySet(),
        val values: String = "",
        val overrides: Map<String, String> = emptyMap(),
        val lastConfigHash: String = "",
        val lastFullHash: String = "",
        val lastExitAt: Long = 0L,
        val exitCount: Int = 0,
        val lastExitReason: String = "",
        val preset: String = "",
        val cfg: Map<String, String> = emptyMap()
    ) {
        /** null = 不筛选；非 null = 只放行集合内的 key。 */
        fun allowSet(): Set<String>? = if (whitelistMode) whitelist else null
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /** 仅供 [ProfileV2] 读写迁移标记用（SP 本身不对外暴露）。 */
    internal fun prefsOf(c: Context) = prefs(c)

    /**
     * 最近一次解析结果的单槽缓存。
     *
     * 为什么需要：档案从 v2 起会被**每个读取点**访问（参数、提示词开关、情感开关、心跳），
     * 一轮对话可能读几十次；每次 `JSONObject` 解析 2–5 KB 是纯浪费。
     * SP 的 `getString` 本身只是内存字典查找，所以用「原始串是否变化」判断失效，
     * 既不增加失效逻辑（写路径只有 [save] 一处），也能识别跨进程写入。
     */
    @Volatile private var cacheCid: String? = null
    @Volatile private var cacheRaw: String? = null
    @Volatile private var cacheProfile: Profile? = null

    fun get(c: Context, cid: String): Profile {
        val raw = prefs(c).getString(PREFIX + cid, null) ?: return Profile()
        if (cid == cacheCid && raw == cacheRaw) cacheProfile?.let { return it }
        val parsed = runCatching { fromJson(JSONObject(raw)) }.getOrElse { Profile() }
        cacheCid = cid
        cacheRaw = raw
        cacheProfile = parsed
        return parsed
    }

    fun save(c: Context, cid: String, p: Profile, sync: Boolean = false) {
        val ed = prefs(c).edit().putString(PREFIX + cid, toJson(p).toString())
        if (sync) ed.commit() else ed.apply()
    }

    fun update(c: Context, cid: String, sync: Boolean = false, block: (Profile) -> Profile): Profile {
        val next = block(get(c, cid))
        save(c, cid, next, sync)
        return next
    }

    fun exists(c: Context, cid: String): Boolean = prefs(c).contains(PREFIX + cid)

    fun allCids(c: Context): List<String> {
        // UUID 化后键名里不再有可解析的数字；迁移必须已经跑过，否则会读出旧的数字键。
        ConversationPrefs.ensureMigrated(c)
        return prefs(c).all.keys
            .filter { it.startsWith(PREFIX) }
            .map { it.removePrefix(PREFIX) }
            .filter { it.isNotBlank() }
            .sorted()
    }

    /** 对话被删除时清掉孤儿档案。主对话（DEFAULT_ID）不允许删，所以不会误伤。 */
    fun delete(c: Context, cid: String) {
        prefs(c).edit().remove(PREFIX + cid).apply()
    }

    fun overrideKey(domain: String, key: String): String = "$domain:$key"

    fun override(c: Context, cid: String, domain: String, key: String): String? =
        get(c, cid).overrides[overrideKey(domain, key)]

    fun setOverride(c: Context, cid: String, domain: String, key: String, value: String) {
        update(c, cid) { p -> p.copy(overrides = p.overrides + (overrideKey(domain, key) to value)) }
    }

    fun removeOverride(c: Context, cid: String, domain: String, key: String) {
        update(c, cid) { p -> p.copy(overrides = p.overrides - overrideKey(domain, key)) }
    }

    fun setInject(c: Context, cid: String, on: Boolean) {
        update(c, cid) { it.copy(inject = on) }
    }

    fun setWhitelist(c: Context, cid: String, mode: Boolean, keys: Set<String>) {
        update(c, cid) { it.copy(whitelistMode = mode, whitelist = keys) }
    }

    /** 保存该对话的情感数值快照。 */
    fun setValues(c: Context, cid: String, serialized: String) {
        update(c, cid) { it.copy(values = serialized) }
    }

    /** 该对话是否已有独立数值快照；没有时调用方应回落到全局默认/Room 恢复流程。 */
    fun values(c: Context, cid: String): String? = get(c, cid).values.takeIf { it.isNotBlank() }

    private fun toJson(p: Profile): JSONObject = JSONObject().apply {
        put("v", 2)
        put("inject", p.inject)
        put("whitelistMode", p.whitelistMode)
        put("whitelist", JSONArray().apply { p.whitelist.sorted().forEach { put(it) } })
        put("values", p.values)
        put("overrides", JSONObject().apply {
            p.overrides.toSortedMap().forEach { (k, v) -> put(k, v) }
        })
        put("preset", p.preset)
        put("cfg", JSONObject().apply {
            p.cfg.toSortedMap().forEach { (k, v) -> put(k, v) }
        })
        put("lastConfigHash", p.lastConfigHash)
        put("lastFullHash", p.lastFullHash)
        put("lastExitAt", p.lastExitAt)
        put("exitCount", p.exitCount)
        put("lastExitReason", p.lastExitReason)
    }

    private fun fromJson(o: JSONObject): Profile {
        val wl = LinkedHashSet<String>()
        o.optJSONArray("whitelist")?.let { a ->
            for (i in 0 until a.length()) a.optString(i).takeIf { it.isNotBlank() }?.let { wl += it }
        }
        val ov = LinkedHashMap<String, String>()
        o.optJSONObject("overrides")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                ov[k] = obj.optString(k, "")
            }
        }
        val cfg = LinkedHashMap<String, String>()
        o.optJSONObject("cfg")?.let { obj ->
            val keys = obj.keys()
            while (keys.hasNext()) {
                val k = keys.next()
                cfg[k] = obj.optString(k, "")
            }
        }
        // v1 内存态迁移：老档案没有 cfg，只有 overrides["param:x"]。
        // 这里在**读取时**折算，不立即落盘——读旧档案绝不该触发写操作；
        // 等下一次 save 时会连同 cfg 一起写回，自然完成迁移（幂等）。
        if (cfg.isEmpty()) {
            ov.forEach { (k, v) ->
                if (k.startsWith("param:")) cfg["params." + k.substringAfter(':')] = v
            }
        }
        return Profile(
            inject = o.optBoolean("inject", true),
            whitelistMode = o.optBoolean("whitelistMode", false),
            whitelist = wl,
            values = o.optString("values", ""),
            overrides = ov,
            lastConfigHash = o.optString("lastConfigHash", ""),
            lastFullHash = o.optString("lastFullHash", ""),
            lastExitAt = o.optLong("lastExitAt", 0L),
            exitCount = o.optInt("exitCount", 0),
            lastExitReason = o.optString("lastExitReason", ""),
            preset = o.optString("preset", ""),
            cfg = cfg
        )
    }
}
