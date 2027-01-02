package com.y30.app.test

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.y30.app.data.Message
import com.y30.app.data.Y30Database
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

class ImportMessagesReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.y30.app.IMPORT_MESSAGES"
        const val REL_PATH = "y30-import/messages.json"

        const val EXTRA_CLEAR = "clear"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val app = context.applicationContext
        val f = File(app.getExternalFilesDir(null), REL_PATH)
        if (!f.exists()) {
            DebugLogger.log(DebugLevel.ERROR, "IMPORT", "找不到 $REL_PATH")
            return
        }
        val msgs = try {
            val arr = JSONArray(f.readText(Charsets.UTF_8))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val role = o.optString("role").trim()
                val text = o.optString("text").trim()
                if (role !in setOf("user", "assistant") || text.isEmpty()) return@mapNotNull null
                Message(
                    role = role,
                    text = text,
                    createdAt = o.optLong("createdAt", System.currentTimeMillis())
                )
            }
        } catch (e: Exception) {
            DebugLogger.log(DebugLevel.ERROR, "IMPORT", "解析失败：${e.message}")
            return
        }

        DebugLogger.log(DebugLevel.WARN, "IMPORT", "开始导入历史对话 ${msgs.size} 条…")
        val clearFirst = intent.getBooleanExtra(EXTRA_CLEAR, true)
        scope.launch {
            val dao = Y30Database.get(app).messageDao()
            val cid = com.y30.app.data.ConversationPrefs.DEFAULT_ID
            if (clearFirst) {
                runCatching { dao.clearByConversation(cid) }
                DebugLogger.log(DebugLevel.WARN, "IMPORT", "已清空主对话原有消息，准备写入新对话")
            }
            var ok = 0
            var fail = 0
            var firstErr = ""
            try {
                val ids = dao.insertAll(msgs)
                ok = ids.size
            } catch (e: Exception) {
                fail = msgs.size
                firstErr = e.message ?: e.javaClass.simpleName
            }
            android.util.Log.i("Y30IMPORT", "done ok=$ok fail=$fail total=${msgs.size} firstErr=$firstErr")
            if (ok > 0) Y30Database.get(app).conversationDao().touch(cid, System.currentTimeMillis())
            DebugLogger.log(
                DebugLevel.INFO, "IMPORT",
                "导入完成：成功 $ok / ${msgs.size} 条" +
                    (if (firstErr.isEmpty()) "" else "，失败 $fail（$firstErr）") +
                    "（替换模式=$clearFirst）"
            )
        }
    }
}
