package com.y30.app.prompt

import android.content.Context
import com.y30.app.data.Prompt
import com.y30.app.data.PromptPrefs
import com.y30.app.data.ProfileV2
import com.y30.app.data.Y30Database

/**
 * 用户自撰提示词（「设置 → 提示词 → 自撰提示词」里写的那几张卡片）的唯一读取口。
 *
 * 简化后规则只有两条，不再有按 key / 按内容 SHA 的逐条覆盖：
 * 1. 全局：提示词页里存在的条目默认都发送；某条在卡片上被关掉，进全局关闭名单（[PromptPrefs]）。
 * 2. 按对话：对话档案里只有一个总闸「使用我写的提示词」（`prompts.custom_enabled`）。
 *
 * 生效顺序按更新时间旧→新（最近编辑的排最后，对模型约束力更强）。
 * 主聊天、通话、主动消息三处都调这里，保证是同一份人格。
 */
object CustomPrompts {

    suspend fun active(app: Context, cid: String): List<Prompt> {
        if (!ProfileV2.customPromptsEnabled(app, cid)) return emptyList()
        val disabled = PromptPrefs.disabledIds(app)
        return Y30Database.get(app).promptDao().getAllOnce()
            .filter { it.content.isNotBlank() && it.id !in disabled }
    }

    suspend fun activeText(app: Context, cid: String): String =
        active(app, cid).joinToString("\n\n") { it.content.trim() }
}
