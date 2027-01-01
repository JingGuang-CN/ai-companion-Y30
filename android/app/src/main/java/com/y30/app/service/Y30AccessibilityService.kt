package com.y30.app.service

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
import com.y30.app.data.Y30Params
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 无障碍服务：让 AI 在高权限下“操作手机”。
 *
 * 能力分三层：
 * 1. **感知**：[foregroundPackage] 持续记录当前前台是哪个应用（由 [onAccessibilityEvent] 的窗口变化事件驱动）；
 *    [snapshotText] 读当前窗口的可读文本；[snapshotDetailed] 输出带控件类型与屏幕坐标的结构化界面。
 * 2. **操作**：[tapByText]/[tap]/[longPress]/[inputText]/[back]/[home]/[swipe]/[scroll]，
 *    以及 [openUrl]（用系统 Intent 打开链接/跳转应用页面）。
 * 3. **判定**：[isForeground] 给"启动了应用有没有真的到前台"提供事实依据，而不是靠模型猜。
 *
 * 约束（必须对用户诚实）：
 * - 服务的开关由用户在系统「无障碍」设置中控制，应用无法自行开启/维持；
 * - 所有方法对自身上下文无副作用，仅在被 AI 工具调用时触发；
 * - 方法需在主线程访问视图层级，这里统一通过 [onMain] 封送到主线程执行。
 *
 * 为什么 [onAccessibilityEvent] 不再留空：
 * 旧实现把事件回调写成空函数，于是"当前前台是什么应用"对整个 App 不可知——
 * 启动了微信但没真的到前台时，AI 只能靠读屏幕**猜**，这是"Y30 打不开微信"的直接成因之一。
 * 现在只做一件极轻的事：从窗口变化事件里取包名并记下来（不注册任何额外权限、不记录内容）。
 */
class Y30AccessibilityService : AccessibilityService() {

    companion object {
        @Volatile var instance: Y30AccessibilityService? = null
            private set
        private val mainHandler = Handler(Looper.getMainLooper())

        fun isRunning(): Boolean = instance != null

        /** 当前前台包名（事件驱动更新；服务未开时为 null）。 */
        @Volatile
        var lastForegroundPackage: String? = null

        /** 更新前台包名（无障碍事件驱动，也可由启动工具在确认后校准）。 */
        internal fun updateForeground(pkg: String?) {
            if (!pkg.isNullOrBlank()) lastForegroundPackage = pkg
        }
    }

    /** 当前前台包名；若事件还没送达，主动向系统问一次。 */
    val foregroundPackage: String?
        get() = lastForegroundPackage ?: runCatching {
            rootInActiveWindow?.packageName?.toString()
        }.getOrNull()

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        // 显示"关于本服务"的说明，并声明不做任何内容采集（只读当前界面）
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

    /** 只记录窗口变化带来的包名，不读取、不保存任何界面内容。 */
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

    // ---- 主线程封送 ----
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

    // ---- 1) 读取屏幕 ----
    /** 纯文本快照：只输出控件文字（旧行为，保持兼容）。 */
    fun snapshotText(): String = onMain {
        val root = rootInActiveWindow ?: return@onMain "（无前台屏幕可读：请确认无障碍已开启且有界面在前台）"
        val sb = StringBuilder()
        var count = 0
        val maxNodes = Y30Params.int(this, Y30Params.SCREEN_MAX_NODES)
        val maxDepth = Y30Params.int(this, Y30Params.SCREEN_MAX_DEPTH)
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

    /**
     * 结构化快照：每行 = 控件类型 + 文字 + 屏幕坐标中心点 + 是否可点。
     * 例：`[TextView] 微信 (540,1420) 可点击`
     *
     * 为什么需要它：纯文本快照里没有坐标、没有控件语义，模型说"点发送"时只能猜位置；
     * 带上坐标后，`ui_action(action="tap_xy", x=…, y=…)` 才有可靠依据（对图标按钮尤其关键）。
     * 同时保留 text 顺序，读屏与点击共用同一份视图。
     */
    fun snapshotDetailed(): String = onMain {
        val root = rootInActiveWindow ?: return@onMain "（无前台屏幕可读：请确认无障碍已开启且有界面在前台）"
        val pm = foregroundPackage
        val sb = StringBuilder()
        val head = StringBuilder("当前应用：").append(pm ?: "（未知）")
        val maxNodes = Y30Params.int(this, Y30Params.SCREEN_MAX_NODES)
        val maxDepth = Y30Params.int(this, Y30Params.SCREEN_MAX_DEPTH)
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

    // ---- 2) 代替操作 ----
    fun tapByText(label: String): String = onMain {
        val node = findNode(label) ?: return@onMain "（未找到“$label”）"
        val clicked = node.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (clicked) {
            "已点击：$label"
        } else {
            // 该控件本身不可点：按屏幕坐标点击中心点兜底
            val r = Rect()
            node.getBoundsInScreen(r)
            if (r.isEmpty) return@onMain "（“$label”不可点击，也不可定位）"
            tapSync((r.left + r.right) / 2, (r.top + r.bottom) / 2)
            "已点击：$label（控件不可直接点击，已按坐标 ${(r.left + r.right) / 2},${(r.top + r.bottom) / 2} 兜底）"
        }
    }

    /** 同步点击坐标（内部使用，必须在主线程调用）。 */
    private fun tapSync(x: Int, y: Int) {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder().addStroke(GestureDescription.StrokeDescription(path, 0, 60)).build()
        dispatchGesture(gesture, null, null)
    }

    fun tap(x: Int, y: Int): String = onMain {
        tapSync(x, y)
        "已点击坐标 ($x,$y)"
    }

    /** 长按：坐标长按（[durationMs] 默认 600ms），部分界面只有长按才会出"复制/更多"菜单。 */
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

    /** 用系统 Intent 打开链接或跳转应用页面（如 weixin://、https://…）。 */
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

    // ---- 3) 判定 ----
    fun isForeground(pkg: String): Boolean = foregroundPackage == pkg

    // ---- 节点查找 ----
    private fun findNode(label: String): AccessibilityNodeInfo? {
        val root = rootInActiveWindow ?: return null
        val want = label.trim()
        // 先做完全匹配，整体扫一遍仍找不到才退化到包含匹配——
        // 避免"点发送"命中"发送给朋友"这类更长的无关控件。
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

// 便捷入口：工具层经它调用无障碍能力；未开启时给出明确提示而不是静默失败。
object UiBridge {
    fun snapshot(): String = Y30AccessibilityService.instance?.snapshotText()
        ?: "（无障碍未开启：请到系统「设置 → 无障碍」开启 Y30 后重试）"

    fun snapshotDetailed(): String = Y30AccessibilityService.instance?.snapshotDetailed()
        ?: "（无障碍未开启：请到系统「设置 → 无障碍」开启 Y30 后重试）"

    /** 当前前台包名：无障碍优先，dumpsys 兜底。 */
    fun foregroundPackage(): String? =
        Y30AccessibilityService.instance?.foregroundPackage
            ?: com.y30.app.tools.AppControl.dumpsysForegroundPackage()
}
