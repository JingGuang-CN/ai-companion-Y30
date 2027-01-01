package com.y30.app.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo

/**
 * 应用控制核心：查询 / 搜索 / 启动 / 强停已安装应用。
 *
 * 为什么单开一个文件而不是塞进 ToolRunner：
 * - 工具层（launch_app / search_apps）与将来的常驻通知监听（把微信/QQ 的包名映射成中文名）共用同一套解析；
 * - 启动链路做成"四级兜底"，每一级都是真实系统调用，失败会带着真实原因返回，绝不假装成功。
 *
 * 启动四级兜底（对齐 Operit 的做法：程序查表，而不是让模型猜命令）：
 *  1. 显式 ComponentName 启动桌面入口（最稳，直接绕过 Intent 解析）；
 *  2. 隐式 MAIN/LAUNCHER Intent；
 *  3. `monkey -p 包名 1`（系统 shell 会自动补上 FLAG_ACTIVITY_NEW_TASK）；
 *  4. `am start -n 包名/入口类`（有 root 时可绕过部分 ROM 的启动拦截）。
 *
 * 边界（如实说明）：
 * - 未 root 时 `kill` / `am force-stop` 会被系统拒绝（shell 只能停自己权限内的进程），
 *   这只影响"强制停止应用"，不影响"启动应用"；
 * - 部分厂商 ROM 会拦截后台拉起第三方应用，此时返回的是系统真实错误信息，不做美化。
 */
object AppControl {

    /** 一个可启动应用的摘要。 */
    data class AppEntry(
        val label: String,      // 桌面显示名（可能为空，用包名兜底）
        val pkg: String,        // 包名
        val activity: String?   // 桌面入口 Activity（可能为空）
    ) {
        /** 给模型看的一行：中文名（包名）。 */
        fun line(): String = "$label（$pkg）"
    }

    /**
     * 常见应用的中文名 → 包名别名表。
     *
     * 用途：桌面名是中文（"微信"），但模型有时会直接说英文/简称（"wechat"、"wx"）；
     * 反过来部分 ROM 把应用名改成了英文。这里做双向兜底，让"打开微信"在任何写法下都能命中。
     * 表很小、只放高频应用；表外的应用靠 [search] 的模糊匹配。
     */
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

    /** 包名 → 别名反查（小写）。 */
    private val ALIAS_BY_PKG: Map<String, List<String>> =
        ALIASES.mapKeys { it.key.lowercase() }

    /**
     * 列出全部可启动应用（去重按包名，保留第一个入口）。
     * 失败返回空列表 —— 调用方必须如实告诉用户"读不到"，不能编造。
     */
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
            // 应用被用户禁用/停用的不列出：列出也启动不起来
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

    /**
     * 列出全部**已安装但包含被禁用**的应用。
     *
     * [list] 会主动过滤掉 `ApplicationInfo.enabled == false` 的应用（列出也启动不起来），
     * 因此「恢复一个刚被冻结的应用」无法用 [list] 查表 —— 被禁用的抖音会从列表里消失。
     * 这里用 `getInstalledApplications(0)`，禁用不等于卸载，仍会返回，只是 `enabled=false`。
     * 不返回桌面入口 Activity：本表只用于按名字解析包名，不用于启动。
     */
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

    /**
     * 按用户给的任意写法（中文名 / 英文名 / 包名 / 简称）搜索应用。
     *
     * 匹配优先级（分数越高越靠前）：
     *  100 包名完全相等 / 别名完全相等 / 显示名完全相等
     *  80  显示名以关键字开头
     *  60  显示名包含关键字（忽略大小写与空格）
     *  40  包名包含关键字
     *  30  别名包含关键字
     * 都命中不了返回空列表（不猜、不返回"最像的一个"）。
     *
     * [includeDisabled] = true 时连被禁用的应用一起查（恢复场景专用）。
     */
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

    /**
     * 判断一个应用是否是用户所指的目标，等级：
     *  2 = 完全命中（显示名 / 包名 / 别名完全相等）——可直接启动；
     *  1 = 前缀命中（名字以关键字开头）；
     *  0 = 仅包含匹配（可能是同名不同应用，例如「微X」包含「X」）——需确认。
     */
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

    /** 包名的中文可读名（通知监听等场景把 com.tencent.mm 显示成"微信"）。 */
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

    /** 启动 / 停止的结果：成功与否 + 真实说明。 */
    data class Result(val ok: Boolean, val message: String)

