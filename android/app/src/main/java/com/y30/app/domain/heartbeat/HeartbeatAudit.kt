package com.y30.app.domain.heartbeat

import android.content.Context
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 心跳关键事件的**持久化**审计（SharedPreferences 环形文本，跨进程重启不丢）。
 *
 * 为什么需要它：原先所有证据只在 [com.y30.app.ui.components.DebugLogger] 的内存环形缓冲（1000 条）
 * 和 logcat 里。而探针每 2 秒一条，几分钟就能把 `[GATE]`、`概率门抽中`、`模型门放行` 这些
 * 真正有用的行冲出缓冲区；进程一重启更是全丢 —— 这正是「15 天零触发」长期无法证伪的原因。
 *
 * P3 起**按对话分份**（键 `lines.c<cid>`，同一个 SP 文件，`cat y30_hb_audit.xml` 仍能一次看全）：
 * 多个对话并行心跳后，若还共用一条环形缓冲，两个对话各写几行就会互相挤掉对方的证据。
 * 老键 `lines` 保留只读，用 [textAll] 可以把历史和所有对话按时间顺序拼出来。
 *
 * 只记**低频关键事件**（抽中、模型门原始输出、解析结果、生成结果、落库/失败），不记每拍探针。
 * 读取：`adb shell run-as com.y30.app cat shared_prefs/y30_hb_audit.xml`，或设置页调试区。
 */
object HeartbeatAudit {

    private const val PREFS = "y30_hb_audit"
    private const val KEY_LEGACY = "lines"
    private const val MAX_LINES = 200
    private const val MAX_DETAIL = 500

    private fun keyOf(cid: String) = "lines.c$cid"

    private val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())

    /** 追加一条。同一条里的换行会被压平，保证一行一条、可直接 cat 查看。 */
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

    /** 某个对话的审计全文（最新在最后）。 */
    fun text(ctx: Context, cid: String): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(keyOf(cid), "") ?: ""

    /** 全部：老全局历史 + 每个对话，按行排序（时间前缀可直接比较）。 */
    fun textAll(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val all = sp.all
        val chunks = ArrayList<String>()
        (all[KEY_LEGACY] as? String)?.takeIf { it.isNotBlank() }?.let { chunks += it }
        all.keys.filter { it.startsWith("lines.c") }.sorted()
            .forEach { k -> (all[k] as? String)?.takeIf { it.isNotBlank() }?.let { chunks += it } }
        return chunks.joinToString("\n").lineSequence()
            .filter { it.isNotBlank() }
            .sortedBy { it.take(14) }   // "MM-dd HH:mm:ss" 前缀，字典序即时间序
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
