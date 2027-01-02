package com.yoruprism.app.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo

object AppControl {

    data class AppEntry(
        val label: String,
        val pkg: String,
        val activity: String?
    ) {
        fun line(): String = "$label（$pkg）"
    }

    private val ALIASES: Map<String, List<String>> = mapOf(
        "com.tencent.mm" to listOf("微信", "wechat", "weixin", "wx"),
        "com.tencent.mobileqq" to listOf("qq", "扣扣", "手机qq"),
        "com.tencent.tim" to listOf("tim"),
        "com.tencent.wework" to listOf("企业微信", "wework", "wecom"),
        "com.tencent.mm.enterprise" to listOf("企业微信"),
        "com.tencent.mobileqqi" to listOf("qq国际版"),
        "com.tencent.wemeet.app" to listOf("腾讯会议", "wemeet"),
        "com.tencent.qqlive" to listOf("腾讯视频", "qqlive"),
        "com.tencent.qqmusic" to listOf("qq音乐", "qqmusic"),
        "com.tencent.pb" to listOf("和平精英", "吃鸡"),
        "com.tencent.tmgp.sgame" to listOf("王者荣耀", "王者", "sgame"),
        "com.eg.android.AlipayGphone" to listOf("支付宝", "alipay", "zhifubao"),
        "com.taobao.taobao" to listOf("淘宝", "taobao"),
        "com.tmall.wireless" to listOf("天猫", "tmall"),
        "com.alibaba.android.rimet" to listOf("钉钉", "dingtalk"),
        "com.aliyun.tongyi" to listOf("通义", "tongyi"),
        "com.jingdong.app.mall" to listOf("京东", "jd"),
        "com.xunmeng.pinduoduo" to listOf("拼多多", "pdd", "pinduoduo"),
        "com.sina.weibo" to listOf("微博", "weibo"),
        "com.ss.android.ugc.aweme" to listOf("抖音", "douyin", "aweme"),
        "com.ss.android.article.news" to listOf("今日头条", "头条", "toutiao"),
        "com.ss.android.ugc.live" to listOf("抖音火山版"),
        "com.xingin.xhs" to listOf("小红书", "xhs", "redbook"),
        "tv.danmaku.bili" to listOf("哔哩哔哩", "bilibili", "b站", "哔站"),
        "com.zhihu.android" to listOf("知乎", "zhihu"),
        "com.netease.cloudmusic" to listOf("网易云音乐", "网易云", "cloudmusic"),
        "com.kugou.android" to listOf("酷狗", "酷狗音乐", "kugou"),
        "com.baidu.searchbox" to listOf("百度", "baidu"),
        "com.baidu.BaiduMap" to listOf("百度地图", "baidumap"),
        "com.autonavi.minimap" to listOf("高德地图", "高德", "autonavi", "amap"),
        "com.tencent.map" to listOf("腾讯地图"),
        "com.sankuai.meituan" to listOf("美团", "meituan"),
        "me.ele" to listOf("饿了么", "eleme"),
        "com.dianping.v1" to listOf("大众点评", "点评", "dianping"),
        "com.ctrip.ctrip" to listOf("携程", "ctrip"),
        "com.achievo.vipshop" to listOf("唯品会"),
        "com.iflytek.inputmethod" to listOf("讯飞输入法"),
        "com.tencent.qqpimsecure" to listOf("腾讯手机管家"),
        "com.miui.securitycenter" to listOf("安全中心"),
        "com.android.settings" to listOf("设置", "系统设置", "settings"),
        "com.android.contacts" to listOf("联系人", "通讯录", "contacts"),
        "com.android.dialer" to listOf("电话", "拨号", "dialer"),
        "com.android.mms" to listOf("信息", "短信", "mms", "sms"),
        "com.android.camera" to listOf("相机", "拍照", "camera"),
        "com.android.gallery3d" to listOf("相册", "图库", "gallery"),
        "com.android.calendar" to listOf("日历", "calendar"),
        "com.android.deskclock" to listOf("时钟", "闹钟", "clock"),
        "com.android.calculator2" to listOf("计算器", "calculator"),
        "com.android.chrome" to listOf("chrome", "谷歌浏览器"),
        "com.openai.chatgpt" to listOf("chatgpt"),
        "com.deepseek.chat" to listOf("deepseek"),
        "com.larus.nova" to listOf("豆包", "doubao"),
        "com.kimi.android" to listOf("kimi"),
        "com.quark.browser" to listOf("夸克", "quark")
    )

    private val ALIAS_BY_PKG: Map<String, List<String>> =
        ALIASES.mapKeys { it.key.lowercase() }

