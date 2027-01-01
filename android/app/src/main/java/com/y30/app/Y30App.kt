package com.y30.app

import android.app.Application
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.ProfileV2

/**
 * 应用入口。两件事：把 applicationContext 交给 [BuiltinPrompts]（让纯 Kotlin 的提示词注入点
 * 也能读到用户改写过的提示词），以及执行一次性的对话档案 v1→v2 迁移。
 *
 * 不在这里预加载数据库 / 模型客户端，保持启动路径与改造前一致。
 */
class Y30App : Application() {
    override fun onCreate() {
        super.onCreate()
        BuiltinPrompts.init(this)
        // 档案迁移：只补不覆盖、重复执行无副作用（内部有一次性标记）。
        // 放主线程是因为档案只有几百字节到几 KB 的 JSON，且必须在任何读取之前完成。
        runCatching { ProfileV2.ensureMigrated(this) }
    }
}
