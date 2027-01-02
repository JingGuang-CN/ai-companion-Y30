package com.yoruprism.app.tools

import android.content.Context
import com.yoruprism.app.data.NotifRecord
import com.yoruprism.app.data.YoruPrismDatabase
import com.yoruprism.app.data.YoruPrismParams
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object NotifTools {

    private val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    private fun limit(context: Context): Int = YoruPrismParams.int(context, YoruPrismParams.DATA_LIMIT)
    private fun perItem(context: Context): Int = YoruPrismParams.int(context, YoruPrismParams.DATA_ITEM_CHARS)

    suspend fun recent(
        context: Context,
        minutes: Int = 0,
        onlyIm: Boolean = true,
        includeOther: Boolean = false
    ): String {
        val dao = YoruPrismDatabase.get(context).notifDao()
        val n = limit(context)
        val rows = if (minutes > 0) {
            val since = System.currentTimeMillis() - minutes * 60_000L
            dao.since(since, n * 4)
        } else {
            dao.recent(n * 4)
        }
        val filtered = rows.filter {
            when {
                it.kind == "im" -> true
                onlyIm && !includeOther -> false
                else -> includeOther
            }
        }.take(n)

        val listening = com.yoruprism.app.service.YoruPrismNotifListener.isRunning()
        val head = when {
            listening -> "⚠ 注意：以下只是底部通知栏里出现过的消息，不是完整聊天记录；如需完整内容，可让用户打开对应应用再读屏。"
            else -> "⚠ 通知监听未开启（设置 → 辅助·权限 →「通知使用权」），下方是历史记录（开启后才会持续更新）。"
        }
        if (filtered.isEmpty()) {
            val total = dao.count()
            return "$head\n" +
                if (minutes > 0) "（最近 ${minutes} 分钟内没有捕获到他人消息；数据库共 $total 条历史记录）"
                else "（没有捕获到他人消息；数据库共 $total 条历史记录）"
        }
        val sb = StringBuilder(head).append('\n')
        if (minutes > 0) sb.append("最近 ${minutes} 分钟内的消息：\n") else sb.append("最近的他人消息：\n")
        for (r in filtered) {
            sb.append("· [").append(fmt.format(Date(r.postedAt))).append("] ")
                .append(r.appLabel)
                .append("｜").append(r.title.ifBlank { "（无标题）" })
                .append("：「").append(r.content.take(perItem(context)))
                .append("」\n")
        }
        return sb.toString().trim()
    }

    suspend fun search(context: Context, keyword: String, appName: String = ""): String {
        val kw = keyword.trim()
        if (kw.isBlank()) return "（缺少关键词）"
        val dao = YoruPrismDatabase.get(context).notifDao()
        val n = limit(context)
        var rows = dao.search(kw, n * 3)
        if (appName.isNotBlank()) {
            val pkg = AppControl.search(context, appName).firstOrNull()?.pkg
            if (pkg != null) rows = rows.filter { it.pkg == pkg }
        }
        if (rows.isEmpty()) return "（没有找到包含「$kw」的消息记录）"
        val shown = rows.filter { it.kind == "im" }.ifEmpty { rows }.take(n)
        return buildString {
            append("包含「$kw」的消息记录（${shown.size} 条）：\n")
            shown.forEach { r ->
                append("· [").append(fmt.format(Date(r.postedAt))).append("] ")
                    .append(r.appLabel).append("｜").append(r.title.ifBlank { "（无标题）" })
                    .append("：「").append(r.content.take(perItem(context))).append("」\n")
            }
            if (rows.size > shown.size) append("……还有 ${rows.size - shown.size} 条未列出\n")
        }.trim()
    }

    suspend fun brief(context: Context, minutes: Int = 120): String {
        val dao = YoruPrismDatabase.get(context).notifDao()
        val since = System.currentTimeMillis() - minutes * 60_000L
        val rows = dao.since(since, 100).filter { it.kind == "im" }
        if (rows.isEmpty()) return ""
        val who = rows.map { "${it.appLabel}·${it.title.ifBlank { "某会话" }}" }.distinct().take(5)
        return "最近 $minutes 分钟内有 ${rows.size} 条他人消息（${who.joinToString("、")}）"
    }
}
