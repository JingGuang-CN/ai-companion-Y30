package com.yoruprism.app.service

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.yoruprism.app.data.YoruPrismParams
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class YoruPrismAccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: YoruPrismAccessibilityService? = null
            private set
        private val mainHandler = Handler(Looper.getMainLooper())

        fun isRunning(): Boolean = instance != null

        @Volatile
        var lastForegroundPackage: String? = null

        internal fun updateForeground(pkg: String?) {
            if (!pkg.isNullOrBlank()) lastForegroundPackage = pkg
        }
    }

    val foregroundPackage: String?
        get() = lastForegroundPackage ?: runCatching {
            rootInActiveWindow?.packageName?.toString()
        }.getOrNull()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        runCatching {
            serviceInfo = serviceInfo.apply {
                flags = flags or AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS or
                    AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS
                notificationTimeout = 100
            }
        }
        updateForeground(foregroundPackage)
    }

    override fun onDestroy() {
        instance = null
        super.onDestroy()
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        val e = event ?: return
        when (e.eventType) {
            AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED,
            AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED,
            AccessibilityEvent.TYPE_WINDOWS_CHANGED -> {
                e.packageName?.toString()?.let { updateForeground(it) }
            }
        }
    }

    override fun onInterrupt() = Unit

    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        var result: T? = null
        val latch = CountDownLatch(1)
        var error: Throwable? = null
        mainHandler.post {
            try {
                result = block()
            } catch (t: Throwable) {
                error = t
            } finally {
                latch.countDown()
            }
        }
        latch.await(5, TimeUnit.SECONDS)
        error?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return result as T
    }

    fun snapshotText(): String = onMain {
        val root = rootInActiveWindow ?: return@onMain "（无前台屏幕可读：请确认无障碍已开启且有界面在前台）"
        val sb = StringBuilder()
        var count = 0
        val maxNodes = YoruPrismParams.int(this, YoruPrismParams.SCREEN_MAX_NODES)
        val maxDepth = YoruPrismParams.int(this, YoruPrismParams.SCREEN_MAX_DEPTH)
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(root to 0)
        while (stack.isNotEmpty() && count < maxNodes) {
            val (n, depth) = stack.removeLast()
            if (depth > maxDepth) continue
            val label = n.text?.toString()
            val desc = n.contentDescription?.toString()
            if (!label.isNullOrBlank() || !desc.isNullOrBlank()) {
                count++
                if (sb.isNotEmpty()) sb.append('\n')
                repeat(depth) { sb.append("· ") }
                sb.append(if (!label.isNullOrBlank()) label else desc)
                if (!label.isNullOrBlank() && !desc.isNullOrBlank()) sb.append("（").append(desc).append("）")
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { stack.add(it to depth + 1) }
            }
        }
        sb.toString().ifBlank { "（屏幕无可读文本）" }
    }

    fun snapshotDetailed(): String = onMain {
        val root = rootInActiveWindow ?: return@onMain "（无前台屏幕可读：请确认无障碍已开启且有界面在前台）"
        val pm = foregroundPackage
        val sb = StringBuilder()
        val head = StringBuilder("当前应用：").append(pm ?: "（未知）")
        val maxNodes = YoruPrismParams.int(this, YoruPrismParams.SCREEN_MAX_NODES)
        val maxDepth = YoruPrismParams.int(this, YoruPrismParams.SCREEN_MAX_DEPTH)
        var count = 0
        val stack = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
        stack.add(root to 0)
        val rect = Rect()
        while (stack.isNotEmpty() && count < maxNodes) {
            val (n, depth) = stack.removeLast()
            if (depth > maxDepth) continue
            val label = n.text?.toString()?.trim()
            val desc = n.contentDescription?.toString()?.trim()
            val shown = if (!label.isNullOrBlank()) label else desc
            if (!shown.isNullOrBlank() && n.isVisibleToUser) {
                count++
                n.getBoundsInScreen(rect)
                val cx = (rect.left + rect.right) / 2
                val cy = (rect.top + rect.bottom) / 2
                if (sb.isNotEmpty()) sb.append('\n')
                repeat(depth) { sb.append("· ") }
                sb.append('[').append(simpleClassName(n)).append("] ")
                sb.append(shown)
                sb.append(" (").append(cx).append(',').append(cy).append(')')
                if (n.isClickable) sb.append(" 可点击")
                if (n.isEditable) sb.append(" 可输入")
                if (!label.isNullOrBlank() && !desc.isNullOrBlank()) sb.append(" / ").append(desc)
            }
            for (i in 0 until n.childCount) {
                n.getChild(i)?.let { stack.add(it to depth + 1) }
            }
        }
        head.append('\n').append(if (sb.isEmpty()) "（屏幕无可读文本）" else sb.toString())
        head.toString()
    }

    private fun simpleClassName(n: AccessibilityNodeInfo): String {
        val cn = n.className?.toString() ?: return "?"
        // android.widget.TextView → TextView；androidx.recyclerview.widget.RecyclerView → RecyclerView
        return cn.substringAfterLast('.').ifBlank { cn }
    }

    fun tapByText(label: String): String = onMain {
        val node = findNode(label) ?: return@onMain "（未找到“$label”）"
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (clicked) {
            "已点击：$label"
        } else {
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.isEmpty) return@onMain "（“$label”不可点击，也不可定位）"
            tapSync((r.left + r.right) / 2, (r.top + r.bottom) / 2)
            "已点击：$label（控件不可直接点击，已按坐标 ${(r.left + r.right) / 2},${(r.top + r.bottom) / 2} 兜底）"
        }
    }

    private fun tapSync(x: Int, y: Int) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build()
        dispatchGesture(gesture, null, null)
    }

    fun tap(x: Int, y: Int): String = onMain {
        tapSync(x, y)
        "已点击坐标 ($x,$y)"
    }

    fun longPress(x: Int, y: Int, durationMs: Long = 600): String = onMain {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        dispatchGesture(gesture, null, null)
        "已长按坐标 ($x,$y)，${durationMs}ms"
    }

    fun inputText(text: String): String = onMain {
        val target = focusedNode() ?: findEditable() ?: return@onMain "（未找到可输入框）"
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_START_INT, text.length)
            putInt(AccessibilityNodeInfo.ACTION_ARGUMENT_SELECTION_END_INT, text.length)
        }
        target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args)
        "已输入：$text"
    }

    fun back(): String = onMain { performGlobalAction(GLOBAL_ACTION_BACK); "已返回" }
    fun home(): String = onMain { performGlobalAction(GLOBAL_ACTION_HOME); "已回到桌面" }

    fun openUrl(url: String): String {
        val u = url.trim()
        if (u.isBlank()) return "（缺少 url 参数）"
        return try {
            val i = android.content.Intent(android.content.Intent.ACTION_VIEW, Uri.parse(u)).apply {
                addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(i)
            "已发送打开请求：$u"
        } catch (e: Exception) {
            "（无法打开 $u：${e.message}）"
        }
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long = 400): String = onMain {
        val path = Path().apply { moveTo(x1.toFloat(), y1.toFloat()); lineTo(x2.toFloat(), y2.toFloat()) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, durationMs)).build()
        dispatchGesture(gesture, null, null)
        "已滑动 ($x1,$y1)→($x2,$y2)"
    }

    fun scroll(forward: Boolean): String = onMain {
        val node = findScrollable() ?: return@onMain "（未找到可滚动区域）"
        val action = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
        node.performAction(action)
        if (forward) "已向下滚动" else "已向上滚动"
    }

    fun isForeground(pkg: String): Boolean = foregroundPackage == pkg

    private fun findNode(label: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val want = label.trim()
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        var containsMatch: AccessibilityNodeInfo? = null
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            val text = n.text?.toString()?.trim()
            val desc = n.contentDescription?.toString()?.trim()
            if (text == want || desc == want) return n
            if (containsMatch == null &&
                ((text != null && text.contains(want)) || (desc != null && desc.contains(want)))
            ) {
                containsMatch = n
            }
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.add(it) }
        }
        return containsMatch
    }

    private fun focusedNode(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.isFocused) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.add(it) }
        }
        return null
    }

    private fun findEditable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.isEditable && n.isVisibleToUser) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.add(it) }
        }
        return null
    }

    private fun findScrollable(): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val stack = ArrayDeque<AccessibilityNodeInfo>()
        stack.add(root)
        while (stack.isNotEmpty()) {
            val n = stack.removeLast()
            if (n.isScrollable && n.isVisibleToUser) return n
            for (i in 0 until n.childCount) n.getChild(i)?.let { stack.add(it) }
        }
        return null
    }
}

object UiBridge {
    fun snapshot(): String = YoruPrismAccessibilityService.instance?.snapshotText()
        ?: "（无障碍未开启：请到系统「设置 → 无障碍」开启 YoruPrism 后重试）"

    fun snapshotDetailed(): String = YoruPrismAccessibilityService.instance?.snapshotDetailed()
        ?: "（无障碍未开启：请到系统「设置 → 无障碍」开启 YoruPrism 后重试）"

    fun foregroundPackage(): String? =
        YoruPrismAccessibilityService.instance?.foregroundPackage
            ?: com.yoruprism.app.tools.AppControl.dumpsysForegroundPackage()
}