    /**
     * 启动一个应用（四级兜底，直到某一级成功）。
     * 注意：这里只负责"发出启动请求"，是否真的到了前台由调用方用 [isForeground] 校验。
     */
    fun launch(context: Context, entry: AppEntry): Result {
        val tried = mutableListOf<String>()

        // 1) 显式 ComponentName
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

        // 2) 隐式 LAUNCHER Intent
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

        // 3) monkey 兜底（系统 shell 自动带 NEW_TASK）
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

        // 4) am start（有 root 时可绕过部分 ROM 拦截）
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

    /**
     * 强制停止一个应用。三级降级，**谁成功谁说话**：
     * 1. Shizuku（已授权）——走 shell 身份执行 `am force-stop`，无需 root；
     * 2. root（`su -c`）——Shizuku 不可用时；
     * 3. 普通应用身份直跑 `am`——在没有 root/Shizuku 的手机上必然被系统拒（如实回报边界）。
     */
    fun forceStop(context: Context, pkg: String): Result {
        // 1) Shizuku 通道
        if (ShizukuBridge.probe(context).usable) {
            val r = ShizukuBridge.forceStop(context, pkg)
            if (r.ok) return Result(true, "已通过 Shizuku 强制停止：$pkg")
            // 失败不臆断原因，继续往下试，最后的错误信息里带上 Shizuku 的回报
            val fallback = forceStopByRoot(pkg)
            if (fallback.ok) return fallback
            return Result(false, "Shizuku 执行失败（${r.out.ifBlank { "code=${r.code}" }}）；root 也不可用（${fallback.message}）")
        }
        // 2) root 通道
        val viaRoot = forceStopByRoot(pkg)
        if (viaRoot.ok) return viaRoot
        // 3) 普通身份直跑（大概率被拒，仅为兼容某些定制 ROM / 调试版）
        return try {
            val p = ProcessBuilder("/system/bin/sh", "-c", "am force-stop $pkg").redirectErrorStream(true).start()
            val out = p.inputStream.bufferedReader().readText().trim()
            val code = p.waitFor()
            val denied = out.contains("Permission Denial") || out.contains("SecurityException") ||
                out.contains("not allowed")
            if (denied) {
                Result(
                    false,
                    "无法停止 $pkg：需要 Shizuku 或 root（未授权时 am force-stop 必被系统拒绝，这是系统边界，不是 Y30 的 bug）。"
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

    // ── 禁用 / 恢复应用（需要 shell 身份，走 Shizuku） ──────────────────────

    /** 禁用时一律拦下的关键组件：禁掉之后设备会失控，或本能力再也无法自行恢复。 */
    private val PROTECTED_PACKAGES = setOf(
        "android", "com.android.systemui", "com.android.settings",
        "com.android.packageinstaller", "com.android.phone", "com.android.shell",
        "com.android.providers.settings", "com.android.server.telecom",
        "moe.shizuku.privileged.api"
    )

    /** 只允许合法包名字符，避免把模型给的字符串拼进命令时产生注入面。 */
    private val PKG_REGEX = Regex("^[A-Za-z0-9_]+(\\.[A-Za-z0-9_]+)+$")

    /**
     * 禁用（冻结）或恢复一个应用。
     *
     * - 执行：`pm disable-user --user 0 <pkg>` / `pm enable <pkg>`，优先 Shizuku（shell uid 2000），
     *   其次 root；两者都没有就如实报「需要授权」，**绝不假装成功**。
     * - 用的是 `disable-user` 而不是 `disable`：只对当前用户生效、数据全保留、`pm enable` 一条命令即可还原。
     * - 执行后不只看退出码，还用 [PackageManager.getApplicationEnabledSetting] 复核真实状态。
     *
     * 护栏（禁用方向）：禁止 Y30 自身、Shizuku、系统关键组件、以及一切系统预装应用。
     * 理由：禁用自身会让常驻服务与整个 App 一起停掉且无法自己恢复；禁用系统应用可能让设备失控。
     * 恢复方向不设这层限制 —— 恢复一个被误禁的系统应用始终是有益的。
     */
    fun setEnabled(context: Context, pkg: String, enable: Boolean): Result {
        val verb = if (enable) "恢复" else "禁用"
        if (!PKG_REGEX.matches(pkg)) return Result(false, "包名不合法，拒绝执行：$pkg")
        if (pkg == context.packageName) {
            return Result(false, "不能${verb} Y30 自身（$pkg）：禁用后本 App 与常驻服务会一起停止，且无法自行恢复。")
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

        // 二次确认：命令说成功不等于状态真的变了（ROM 可能拦截）。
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

    /** root 兜底：`su -c "pm disable-user --user 0 <pkg>"` / `su -c "pm enable <pkg>"`。 */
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

    /** root 版停止：`su -c "am force-stop <pkg>"`，未 root 时 su 不存在/被拒，如实返回。 */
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

    /** 当前前台包名：优先用无障碍服务记录（最准），其次用 shell dumpsys（兜底）。 */
    fun foregroundPackage(context: Context): String? {
        return try {
            com.y30.app.service.Y30AccessibilityService.instance?.foregroundPackage
                ?: dumpsysForegroundPackage()
        } catch (_: Exception) {
            null
        }
    }

    /** dumpsys 兜底：适配主流 ROM 的字段名。 */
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

    /** 阻塞等待目标应用到达前台，最多 [timeoutMs]；返回是否等到。 */
    fun waitForeground(context: Context, pkg: String, timeoutMs: Long): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val fg = foregroundPackage(context) ?: dumpsysForegroundPackage()
            if (fg == pkg) return true
            // 桌面/启动器阶段不算到位，继续等
            Thread.sleep(200)
        }
        val fg = foregroundPackage(context) ?: dumpsysForegroundPackage()
        return fg == pkg
    }

    private fun short(e: Throwable): String = (e.message ?: e.javaClass.simpleName).take(120)
}
