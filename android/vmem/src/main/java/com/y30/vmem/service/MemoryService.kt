package com.y30.vmem.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

/**
 * 跨进程向量记忆服务（运行在 :vmem 独立进程）。
 * 主包 Y30 通过隐式绑定（action=com.y30.vmem.IMemoryService）连接本服务。
 */
class MemoryService : Service() {

    private val stub = MemoryServiceStub(this)

    override fun onCreate() {
        super.onCreate()
        stub.preload()
        Log.d(TAG, "MemoryService started, preload requested")
    }

    override fun onBind(intent: Intent?): IBinder = stub

    override fun onDestroy() {
        super.onDestroy()
        Log.d(TAG, "MemoryService destroyed")
    }

    private companion object {
        const val TAG = "Y30Vmem"
    }
}