package com.y30.app.test

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.y30.app.memory.MemoryStore
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.io.File

/**
 * 向量记忆的批量填充入口（测试/导入用）。
 *
 * 两条数据源，按优先级：
 * 1. **外部导入文件**（优先）：`{外部私有目录}/y30-import/memories.json`
 *    由 `adb push` 放进 `/sdcard/Android/data/com.y30.app/files/y30-import/memories.json`，
 *    格式 `[{"content":"...","type":0,"importance":0.9}, ...]`。
 *    这是「把离线提炼好的真实记忆灌进手机」的正式通道，见 scripts/y30_memory/。
 * 2. 内置种子 [SeedMemories]：外部文件不存在时的压力测试数据。
 *
 * 触发：`adb shell am broadcast -a com.y30.app.SEED_MEMORY`
 *
 * 说明：不用 goAsync（其 10s 限制撑不住批量嵌入），onReceive 立即起后台协程，
 * 完成后在「日志管理」里记一条汇总。
 */
class SeedMemoryReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.y30.app.SEED_MEMORY"

        /** 外部导入文件相对外部私有目录的路径。 */
        const val IMPORT_REL = "y30-import/memories.json"

        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        /** 读取外部导入文件；不存在或解析失败返回 null。 */
        fun readImportFile(ctx: Context): List<Triple<String, Int, Float>>? {
            val f = File(ctx.getExternalFilesDir(null), IMPORT_REL)
            if (!f.exists()) return null
            return try {
                val arr = JSONArray(f.readText(Charsets.UTF_8))
                val out = ArrayList<Triple<String, Int, Float>>(arr.length())
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val c = o.optString("content").trim()
                    if (c.length < 6) continue
                    val t = o.optInt("type", 0).coerceIn(0, 2)
                    val imp = o.optDouble("importance", 0.8).toFloat().coerceIn(0f, 1f)
                    out.add(Triple(c, t, imp))
                }
                out
            } catch (e: Exception) {
                DebugLogger.log(DebugLevel.ERROR, "MEM", "导入文件解析失败：${e.message}")
                null
            }
        }
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val app = context.applicationContext
        val store = MemoryStore(app)

        val imported = readImportFile(app)
        val items = imported ?: SeedMemories.items
        val srcLabel = if (imported != null) "外部导入文件（${imported.size} 条）" else "内置种子"
        val total = items.size

        DebugLogger.log(DebugLevel.WARN, "MEM", "开始批量写入记忆，来源：$srcLabel，共 $total 条…")
        scope.launch {
            var ok = 0
            var skip = 0
            for ((content, type, importance) in items) {
                val id = store.write(content, type, importance)
                if (id > 0) ok++ else skip++
                if (ok > 0 && ok % 20 == 0) {
                    DebugLogger.log(DebugLevel.INFO, "MEM", "填充进度：已成功 $ok / $total")
                }
            }
            DebugLogger.log(DebugLevel.INFO, "MEM", "填充完成：成功 $ok 条，跳过 $skip 条（来源：$srcLabel）")
        }
    }
}