    fun list(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val intent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
        val resolvers: List<ResolveInfo> = try {
            pm.queryIntentActivities(intent, 0)
        } catch (_: Exception) {
            emptyList()
        }
        val out = LinkedHashMap<String, AppEntry>()
        for (r in resolvers) {
            val pkg = r.activityInfo?.packageName ?: continue
            if (pkg == context.packageName) continue
            if (out.containsKey(pkg)) continue
            val enabled = try {
                pm.getApplicationInfo(pkg, 0).enabled
            } catch (_: Exception) {
                false
            }
            if (!enabled) continue
            val label = r.loadLabel(pm)?.toString()?.trim().orEmpty()
            val act = r.activityInfo?.name
            out[pkg] = AppEntry(label = label.ifBlank { pkg }, pkg = pkg, activity = act)
        }
        return out.values.sortedBy { it.label.lowercase() }
    }

    fun listAll(context: Context): List<AppEntry> {
        val pm = context.packageManager
        val apps = try {
            pm.getInstalledApplications(0)
        } catch (_: Exception) {
            emptyList()
        }
        return apps.mapNotNull { ai ->
            val pkg = ai.packageName ?: return@mapNotNull null
            if (pkg == context.packageName) return@mapNotNull null
            val label = try {
                pm.getApplicationLabel(ai)?.toString()?.trim().orEmpty()
            } catch (_: Exception) {
                ""
            }
            AppEntry(label = label.ifBlank { pkg }, pkg = pkg, activity = null)
        }.sortedBy { it.label.lowercase() }
    }

    fun search(context: Context, keyword: String, includeDisabled: Boolean = false): List<AppEntry> {
        val all = if (includeDisabled) listAll(context) else list(context)
        val k = normalize(keyword)
        if (k.isBlank()) return all.take(50)
        val scored = all.map { e -> e to score(e, k) }.filter { it.second > 0 }
        return scored.sortedByDescending { it.second }.map { it.first }
    }

    private fun normalize(s: String): String =
        s.trim().lowercase().replace(" ", "").replace("　", "")

    private fun score(e: AppEntry, k: String): Int {
        val label = normalize(e.label)
        val pkg = normalize(e.pkg)
        val aliases = ALIAS_BY_PKG[e.pkg.lowercase()].orEmpty().map { normalize(it) }
        var best = 0
        if (pkg == k) best = maxOf(best, 100)
        if (label == k) best = maxOf(best, 100)
        if (aliases.any { it == k }) best = maxOf(best, 100)
        if (label.startsWith(k)) best = maxOf(best, 80)
        if (aliases.any { it.startsWith(k) }) best = maxOf(best, 80)
        if (label.contains(k)) best = maxOf(best, 60)
        if (pkg.contains(k)) best = maxOf(best, 40)
        if (aliases.any { it.contains(k) }) best = maxOf(best, 30)
        return best
    }

    fun matchRank(e: AppEntry, keyword: String): Int {
        val k = normalize(keyword)
        if (k.isBlank()) return 0
        val label = normalize(e.label)
        val pkg = normalize(e.pkg)
        val aliases = ALIAS_BY_PKG[e.pkg.lowercase()].orEmpty().map { normalize(it) }
        return when {
            pkg == k || label == k || aliases.any { it == k } -> 2
            label.startsWith(k) || aliases.any { it.startsWith(k) } -> 1
            else -> 0
        }
    }

    fun labelOf(context: Context, pkg: String): String {
        val pm = context.packageManager
        val name = try {
            pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString().trim()
        } catch (_: Exception) {
            ""
        }
        if (name.isNotBlank()) return name
        return ALIAS_BY_PKG[pkg.lowercase()]?.firstOrNull() ?: pkg
    }

    data class Result(val ok: Boolean, val message: String)

