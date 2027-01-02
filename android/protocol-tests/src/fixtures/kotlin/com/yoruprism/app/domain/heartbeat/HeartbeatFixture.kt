package com.yoruprism.app.domain.heartbeat

import android.content.Context

object HeartbeatAudit {
    val events = mutableListOf<String>()
    fun append(context: Context, cid: String, event: String, text: String) { events += event }
}

object HeartbeatPrefs {
    fun lastProactive(context: Context, cid: String): Long = 0
}

object DayType {
    enum class Kind(val label: String) { RESTDAY("休息日"), HARD_CLASS("补课/加班日") }
    fun setF3Override(context: Context, key: String, kind: Kind) = Unit
}
