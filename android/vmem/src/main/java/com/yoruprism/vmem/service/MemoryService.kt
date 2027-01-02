package com.yoruprism.vmem.service

import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.util.Log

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
        const val TAG = "YoruPrismVmem"
    }
}