    fun launch(context: Context, entry: AppEntry): Result {
        val tried = mutableListOf<String>()

        if (!entry.activity.isNullOrBlank()) {
            val ok = try {
                val i = Intent(Intent.ACTION_MAIN)
                    .addCategory(Intent.CATEGORY_LAUNCHER)
                    .setClassName(entry.pkg, entry.activity)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
                context.startActivity(i)
                true
            } catch (e: Exception) {
                tried += "显式启动失败：${short(e)}"
                false
            }
            if (ok) return Result(true, "已启动 ${entry.label}（${entry.pkg}）")
        }

        val implicitOk = try {
            val launch = context.packageManager.getLaunchIntentForPackage(entry.pkg)
            if (launch == null) {
                tried += "未找到启动入口"
                false
            } else {
                launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(launch)
                true
            }
        } catch (e: Exception) {
            tried += "隐式启动失败：${short(e)}"
            false
        }
        if (implicitOk) return Result(true, "已启动 ${entry.label}（${entry.pkg}）")

        val monkeyOk = try {
            val p = ProcessBuilder("/system/bin/sh", "-c", "monkey -p ${entry.pkg} -c android.intent.category.LAUNCHER 1")
                .redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText()
            p.waitFor()
            val ok = out.contains("Events injected: 1") || !out.contains("No activities found")
            if (!ok) tried += "monkey 失败：${out.trim().take(120)}"
            ok
        } catch (e: Exception) {
            tried += "monkey 异常：${short(e)}"
            false
        }
        if (monkeyOk) return Result(true, "已启动 ${entry.label}（${entry.pkg}，monkey 兜底）")

        if (!entry.activity.isNullOrBlank()) {
            val amOk = try {
                val cmd = "am start -n ${entry.pkg}/${entry.activity}"
                val p = ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText()
                p.waitFor()
                val ok = !out.contains("Error") && !out.contains("Exception") && !out.contains("Permission Denial")
                if (!ok) tried += "am start 失败：${out.trim().take(150)}"
                ok
            } catch (e: Exception) {
                tried += "am start 异常：${short(e)}"
                false
            }
            if (amOk) return Result(true, "已启动 ${entry.label}（${entry.pkg}，am start）")
        }

        return Result(false, "启动 ${entry.label}（${entry.pkg}）失败：" + tried.joinToString("；"))
    }

    fun forceStop(context: Context, pkg: String): Result {
        if (ShizukuBridge.probe(context).usable) {
            val r = ShizukuBridge.forceStop(context, pkg)
            if (r.ok) return Result(true, "已通过 Shizuku 强制停止：$pkg")
            val fallback = forceStopByRoot(pkg)
            if (fallback.ok) return fallback
            return Result(false, "Shizuku 执行失败（${r.out.ifBlank { "code=${r.code}" }}）；root 也不可用（${fallback.message}）")
        }
        val viaRoot = forceStopByRoot(pkg)
        if (viaRoot.ok) return viaRoot
        return try {
            val p = ProcessBuilder("/system/bin/sh", "-c", "am force-stop $pkg").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            val code = p.waitFor()
            val denied = out.contains("Permission Denial") || out.contains("SecurityException") ||
                out.contains("not allowed")
            if (denied) {
                Result(
                    false,
                    "无法停止 $pkg：需要 Shizuku 或 root（未授权时 am force-stop 必被系统拒绝，这是系统边界，不是 YoruPrism 的 bug）。"
                        + "当前 Shizuku：" + ShizukuBridge.lastState.describe()
                )
            } else if (code == 0) {
                Result(true, "已发送强制停止：$pkg" + if (out.isNotBlank()) "（$out）" else "")
            } else {
                Result(false, "停止 $pkg 失败（exit=$code）：${out.ifBlank { "无输出" }}")
            }
        } catch (e: Exception) {
            Result(false, "停止 $pkg 异常：${short(e)}")
        }
    }


    private val PROTECTED_PACKAGES = setOf(
        "android", "com.android.systemui", "com.android.settings",
        "com.android.packageinstaller", "com.android.phone", "com.android.shell",
        "com.android.providers.settings", "com.android.server.telecom",
        "moe.shizuku.privileged.api"
    )

    private val PKG_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")

