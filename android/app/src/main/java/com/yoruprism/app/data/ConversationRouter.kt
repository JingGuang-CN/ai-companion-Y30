package com.yoruprism.app.data

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

object ConversationRouter {

    @Volatile
    private var pending: String = ""

    private val _requests = MutableSharedFlow<String>(extraBufferCapacity = 4)

    val requests: SharedFlow<String> = _requests

    fun requestOpen(cid: String) {
        if (cid.isBlank()) return
        pending = cid
        _requests.tryEmit(cid)
    }

    fun consumePending(): String {
        val v = pending
        pending = ""
        return v
    }
}
