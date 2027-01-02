package com.yoruprism.app.ui.components

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DebugLevel(val color: Long) {
    INFO(0xFFFFFFFF),
    CALC(0xFF00FFFF),
    HIT(0xFF00E676),
    SKIP(0xFF9E9E9E),
    API(0xFF448AFF),
    PARSE(0xFFAB47BC),
    WARN(0xFFFFEB3B),
    ERROR(0xFFF44336),
    STATE(0xFFFF9800),
    POOL(0xFFF48FB1);

    companion object {
        /** old 8S buffer of (color). keep needed helpers here. */
    }
}

data class DebugEntry(
    val time: String,
    val level: DebugLevel,
    val tag: String,
    val msg: String,
    val count: Int = 1
)

object DebugLogger {
    private const val MAX = 1000

    private const val PROBE_MAX = 200

    private const val TAG = "YoruPrism"

    const val TAG_PROBE = "YoruPrismProbe"

    private val _entries = MutableStateFlow<List<DebugEntry>>(emptyList())
    val entries: StateFlow<List<DebugEntry>> = _entries.asStateFlow()

    private val _probeEntries = MutableStateFlow<List<DebugEntry>>(emptyList())

    val probeEntries: StateFlow<List<DebugEntry>> = _probeEntries.asStateFlow()

    @Volatile
    var overlayOn = false

    @Volatile
    var probeInMainTag = false

    private val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    fun log(level: DebugLevel, tag: String, msg: String) {
        val line = "[$tag] $msg"
        when (level) {
            DebugLevel.ERROR -> Log.e(TAG, line)
            DebugLevel.WARN -> Log.w(TAG, line)
            DebugLevel.INFO -> Log.i(TAG, line)
            else -> Log.d(TAG, line)
        }
        push(_entries, level, tag, msg, MAX)
    }

    fun probe(level: DebugLevel, tag: String, msg: String) {
        if (probeInMainTag) Log.d(TAG, "[$tag] $msg")
        Log.d(TAG_PROBE, "[$tag] $msg")
        val cur = _probeEntries.value
        val last = cur.lastOrNull()
        if (last != null && last.msg == msg && last.tag == tag && last.level == level) {
            val merged = last.copy(time = now(), count = last.count + 1)
            _probeEntries.value = cur.dropLast(1) + merged
        } else {
            push(_probeEntries, level, tag, msg, PROBE_MAX)
        }
    }

    private fun push(flow: MutableStateFlow<List<DebugEntry>>, level: DebugLevel, tag: String, msg: String, max: Int) {
        val entry = DebugEntry(now(), level, tag, msg)
        flow.value = (flow.value + entry).takeLast(max)
    }

    private fun now(): String = ts.format(Date())

    fun clear() { _entries.value = emptyList() }

    fun clearProbe() { _probeEntries.value = emptyList() }
}
