package com.yoruprism.app.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

object ConversationProfile {

    private const val PREFS = "yoruprism_conversation_profiles"
    private const val PREFIX = "p:"

    const val DOMAIN_PARAM = "param"
    const val DOMAIN_API = "api"
    const val DOMAIN_TTS = "tts"
    const val DOMAIN_SCRIPT = "script"
    const val DOMAIN_PERM = "perm"

    val DOMAINS = listOf(DOMAIN_PARAM, DOMAIN_API, DOMAIN_TTS, DOMAIN_SCRIPT, DOMAIN_PERM)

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
        fun allowSet(): Set<String>? = if (whitelistMode) whitelist else null
    }

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    internal fun prefsOf(c: Context) = prefs(c)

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
        ConversationPrefs.ensureMigrated(c)
        return prefs(c).all.keys
            .filter { it.startsWith(PREFIX) }
            .map { it.removePrefix(PREFIX) }
            .filter { it.isNotBlank() }
            .sorted()
    }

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

    fun setValues(c: Context, cid: String, serialized: String) {
        update(c, cid) { it.copy(values = serialized) }
    }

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
