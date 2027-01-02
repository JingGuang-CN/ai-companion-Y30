package com.yoruprism.app.domain.heartbeat

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object HeartbeatAudit {

    private const val PREFS = "yoruprism_hb_audit"
    private const val KEY_LEGACY = "lines"
    private const val MAX_LINES = 200
    private const val MAX_DETAIL = 500

    private fun keyOf(cid: String) = "lines.c$cid"

    private val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    @Synchronized
    fun append(ctx: Context, cid: String, event: String, detail: String = "") {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val flat = detail.replace('\n', ' ').replace('\r', ' ').take(MAX_DETAIL)
        val line = "${ts.format(Date())} | c$cid | $event | $flat"
        val k = keyOf(cid)
        val old = sp.getString(k, "") ?: ""
        val kept = old.lineSequence().filter { it.isNotBlank() }.toList()
        val next = (kept + line).takeLast(MAX_LINES).joinToString("\n")
        sp.edit().putString(k, next).apply()
    }

    fun text(ctx: Context, cid: String): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(keyOf(cid), "") ?: ""

    fun textAll(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val all = sp.all
        val chunks = ArrayList<String>()
        (all[KEY_LEGACY] as? String)?.takeIf { it.isNotBlank() }?.let { chunks += it }
        all.keys.filter { it.startsWith("lines.c") }.sorted()
            .forEach { k -> (all[k] as? String)?.takeIf { it.isNotBlank() }?.let { chunks += it } }
        return chunks.joinToString("\n").lineSequence()
            .filter { it.isNotBlank() }
            .sortedBy { it.take(14) }
            .joinToString("\n")
    }

    fun clear(ctx: Context, cid: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(keyOf(cid)).apply()
    }

    fun clearAll(ctx: Context) {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val e = sp.edit()
        sp.all.keys.filter { it == KEY_LEGACY || it.startsWith("lines.c") }.forEach { e.remove(it) }
        e.apply()
    }
}
