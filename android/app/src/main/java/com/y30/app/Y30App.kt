package com.y30.app

import android.app.Application
import com.y30.app.data.ProfileV2
import com.y30.app.prompt.EditablePrompts

/**
 * 应用入口。两件事：把 applicationContext 交给 [EditablePrompts]（让纯 Kotlin 的口吻文案读取点
 * 也能读到用户改写过的正文），以及执行一次性的对话档案 v1→v2 迁移。
 *
 * 不在这里预加载数据库 / 模型客户端，保持启动路径与改造前一致。
 */
class Y30App : Application() {
    override fun onCreate() {
        super.onCreate()
        EditablePrompts.init(this)
        // 档案迁移：只补不覆盖、重复执行无副作用（内部有一次性标记）。
        // 放主线程是因为档案只有几百字节到几 KB 的 JSON，且必须在任何读取之前完成。
        runCatching { ProfileV2.ensureMigrated(this) }
    }
}
