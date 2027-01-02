package com.y30.app

import android.app.Application
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.ProfileV2

class Y30App : Application() {
    override fun onCreate() {
        super.onCreate()
        BuiltinPrompts.init(this)
        runCatching { ProfileV2.ensureMigrated(this) }
    }
}
