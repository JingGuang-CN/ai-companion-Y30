package com.y30.app.tools

import android.content.Context
import com.y30.app.data.NotifRecord
import com.y30.app.data.Y30Database
import com.y30.app.data.Y30Params
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「谁来找我了」的读取侧：把通知捕获到的他人消息查成 AI 可读的文本。
 *
 * 两种用途：
 * - [recent]：你离开的这段时间，谁来找过你（默认只看聊天类 im，条数与截断走设置参数）；
 * - [search]：AI 主动翻历史记录——"张三上周跟我说了什么""微信里提过回款的事"。
 *
 * 边界：只返回本地数据库里的记录；服务未授权时如实说"没在监听"，
 * 不把"没有记录"包装成"没人找你"（两者含义不同）。
 */
object NotifTools {

    private val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())

    private fun limit(context: Context): Int = Y30Params.int(context, Y30Params.DATA_LIMIT)
    private fun perItem(context: Context): Int = Y30Params.int(context, Y30Params.DATA_ITEM_CHARS)

    /**
     * 最近 [minutes] 分钟内的消息（minutes<=0 表示不限时，取最近 limit 条）。
     * [onlyIm] 默认 true：只返回聊天类，过滤掉下载完成/系统更新等噪音。
     */
    suspend fun recent(
        context: Context,
        minutes: Int = 0,
        onlyIm: Boolean = true,
        includeOther: Boolean = false
    ): String {
        val dao = Y30Database.get(context).notifDao()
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

        val listening = com.y30.app.service.Y30NotifListener.isRunning()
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

    /** 按联系人 / 应用 / 内容关键词翻历史。 */
    suspend fun search(context: Context, keyword: String, appName: String = ""): String {
        val kw = keyword.trim()
        if (kw.isBlank()) return "（缺少关键词）"
        val dao = Y30Database.get(context).notifDao()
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

    /** 供系统提示词使用的简短统计（"有没有人最近找你"）。 */
    suspend fun brief(context: Context, minutes: Int = 120): String {
        val dao = Y30Database.get(context).notifDao()
        val since = System.currentTimeMillis() - minutes * 60_000L
        val rows = dao.since(since, 100).filter { it.kind == "im" }
        if (rows.isEmpty()) return ""
        val who = rows.map { "${it.appLabel}·${it.title.ifBlank { "某会话" }}" }.distinct().take(5)
        return "最近 $minutes 分钟内有 ${rows.size} 条他人消息（${who.joinToString("、")}）"
    }
}
