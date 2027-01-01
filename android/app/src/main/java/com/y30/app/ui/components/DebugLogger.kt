package com.y30.app.ui.components

import android.util.Log
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 心跳/调试图层：轻量环形日志缓冲，线程安全，供 [DebugLogOverlay] 叠加层读取。
 * 级别与颜色对齐心跳设计文档第八步（开发期半透明日志叠加层）。
 */
enum class DebugLevel(val color: Long) {
    INFO(0xFFFFFFFF),   // 白：心跳触发、状态切换
    CALC(0xFF00FFFF),   // 青：公式计算结果
    HIT(0xFF00E676),    // 绿：抽中
    SKIP(0xFF9E9E9E),   // 灰：未抽中
    API(0xFF448AFF),    // 蓝：请求/响应/耗时
    PARSE(0xFFAB47BC),  // 紫：AI 输出解析
    WARN(0xFFFFEB3B),   // 黄：限流、重试
    ERROR(0xFFF44336),  // 红：401/403/502/超时
    STATE(0xFFFF9800),  // 橙：状态机迁移
    POOL(0xFFF48FB1);   // 粉：储存池入池/重试/DEAD

    companion object {
        /** old 8S buffer of (color). keep needed helpers here. */
    }
}

/**
 * 一条日志。[count] > 1 表示这是「连续相同内容」被合并后的条目
 * （探针每 8 秒刷一次、内容几乎一样，不合并会把缓冲刷满、把真正有用的日志挤出去）。
 */
data class DebugEntry(
    val time: String,
    val level: DebugLevel,
    val tag: String,
    val msg: String,
    val count: Int = 1
)

/**
 * 应用级日志层（类似系统日志）：
 *  - 每次 [log] 都会 **双写**：(1) 应用内环形缓冲（叠加层/日志页可读）(2) Android 系统日志 logcat，
 *  - **常驻记录**：不依赖任何开关，程序里发生的近几乎任何事件都会入缓冲，可用 `adb logcat -s Y30` 实时查看。
 *  - [overlayOn] 仅控制“聊天页是否显示叠加层”，不影响是否记录。
 *
 * ## 探针日志独立（2026-10）
 *
 * 心跳探针（`[HB] 探针#N ...`）每 8 秒写一条，一天上万条，会把日常日志彻底淹没。
 * 现在把它拆成**独立的通道**：
 * - 单独的缓冲 [probeEntries] / [probeFlow]（不混进 [entries]）；
 * - 单独的 logcat tag **Y30Probe**（`adb logcat -s Y30` 看不到它，需要 `-s Y30Probe`）；
 * - 连续相同/近似的探针行会被**折叠**成一条并计数（显示为 ×N），不再刷屏。
 *
 * 用法：探针类日志统一调 [probe]。
 */
object DebugLogger {
    /** 日常日志缓冲上限。 */
    private const val MAX = 1000

    /** 探针缓冲上限（折叠后条目数，通常只有几十条）。 */
    private const val PROBE_MAX = 200

    private const val TAG = "Y30"

    /** 探针独立 logcat tag：与日常日志分开，`adb logcat -s Y30Probe` 单独看。 */
    const val TAG_PROBE = "Y30Probe"

    private val _entries = MutableStateFlow<List<DebugEntry>>(emptyList())
    val entries: StateFlow<List<DebugEntry>> = _entries.asStateFlow()

    private val _probeEntries = MutableStateFlow<List<DebugEntry>>(emptyList())

    /** 探针日志（独立通道，不混入日常日志）。 */
    val probeEntries: StateFlow<List<DebugEntry>> = _probeEntries.asStateFlow()

    /** 是否在聊天页右上角显示半透明叠加层（不控制记录与否）。 */
    @Volatile
    var overlayOn = false

    /**
     * 是否在 logcat 的日常 tag（Y30）里**也**输出探针行。默认关。
     * 关掉后探针只出现在 Y30Probe 这个 tag 里，`adb logcat -s Y30` 就清清爽爽。
     */
    @Volatile
    var probeInMainTag = false

    private val ts = SimpleDateFormat("HH:mm:ss.SSS", Locale.US)

    /** 写一条日常日志（双写：应用内缓冲 + logcat/tag=Y30）。 */
    fun log(level: DebugLevel, tag: String, msg: String) {
        // 1) 写 logcat（与系统日志一致，可被 adb logcat 观察）
        val line = "[$tag] $msg"
        when (level) {
            DebugLevel.ERROR -> Log.e(TAG, line)
            DebugLevel.WARN -> Log.w(TAG, line)
            DebugLevel.INFO -> Log.i(TAG, line)
            else -> Log.d(TAG, line)
        }
        // 2) 写应用内环形缓冲（UI 可读）
        push(_entries, level, tag, msg, MAX)
    }

    /**
     * 写一条**探针**日志（独立通道）。
     *
     * 与 [log] 的差别：
     * - 只进 [probeEntries]，**绝不进** [entries]，日志页/叠加层的日常视图不会被它淹没；
     * - logcat 走独立的 [TAG_PROBE]（除非 [probeInMainTag] 打开）；
     * - 连续相同内容会被折叠成一条并累加计数（×N），避免每 8 秒刷屏。
     */
    fun probe(level: DebugLevel, tag: String, msg: String) {
        // logcat：独立 tag
        if (probeInMainTag) Log.d(TAG, "[$tag] $msg")
        Log.d(TAG_PROBE, "[$tag] $msg")
        // 应用内：独立缓冲 + 折叠
        val cur = _probeEntries.value
        val last = cur.lastOrNull()
        if (last != null && last.msg == msg && last.tag == tag && last.level == level) {
            // 内容完全一致 → 折叠（更新时间戳，计数 +1）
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

    /** 清空日常日志（不动探针）。 */
    fun clear() { _entries.value = emptyList() }

    /** 清空探针日志（不动日常）。 */
    fun clearProbe() { _probeEntries.value = emptyList() }
}
