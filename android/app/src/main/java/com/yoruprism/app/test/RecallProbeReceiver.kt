package com.yoruprism.app.test

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.yoruprism.app.memory.MemoryStore
import com.yoruprism.app.ui.components.DebugLevel
import com.yoruprism.app.ui.components.DebugLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

class RecallProbeReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION = "com.yoruprism.app.RECALL_PROBE"
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

        private val questions = listOf(
            "R1-低血压", "我血压怎么样？容易晕吗？",
            "R2-身份", "我是男娘吗？",
            "R3-学业", "我是不是住宿生？手机要上交吗？",
            "R4-护肤", "我的脸起皮该涂什么？",
            "R5-专名", "孙天岑是谁？",
            "R6-饮食", "我喜欢吃什么零食？",
            "R7-作息", "我平常几点睡？会熬夜吗？",
            "R8-关系", "我怎么看待大肥鱼？",
            "R9-身高", "我多高？",
            "R10-通勤", "我上学怎么去？坐几号线？",
            "F1", "我身体有什么毛病？",
            "F2", "跟我说说我自己。"
        )
    }

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION) return
        val store = MemoryStore(context.applicationContext)
        DebugLogger.log(DebugLevel.WARN, "RECALL", "召回探针开始，共 ${questions.size / 2} 题…")
        scope.launch {
            var i = 0
            while (i < questions.size) {
                val label = questions[i]
                val q = questions[i + 1]
                i += 2
                val hits = store.search(q, 5)
                val lines = if (hits.isEmpty()) "（无命中）"
                else hits.joinToString("  ;  ") { h -> "${h.content}[s${h.state}/imp${h.imp}]" }
                android.util.Log.i("YORUPRISM_RECALL", "$label 问「$q」→ 召回${hits.size}条：$lines")
                DebugLogger.log(DebugLevel.PARSE, "RECALL", "$label 问「$q」→ 召回${hits.size}条：$lines")
            }
            DebugLogger.log(DebugLevel.INFO, "RECALL", "召回探针完成")
        }
    }
}
