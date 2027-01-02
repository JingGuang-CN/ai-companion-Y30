package com.yoruprism.app

import android.app.Application
import com.yoruprism.app.data.BuiltinPrompts
import com.yoruprism.app.data.ProfileV2

class YoruPrismApp : Application() {
    override fun onCreate() {
        super.onCreate()
        BuiltinPrompts.init(this)
        runCatching { ProfileV2.ensureMigrated(this) }
    }
}