    fun setEnabled(context: Context, pkg: String, enable: Boolean): Result {
        val verb = if (enable) "恢复" else "禁用"
        if (!PKG_REGEX.matches(pkg)) return Result(false, "包名不合法，拒绝执行：$pkg")
        if (pkg == context.packageName) {
            return Result(false, "不能${verb} YoruPrism 自身（$pkg）：禁用后本 App 与常驻服务会一起停止，且无法自行恢复。")
        }
        if (pkg.contains("shizuku", ignoreCase = true)) {
            return Result(false, "不能${verb} Shizuku（$pkg）：它是本能力依赖的 shell 身份来源，禁用后只能靠 adb 恢复。")
        }
        if (!enable) {
            if (PROTECTED_PACKAGES.contains(pkg)) {
                return Result(false, "不能禁用系统关键组件（$pkg）。")
            }
            val flags = try {
                context.packageManager.getApplicationInfo(pkg, 0).flags
            } catch (_: Exception) {
                -1
            }
            if (flags >= 0 && (flags and android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0) {
                return Result(false, "不能禁用系统预装应用（$pkg）：只允许禁用用户自行安装的第三方应用。")
            }
        }

        val state = ShizukuBridge.probe(context)
        if (!state.usable) {
            val viaRoot = setEnabledByRoot(pkg, enable)
            if (viaRoot.ok) return viaRoot
            return Result(
                false,
                "需要 Shizuku 授权（当前：${state.describe()}），root 也不可用（${viaRoot.message}）。" +
                    "请到「设置 → Shizuku（shell 权限桥）」授权后重试，不要向用户谎称已完成。"
            )
        }

        val args = if (enable) {
            listOf("pm", "enable", pkg)
        } else {
            listOf("pm", "disable-user", "--user", "0", pkg)
        }
        val r = ShizukuBridge.exec(context, args)
        if (!r.ok) return Result(false, "${verb}失败（code=${r.code}）：${r.out.ifBlank { "无输出" }}")

        val setting = try {
            context.packageManager.getApplicationEnabledSetting(pkg)
        } catch (_: Exception) {
            -1
        }
        val isDisabled = setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED ||
            setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER ||
            setting == PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED
        val expectedDisabled = !enable
        if (setting >= 0 && isDisabled != expectedDisabled) {
            return Result(
                false,
                "${verb}命令已返回成功，但启用状态未变成预期值（当前=$setting，pm 输出：${r.out.take(120)}）。请人工核对，不要声称已成功。"
            )
        }
        val tail = if (enable) {
            "桌面图标通常会自行出现，原有数据保留"
        } else {
            "图标会从桌面消失、后台被停止，但应用与数据都保留；恢复用 disable_app(action=\"enable\") 或 adb shell pm enable $pkg"
        }
        val unverified = if (setting < 0) "（状态未能二次确认，请人工核对）" else ""
        return Result(true, "已通过 Shizuku ${verb}：$tail$unverified")
    }

    private fun setEnabledByRoot(pkg: String, enable: Boolean): Result = try {
        val inner = if (enable) "pm enable $pkg" else "pm disable-user --user 0 $pkg"
        val p = ProcessBuilder("/system/bin/sh", "-c", "su -c \"$inner\"")
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val code = p.waitFor()
        val denied = out.contains("Permission Denial", true) || out.contains("SecurityException", true)
        if (code == 0 && !denied) {
            Result(true, "已通过 root ${if (enable) "恢复" else "禁用"}：$pkg（$out）")
        } else {
            Result(false, out.ifBlank { "root 不可用（exit=$code）" })
        }
    } catch (e: Exception) {
        Result(false, "root 通道不可用：${short(e)}")
    }

    private fun forceStopByRoot(pkg: String): Result = try {
        val p = ProcessBuilder("/system/bin/sh", "-c", "su -c \"am force-stop $pkg\"")
            .redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText().trim()
        val code = p.waitFor()
        if (code == 0 && !out.contains("Permission Denial")) Result(true, "已通过 root 强制停止：$pkg")
        else Result(false, out.ifBlank { "root 不可用（exit=$code）" })
    } catch (e: Exception) {
        Result(false, "root 通道不可用：${short(e)}")
    }

    fun foregroundPackage(context: Context): String? {
        return try {
            com.yoruprism.app.service.YoruPrismAccessibilityService.instance?.foregroundPackage
                ?: dumpsysForegroundPackage()
        } catch (_: Exception) {
            null
        }
    }

    fun dumpsysForegroundPackage(): String? = try {
        val p = ProcessBuilder("/system/bin/sh", "-c", "dumpsys activity activities").redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        p.waitFor()
        val patterns = listOf(
            Regex("topResumedActivity=.*?\\s([a-zA-Z0-9_.]+)/"),
            Regex("mResumedActivity: ActivityRecord\\{[^}]*\\s([a-zA-Z0-9_.]+)/"),
            Regex("mFocusedActivity: ActivityRecord\\{[^}]*\\s([a-zA-Z0-9_.]+)/"),
            Regex("ResumedActivity: ActivityRecord\\{[^}]*\\s([a-zA-Z0-9_.]+)/")
        )
        patterns.firstNotNullOfOrNull { it.find(out)?.groupValues?.get(1) }
    } catch (_: Exception) {
        null
    }

    fun waitForeground(context: Context, pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val fg = foregroundPackage(context) ?: dumpsysForegroundPackage()
            if (fg == pkg) return true
            Thread.sleep(200)
        }
        val fg = foregroundPackage(context) ?: dumpsysForegroundPackage()
        return fg == pkg
    }

    private fun short(e: Throwable): String = (e.message ?: e.javaClass.simpleName).take(120)
}
