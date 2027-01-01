package com.y30.app.tools

import android.content.Context
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ImageRef
import com.y30.app.data.ImageRefs
import com.y30.app.data.ImageWindow
import com.y30.app.data.Message
import com.y30.app.data.ScriptEntity
import com.y30.app.data.ScriptLogEntity
import com.y30.app.data.ProfileOverrides
import com.y30.app.data.ToolRecord
import com.y30.app.data.Y30Database
import com.y30.app.data.Y30Params
import com.y30.app.data.refs
import com.y30.app.domain.script.ScriptRuntime
import com.y30.app.net.ApiConfig
import com.y30.app.net.VisionClient
import com.y30.app.service.UiBridge
import com.y30.app.service.Y30AccessibilityService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 工具的装载与执行器。
 * - 持有全部 [Y30Tool]，向模型层提供 function schema 与系统提示词片段；
 * - [execute] 解析模型下发的调用并执行，把“输入/输出”入库（供「调用审查」页查看）。
 *
 * 工具分三大类：
 * 1. 终端/安卓命令（shell）：未 root 时以应用身份运行；检测到 `su` 会尝试提权。
 * 2. 读取屏幕（read_screen）：依赖无障碍服务，返回当前窗口可读文本。
 * 3. UI 操作（ui_action）：依赖无障碍服务，代为点击/输入/返回/滑动。
 *
 * 安全边界：本机未 root 时命令以应用自身身份运行；无障碍类能力需用户在系统内显式开启、
 * 并可随时关闭。执行过程统一设超时与输出上限，避免失控。
 */
class ToolRunner(private val context: Context) {

    private val dao = Y30Database.get(context).toolCallDao()

    /** 日记写入通道：AI 调用 write_diary 时把内容存进「日记」页（用户可查看/编辑/删除）。 */
    private val diaryDao = Y30Database.get(context).diaryDao()

    companion object {
        const val TERMINAL_NAME = "run_shell"
        const val ANDROID_NAME = "run_android"
        const val READ_SCREEN_NAME = "read_screen"
        const val UI_ACTION_NAME = "ui_action"
        // 数据工具：AI 读取用户已授权的本地数据
        const val GET_CONTACTS = "get_contacts"
        const val GET_CALENDAR = "get_calendar"
        const val GET_SMS = "get_sms"
        const val GET_CALL_LOG = "get_call_log"
        const val GET_APPS = "get_apps"
        // 联网工具：AI 查询实时天气
        const val GET_WEATHER = "get_weather"
        // 写入工具：AI 写日记
        const val WRITE_DIARY = "write_diary"
        // 应用控制：查表启动（对齐 Operit 的"程序查表"，而不是让模型猜 am start 命令）
        const val SEARCH_APPS = "search_apps"
        const val LAUNCH_APP = "launch_app"
        const val STOP_APP = "stop_app"
        // 禁用/冻结与恢复应用：复用 launch_app 的查表，执行走 Shizuku 的 pm disable-user / pm enable
        const val DISABLE_APP = "disable_app"
        // 以 shell(uid 2000) 身份执行任意命令：Shizuku 通道（不做命令过滤）
        const val SHIZUKU_SHELL = "shizuku_shell"
        const val WRITE_SCRIPT = "write_script"
        const val READ_SCRIPT = "read_script"
        const val UPDATE_SCRIPT = "update_script"
        const val TOGGLE_SCRIPT = "toggle_script"
        const val DELETE_SCRIPT = "delete_script"
        const val LIST_SCRIPTS = "list_scripts"
        const val SCRIPT_LOGS = "script_logs"
        const val STOP_ALL_SCRIPTS = "stop_all_scripts"
        const val WAIT_FOR_APP = "wait_for_app"
        const val FOREGROUND_APP = "foreground_app"
        // 文件工具：显式文件 API，避免 shell 注入与误删
        const val READ_FILE = "read_file"
        const val WRITE_FILE = "write_file"
        const val DELETE_FILE = "delete_file"
        // 「谁来找我了」：通知监听捕获的他人消息
        const val READ_NOTIFICATIONS = "read_notifications"
        const val SEARCH_NOTIFICATIONS = "search_notifications"
        // 图片：按编号查索引 / 带主 AI 自写的识别指令重看原图
        const val LIST_IMAGES = "list_images"
        const val INSPECT_IMAGE = "inspect_image"
        const val VIEW_IMAGE = "view_image"

        @Volatile private var suChecked = false
        @Volatile private var hasSu = false
    }

    /** 单条命令执行超时（毫秒）：来自「设置 → 参数调整」，默认 15 秒。 */
    private fun cmdTimeoutMs(): Long =
        Y30Params.int(context, Y30Params.CMD_TIMEOUT_SEC) * 1000L

    /** 单次工具输出上限（字符）：来自「设置 → 参数调整」，默认 8000 字。 */
    private fun maxOut(): Int =
        Y30Params.int(context, Y30Params.TOOL_OUTPUT_CHARS)

    private val tools0: List<Y30Tool> = listOf(
        Y30Tool(
            name = TERMINAL_NAME,
            displayName = "终端命令",
            description = "执行任意 shell 命令。当前运行在安卓（Linux）设备上，以应用自身身份执行（有 root 时自动经 su 提权），不经过 Shizuku。适合查看文件、目录、进程、系统信息等；需要 shell 权限的操作（写设置、改 appops、pm/am 等）请改用 shizuku_shell。命令被系统拒绝时照实告诉用户，不要编造结果。",
            params = listOf("command" to "一条完整 shell 命令，例如：ls -l /sdcard、cat /proc/cpuinfo、df -h、ps -A。本工具不经过 Shizuku，尽量用只读/查询类命令；需要 shell 权限的操作请用 shizuku_shell。")
        ),
        Y30Tool(
            name = ANDROID_NAME,
            displayName = "安卓命令",
            description = "执行安卓专属命令。例如 am（Activity 管理器）、input（模拟输入）、cmd package/settings、dumpsys、pm 等。适合操控或查询安卓系统能力。本工具以应用自身身份运行（有 root 时自动提权），不经过 Shizuku；需要 shell 权限的操作（写设置、改 appops、pm/am 等）请改用 shizuku_shell。命令被系统拒绝时照实告诉用户，不要编造结果。",
            params = listOf("command" to "一条完整安卓命令，例如：cmd package list packages、dumpsys battery、settings get global airplane_mode_on、pm list packages。打开应用请用 launch_app，不要自己拼 am start 猜包名；模拟按键/点击请用 ui_action；本工具不经过 Shizuku，需要 shell 权限的操作请用 shizuku_shell。")
        ),
        Y30Tool(
            name = READ_SCREEN_NAME,
            displayName = "读取屏幕",
            description = "读取当前手机屏幕。默认输出结构化界面：每行 = 控件类型 + 文字 + 屏幕坐标中心点 + 是否可点击/可输入，并标明当前应用包名。" +
                "用于感知界面并决定点哪里。依赖无障碍服务；若未开启会给出提示。" +
                "detail=false 时只返回纯文本（省 token）。",
            params = listOf("detail" to "可选：true=结构化（带坐标与控件类型，默认）；false=纯文本"),
            required = emptyList()
        ),
        Y30Tool(
            name = UI_ACTION_NAME,
            displayName = "操作界面",
            description = "代替用户操作手机界面。action 取值：tap_text（按文本点击，target=文本；先精确匹配再包含匹配）、" +
                "tap_xy（按坐标点击，x,y）、long_press（长按坐标，x,y）、input（输入文字，text）、" +
                "back（返回）、home（回桌面）、swipe（滑动，x,y→x2,y2）、scroll_down/scroll_up（滚动）、" +
                "open_url（用系统 Intent 打开链接或应用 scheme，url）。依赖无障碍服务。",
            params = listOf(
                "action" to "操作类型：tap_text | tap_xy | long_press | input | back | home | swipe | scroll_down | scroll_up | open_url",
                "target" to "tap_text 时的目标文本",
                "text" to "input 时待输入的文字",
                "url" to "open_url 时的链接或 scheme，例如 https://… 或 weixin://",
                "x" to "tap_xy/long_press/swipe 的 x 坐标",
                "y" to "tap_xy/long_press/swipe 的 y 坐标",
                "x2" to "swipe 的终点 x 坐标",
                "y2" to "swipe 的终点 y 坐标"
            ),
            required = listOf("action")
        ),
        // —— 数据工具：读用户已授权数据。未授权会返回提示，不报错 ——
        Y30Tool(
            name = GET_CONTACTS,
            displayName = "读取通讯录",
            description = "读取用户通讯录中的联系人名称与号码。需要用户已授权「通讯录」权限；未授权会返回提示。",
            params = emptyList()
        ),
        Y30Tool(
            name = GET_APPS,
            displayName = "读取应用列表",
            description = "读取手机上已安装的应用列表（含名称）。无需单独授权（已随 APK 声明）。",
            params = emptyList()
        ),
        Y30Tool(
            name = GET_SMS,
            displayName = "读取短信/彩信",
            description = "读取用户最近收到的短信/彩信内容。需要用户已授权「短信/彩信」权限。",
            params = emptyList()
        ),
        Y30Tool(
            name = GET_CALENDAR,
            displayName = "读取日历",
            description = "读取未来 7 天的日程安排（标题与时间）。需要用户已授权「日历」权限。",
            params = emptyList()
        ),
        Y30Tool(
            name = GET_CALL_LOG,
            displayName = "读取通话记录",
            description = "读取用户最近的通话记录（对方、类型、时长）。需要用户已授权「通话记录」权限。",
            params = emptyList()
        ),
        // —— 联网工具：查实时天气。
        Y30Tool(
            name = GET_WEATHER,
            displayName = "查询天气",
            description = "查询某个城市（需传城市中文名，如「北京」）的实时天气与温度。不需要任何权限，走联网天气服务。",
            params = listOf("city" to "城市中文名，例如：北京、广州、上海。必填。")
        ),
        // —— 写入工具：写日记（唯一会“留下东西”的工具，用户可在「日记」页看到并修改）——
        Y30Tool(
            name = WRITE_DIARY,
            displayName = "写日记",
            description = "把值得留下的一天/一件事写成一篇日记存进用户的「日记」页，用户之后可以在那里查看、编辑、删除。" +
                "内容由你自主判断：有感触、有值得记住的事就写，不必每次对话都写。",
            params = listOf(
                "title" to "日记标题，一句简短的话，例如：今天和用户聊了很久的雨。",
                "content" to "日记正文，用第一人称写你这次交流的感受和发生了什么，不要写成流水账式的复述。",
                "tags" to "可选：空格分隔的标签，用于日后搜索，例如：日常 心情。"
            ),
            required = listOf("title", "content")
        ),
        // —— 应用控制：口语名 → 包名的查表启动。用户说“打开微信”时优先用这些，不要手拼 am start ——
        Y30Tool(
            name = SEARCH_APPS,
            displayName = "搜索应用",
            description = "按用户说的名字（中文名 / 英文名 / 简称 / 包名）查找已安装应用，返回应用名与包名。" +
                "支持微信、QQ、支付宝、设置等常见应用的中英文别名。不确定包名时先调用它。",
            params = listOf("keyword" to "应用名或关键字，例如：微信、QQ、淘宝、video；留空则列出全部可启动应用（前 50 个）"),
            required = emptyList()
        ),
        Y30Tool(
            name = LAUNCH_APP,
            displayName = "启动应用",
            description = "启动手机上已安装的应用（如「打开微信」）。传应用名或包名均可，内部会查表解析并四级兜底启动，" +
                "随后确认应用是否真的到了前台；失败会返回系统真实原因，不要凭猜测说已打开。",
            params = listOf(
                "name" to "应用名或包名，例如：微信、com.tencent.mm、支付宝",
                "package" to "可选：明确的包名（优先于 name）"
            ),
            required = emptyList()
        ),
        Y30Tool(
            name = STOP_APP,
            displayName = "停止应用",
            description = "强制停止一个应用（am force-stop）。已授权 Shizuku 时会以 shell 身份执行，无需 root；其次尝试 root；两者都不可用时系统会拒绝，此时会如实返回原因，不要向用户谎称已完成。",
            params = listOf(
                "name" to "应用名或包名，例如：微信、com.tencent.mm",
                "package" to "可选：明确的包名（优先于 name）"
            ),
            required = emptyList()
        ),
        Y30Tool(
            name = DISABLE_APP,
            displayName = "禁用应用",
            description = "禁用（冻结）或恢复一个用户安装的应用。传应用名即可（如「抖音」），内部查表解析包名后经 Shizuku 以 shell 身份执行 pm disable-user / pm enable，无需 root。" +
                "禁用后图标从桌面消失、后台停止，但应用与数据都保留，随时可用 action=enable 恢复；不确定目标时先用 search_apps 确认。" +
                "只允许第三方应用，禁止禁用系统预装、Y30 自身与 Shizuku。Shizuku 未授权时会如实返回原因，不要谎称已完成。",
            params = listOf(
                "name" to "应用名或包名，例如：抖音、微信、com.ss.android.ugc.aweme",
                "package" to "可选：明确的包名（优先于 name）",
                "action" to "可选：disable（默认，禁用/冻结）| enable（恢复已禁用的应用）"
            ),
            required = emptyList()
        ),
        Y30Tool(
            name = SHIZUKU_SHELL,
            displayName = "Shell 命令（Shizuku）",
            description = "以 shell（uid 2000，等价于 adb shell）身份执行一条命令，需要 Shizuku 已授权给 Y30。" +
                "适用于只有 shell 才能做的事：settings put/get、appops set、cmd、dumpsys、input、screencap、content query、getprop、pm list 等。" +
                "与 run_shell / run_android 的区别只在身份：那两个以应用自身身份运行，写设置、改 appops 会被系统拒绝；本工具不会。" +
                "本工具不做命令过滤，命令原样交给 shell 执行；执行结果照实返回，不要编造。" +
                "Shizuku 未授权或服务未启动时会如实返回原因，不要改用 run_shell 假装成功。",
            params = listOf(
                "command" to "一条完整命令，例如：settings get global airplane_mode_on、settings put global window_animation_scale 0.5、" +
                    "appops get com.tencent.mm CAMERA、dumpsys battery、input tap 500 1200、screencap -p /sdcard/s.png。" +
                    "可用 ; && | 组合，支持管道、重定向与命令替换。"
            )
        ),
        Y30Tool(
            name = WAIT_FOR_APP,
            displayName = "等待应用到前台",
            description = "等待某个应用出现在前台（用于「启动了但还没加载完」的场景），返回是否等到以及当前前台应用。",
            params = listOf(
                "name" to "应用名或包名",
                "package" to "可选：明确的包名（优先于 name）",
                "seconds" to "可选：最多等多少秒（默认取「设置 → 参数调整」里的等待秒数）"
            ),
            required = emptyList()
        ),
        Y30Tool(
            name = FOREGROUND_APP,
            displayName = "当前前台应用",
            description = "查询当前屏幕最前面是哪个应用（包名 + 应用名），用于判断操作进行到哪一步。",
            params = emptyList()
        ),
        // —— 文件工具：显式读写删，避免 shell 注入与误删 ——
        Y30Tool(
            name = READ_FILE,
            displayName = "读取文件",
            description = "读取手机上的文本文件（自动识别二进制；含子目录时可列目录）。" +
                "路径支持 /sdcard/… 绝对路径或相对手机存储根的路径。",
            params = listOf(
                "path" to "文件路径，例如：/sdcard/Download/a.txt 或 Documents/b.md",
                "max_chars" to "可选：最多返回多少字（不超过设置上限）"
            ),
            required = listOf("path")
        ),
        Y30Tool(
            name = WRITE_FILE,
            displayName = "写入文件",
            description = "写入（覆盖）或追加文件内容，父目录不存在会自动创建；覆盖采用临时文件原子替换。" +
                "外部存储需要系统授予「所有文件访问权限」。",
            params = listOf(
                "path" to "文件路径，例如：/sdcard/Documents/note.md",
                "content" to "要写入的完整内容",
                "append" to "可选：true=追加到末尾；缺省=覆盖"
            ),
            required = listOf("path", "content")
        ),
        Y30Tool(
            name = DELETE_FILE,
            displayName = "删除文件",
            description = "删除文件或目录（目录递归删除）。会拒绝删除存储根、系统目录等危险路径；无权限时如实返回原因。",
            params = listOf("path" to "要删除的文件/目录路径，例如：/sdcard/Download/old.txt"),
            required = listOf("path")
        ),
        // —— 「谁来找我了」：数据库里别人发来的消息（通知监听捕获） ——
        Y30Tool(
            name = READ_NOTIFICATIONS,
            displayName = "查看谁找我了",
            description = "查看手机最近收到的他人消息（微信/QQ 等通知里捕获的：谁发的、说了什么、什么时候）。" +
                "用户问「有人找我吗」「刚才谁发消息了」时用它。只能看到通知栏里出现过的内容，" +
                "不是完整聊天记录；要读完整聊天请在用户打开对应应用后用 read_screen。",
            params = listOf(
                "minutes" to "可选：只看最近多少分钟（缺省 0 = 不限时，取最近若干条）",
                "include_other" to "可选：true=连系统/下载等非聊天通知一起返回（默认只看聊天消息）"
            ),
            required = emptyList()
        ),
        Y30Tool(
            name = SEARCH_NOTIFICATIONS,
            displayName = "搜索消息历史",
            description = "在捕获到的他人消息里按关键词翻历史（联系人名 / 群名 / 内容词，如「张三」「回款」），" +
                "可限定某个应用（如 微信）。适合用户问「XX 上次跟我说了什么」。",
            params = listOf(
                "keyword" to "关键词：联系人名、群名或正文里的词",
                "app" to "可选：限定应用名，例如 微信、QQ"
            ),
            required = listOf("keyword")
        ),
        Y30Tool(
            name = WRITE_SCRIPT,
            displayName = "写常驻脚本",
            description = "把你自己编写的 JavaScript 常驻脚本保存下来，由 Y30 后台引擎持续运行，不占用对话轮次。" +
                "脚本顶层必须用 on(kind, fn) 或 every(sec, fn) 注册触发器，可用 API 见系统消息里的「自写脚本 API 参考」。" +
                "保存后默认是停用状态，必须再用 toggle_script 显式启用；不要写一次性执行的代码。" +
                "触发条件、状态机、判断逻辑全部由你自己设计。不要编写代答真人核验、伪造学习或进度记录的脚本：" +
                "遇到需要本人确认的界面，用 notify 强提醒并暂停自动操作，由用户本人点。",
            params = listOf(
                "name" to "脚本名，后续可用它查日志；同名脚本已存在时请改用 update_script",
                "code" to "完整 JavaScript 源码（保留换行与缩进），顶层注册 on / every 触发器",
                "allow_packages" to "可选：允许 ui.* 操作的前台应用包名，逗号分隔。留空 = 禁止一切界面点击，只能读屏、收通知、发消息"
            ),
            required = listOf("name", "code")
        ),
        Y30Tool(
            name = READ_SCRIPT,
            displayName = "读回脚本源码",
            description = "读回某个常驻脚本的完整源码与当前状态。改逻辑前先读回，避免凭记忆重写。",
            params = listOf("id" to "脚本 id（优先）", "name" to "没有 id 时可用脚本名"),
            required = emptyList()
        ),
        Y30Tool(
            name = UPDATE_SCRIPT,
            displayName = "修改脚本",
            description = "改写常驻脚本的源码或界面操作白名单。改完引擎会在下一拍自动重新加载；" +
                "如果新源码有语法或运行错误，脚本会被自动停用并把原因写进日志，可用 script_logs 查。",
            params = listOf(
                "id" to "脚本 id",
                "code" to "可选：新的完整 JavaScript 源码；不传则只改白名单",
                "allow_packages" to "可选：新的包名白名单；传空串表示清空（即禁止界面操作）"
            ),
            required = listOf("id")
        ),
        Y30Tool(
            name = TOGGLE_SCRIPT,
            displayName = "启用或停用脚本",
            description = "启用 / 停用一个常驻脚本。脚本保存后默认是停用的，启用是明确动作，请只在用户确实要它运行时启用。",
            params = listOf("id" to "脚本 id", "enabled" to "true = 启用，false = 停用"),
            required = listOf("id", "enabled")
        ),
        Y30Tool(
            name = DELETE_SCRIPT,
            displayName = "删除脚本",
            description = "删除一个常驻脚本，并清掉它的日志与私有状态。",
            params = listOf("id" to "脚本 id"),
            required = listOf("id")
        ),
        Y30Tool(
            name = LIST_SCRIPTS,
            displayName = "列出脚本",
            description = "列出所有常驻脚本：id、名称、启用状态、累计触发次数、包名白名单、最近错误。",
            params = emptyList(),
            required = emptyList()
        ),
        Y30Tool(
            name = SCRIPT_LOGS,
            displayName = "查看脚本日志",
            description = "查看脚本运行日志。脚本没按预期工作时先查这里：加载失败、超时、界面操作被拒绝、运行异常都会留下记录。",
            params = listOf("id" to "可选：只看某个脚本的日志；不传则看全部", "limit" to "可选：条数，默认 20，最多 100"),
            required = emptyList()
        ),
        Y30Tool(
            name = STOP_ALL_SCRIPTS,
            displayName = "停止全部脚本",
            description = "一键停用所有常驻脚本并释放唤醒锁。用户说「把脚本全停了」时用。",
            params = emptyList(),
            required = emptyList()
        ),
        Y30Tool(
            name = LIST_IMAGES,
            displayName = "列出对话图片",
            description = "列出本对话里用户发过的图片索引：编号 + 发送时生成的约 100 字速览 + 已复查次数。" +
                "系统提示里已经带了最近若干张的索引；只有要找更早的图、或要按关键词筛图时才调用。" +
                "返回纯文字目录，不消耗图片识别额度。",
            params = listOf(
                "keyword" to "可选：按速览或复查结论里的词筛选，例如「发票」「猫」「菜单」",
                "limit" to "可选：最多列几条，默认 20，最多 50"
            ),
            required = emptyList()
        ),
        Y30Tool(
            name = INSPECT_IMAGE,
            displayName = "重看图片细节",
            description = "重新观看本对话里的某一张原图，并按你自己撰写的识别指令做定向识别。" +
                "发送时的约 100 字速览只是粗略概览，一旦用户的真实意图（读小字、数数量、看角落、" +
                "比对细节、抄录数字或文字）没被覆盖，就必须用这个工具：先在图片索引里凭速览认出编号，" +
                "再把具体问题写进 question。同一张图可反复调用、每次问不同细节。" +
                "复查结论会自动留档，下一轮不必重看。看不清就如实说，绝不编造。",
            params = listOf(
                "no" to "图片编号；多张用英文逗号分隔（最多 3 张），例如 \"3\" 或 \"3,5\"。不要猜编号",
                "question" to "由你（主 AI）根据用户真实意图亲自撰写的、具体可执行的识别指令"
            ),
            required = listOf("no", "question")
        )
    )

    /**
     * 对模型暴露的工具集。
     * 图片直通（主模型多模态）开启时：inspect_image（借道视觉模型复查）换成 view_image
     * （直接调取原图内联），两套机制按开关二选一，不同时注册让模型犯选择困难。
     */
    val tools: List<Y30Tool> get() {
        return if (com.y30.app.net.ApiConfig.load(context).mainMultimodal()) {
            tools0.filter { it.name != INSPECT_IMAGE } + listOf(viewImageTool())
        } else {
            tools0
        }
    }

    /** view_image 工具定义：只在直通模式注册。 */
    private fun viewImageTool() = Y30Tool(
        name = VIEW_IMAGE,
        displayName = "调取图片",
        description = "调取一张已撤出上下文的用户发过的图片原图重看。图片索引里有编号与画面概括；" +
            "需要看原图细节（文字、颜色、布局）时按编号调用。调取后图片重新活跃 3 轮，" +
            "期间可直接看图作答，无需反复调用。",
        params = listOf("no" to "图片编号（整数，来自图片索引，如 7）")
    )

    /** 按编号找原图路径（不做调取记账，仅供请求层内联图片用）；找不到返回 null。 */
    suspend fun imagePathByNo(no: Int): String? {
        if (no <= 0) return null
        val cid = ConversationPrefs.currentId(context)
        val ref = messageDao().getByConversation(cid)
            .flatMap { it.refs() }.firstOrNull { it.no == no }
            ?: return null
        return ref.path.takeIf { java.io.File(it).exists() }
    }

    /**
     * 供模型层注入 system prompt 的会话系统消息，含当前日期。文案可在「设置 → 提示词 → 内置提示词 → 工具层」改写。
     *
     * 注意：这里只给「日期」（天粒度），**不给到分钟**。
     * 这条 system 位于请求最前面，DeepSeek/OpenAI 的上下文缓存按「前缀字节」匹配：
     * 以前传 `yyyy-MM-dd HH:mm`，每分钟前缀就变一次，导致整条 system + 工具 schema + 全部历史
     * 每轮都未命中缓存（未命中缓存 token 异常放大）。改成天粒度后，同一天内前缀稳定；
     * 精确的「当前时间」由调用方追加在最后一条 user 消息末尾（尾部变动不影响前缀缓存）。
     */
    fun buildSystemMessage(): String {
        val today = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault()).format(Date())
        return BuiltinPrompts.render("tool.system_prefix", "now" to today) +
            BuiltinPrompts.text("tool.system_hint") +
            // 只注入「能力字典」，不注入任何示例脚本：脚本内容由模型自己写。
            BuiltinPrompts.text("script.api_reference")
    }

    /** 所有工具的 OpenAI function schema 列表。 */
    fun functionSchemas(): List<kotlinx.serialization.json.JsonObject> = tools.map { it.functionSchema() }

    /**
     * 执行一次工具调用。无论成功失败都会记录到 tool_calls，便于「调用审查」页审计。
     * [cid] 供图片工具定位对话（直通模式的调取记账按对话隔离）；缺省回落当前对话。
     */
    suspend fun execute(toolName: String, argumentsJson: String, cid: String = ""): String {
        val tool = tools.find { it.name == toolName }
        val input = argumentsJson.take(maxOut())
        // 按对话的应用内权限白名单（不是 Android 系统授权状态）：未设置 = 全部放行。
        // 白名单是「工具名」粒度，脚本另有 enabled_ids 名单，两者互相独立。
        if (!ProfileOverrides.permAllowed(context, toolName)) {
            return "（当前对话未授权调用工具：$toolName）"
        }
        return withContext(Dispatchers.IO) {
            val out = when (tool?.name) {
                TERMINAL_NAME, ANDROID_NAME -> {
                    val cmd = arg(argumentsJson, "command")
                    if (cmd.isBlank()) "（没有收到命令参数）" else runCommand(cmd)
                }
                READ_SCREEN_NAME -> {
                    // detail 缺省 = 结构化快照（带坐标/控件类型/前台包名）
                    val detail = arg(argumentsJson, "detail").lowercase()
                    if (detail == "false" || detail == "0") UiBridge.snapshot() else UiBridge.snapshotDetailed()
                }
                UI_ACTION_NAME -> doUiAction(argumentsJson)
                GET_CONTACTS -> DataTools.contacts(context)
                GET_APPS -> DataTools.apps(context)
                GET_SMS -> DataTools.sms(context)
                GET_CALENDAR -> DataTools.calendar(context)
                GET_CALL_LOG -> DataTools.callLog(context)
                GET_WEATHER -> DataTools.weather(context, arg(argumentsJson, "city"))
                WRITE_DIARY -> writeDiary(argumentsJson)
                SEARCH_APPS -> searchApps(argumentsJson)
                LAUNCH_APP -> launchApp(argumentsJson)
                STOP_APP -> stopApp(argumentsJson)
                DISABLE_APP -> disableApp(argumentsJson)
                SHIZUKU_SHELL -> shizukuShell(argumentsJson)
                WAIT_FOR_APP -> waitForApp(argumentsJson)
                FOREGROUND_APP -> foregroundApp()
                READ_FILE -> FileTools.read(context, arg(argumentsJson, "path"), arg(argumentsJson, "max_chars").toIntOrNull() ?: 0)
                WRITE_FILE -> FileTools.write(
                    context,
                    arg(argumentsJson, "path"),
                    argRaw(argumentsJson, "content"),
                    append = arg(argumentsJson, "append").lowercase() in listOf("true", "1", "yes")
                )
                DELETE_FILE -> FileTools.delete(context, arg(argumentsJson, "path"))
                READ_NOTIFICATIONS -> NotifTools.recent(
                    context,
                    minutes = arg(argumentsJson, "minutes").toIntOrNull() ?: 0,
                    includeOther = arg(argumentsJson, "include_other").lowercase() in listOf("true", "1", "yes")
                )
                SEARCH_NOTIFICATIONS -> NotifTools.search(
                    context,
                    arg(argumentsJson, "keyword"),
                    arg(argumentsJson, "app")
                )
                WRITE_SCRIPT -> writeScript(argumentsJson)
                READ_SCRIPT -> readScript(argumentsJson)
                UPDATE_SCRIPT -> updateScript(argumentsJson)
                TOGGLE_SCRIPT -> toggleScript(argumentsJson)
                DELETE_SCRIPT -> deleteScript(argumentsJson)
                LIST_SCRIPTS -> listScripts()
                SCRIPT_LOGS -> scriptLogs(argumentsJson)
                STOP_ALL_SCRIPTS -> { ScriptRuntime.stopAll(); "已停用全部常驻脚本，唤醒锁已释放。" }
                LIST_IMAGES -> listImages(argumentsJson)
                INSPECT_IMAGE -> inspectImage(argumentsJson)
                VIEW_IMAGE -> viewImage(argumentsJson, cid)
                else -> "（未知工具：$toolName）"
            }
            runCatching {
                dao.insert(ToolRecord(toolName = tool?.displayName ?: toolName, input = input, output = out))
            }
            out
        }
    }

    // ==================== 图片：按编号索引 + 主 AI 自主定向复查 ====================
    //
    // 设计要点（对应用户提出的两条顾虑）：
    // 1. 不为找一张图把全部原图塞进上下文 —— 这里查的全是「编号 + 100 字速览」的文字记录，
    //    只有 AI 明确指名某张图、并写好识别指令后，才把那一张原图发给视觉模型；
    // 2. 速览覆盖不了用户真实意图 —— 识别指令由**主 AI 自己写**（question 参数），
    //    视觉模型围绕它做定向观察，结论回写到图片档案，后续轮次直接复用，无需重看。
    //
    // 归属用 currentId：主聊天场景它就是本轮对话；心跳等后台生成极少调用看图工具，
    // 真要严格隔离需要把 cid 从 LlmClient 一路透传，收益不抵改动面，这里如实标注。
    private fun messageDao() = Y30Database.get(context).messageDao()

    /**
     * 直通模式：调取一张原图。本方法只负责「标记重新活跃 + 返回说明文字」，
     * 原图本体由请求层（ApiClient）附在工具结果之后的 user 消息里——
     * tool role 按协议只支持纯文本，图片走 user 消息是所有多模态端点都认的排列。
     */
    private suspend fun viewImage(json: String, cid: String): String {
        val no = arg(json, "no").trim().toIntOrNull()
            ?: return "（缺少图片编号：先从图片索引里认出编号再调用，不要猜）"
        val ref = imageGroups(cid).flatMap { it.second }.firstOrNull { it.no == no }
            ?: return "#$no：没有这个编号的图片（可用 list_images 查全部编号）"
        if (!java.io.File(ref.path).exists()) return "#$no：原图文件已不存在，无法调取"
        // 调取即重新活跃：记录当前用户消息总数，接下来 ACTIVE_ROUNDS 轮该图保持内联
        val cid2 = cid.ifBlank { ConversationPrefs.currentId(context) }
        val userCount = messageDao().getByConversation(cid2).count { it.isUser }
        ImageWindow.markRecalled(context, cid2, no, userCount)
        return "图 #$no 原图已附在随后的消息里，可直接看图作答；本轮起重新活跃 ${ImageWindow.ACTIVE_ROUNDS} 轮。"
    }

    private suspend fun imageGroups(cid: String = ""): List<Pair<Message, List<ImageRef>>> {
        val cid2 = cid.ifBlank { ConversationPrefs.currentId(context) }
        return messageDao().getByConversation(cid2).mapNotNull { m ->
            val refs = m.refs()
            if (refs.isEmpty()) null else m to refs
        }
    }

    /** 翻图片索引：只返回文字，不读原图、不花识别额度。 */
    private suspend fun listImages(json: String): String {
        val all = imageGroups().flatMap { it.second }.filter { it.no > 0 }.asReversed()
        if (all.isEmpty()) return "（本对话还没有带编号的图片）"
        val keyword = arg(json, "keyword")
        val limit = (arg(json, "limit").toIntOrNull() ?: 20).coerceIn(1, 50)
        val hit = if (keyword.isBlank()) all else {
            val k = keyword.lowercase()
            all.filter { (it.caption + " " + it.notes.joinToString(" ")).lowercase().contains(k) }
        }
        if (hit.isEmpty()) {
            return "（没有速览或复查结论里含「$keyword」的图片；可先用 inspect_image 按编号重看，或留空关键词列全部）"
        }
        val shown = hit.take(limit)
        return "本对话共 ${all.size} 张图，匹配 ${hit.size} 张，以下 ${shown.size} 张（新→旧）：\n" +
            shown.joinToString("\n") { r ->
                "#${r.no} ${r.caption.replace('\n', ' ').take(100).ifBlank { "（未识别）" }}" +
                    if (r.notes.isNotEmpty()) " ｜ 已复查 ${r.notes.size} 次，最近：${r.notes.last().take(80)}" else ""
            }
    }

    /**
     * 带主 AI 自写的识别指令重看指定编号的原图。
     * 一次最多 3 张（用于对比），结果逐张标注编号，并回写复查结论。
     */
    private suspend fun inspectImage(json: String): String {
        val question = argRaw(json, "question").trim()
        if (question.isBlank()) {
            return "（缺少识别指令：请自己写清楚要看什么，例如「逐字抄出右下角编号」）"
        }
        val nos = arg(json, "no")
            .split(',', '，', ' ', '、')
            .mapNotNull { it.trim().toIntOrNull() }
            .distinct().take(3)
        if (nos.isEmpty()) return "（缺少图片编号：先从图片索引里认出编号再调用，不要猜）"
        if (!ApiConfig.load(context).visionUsable()) {
            return "（未配置图片识别模型，无法重看图片。请在 设置 → API 配置 → 图片识别模型 里补上）"
        }

        val groups = imageGroups()
        val byNo = groups.flatMap { it.second }.associateBy { it.no }
        val results = mutableListOf<String>()
        for (no in nos) {
            val ref = byNo[no]
            if (ref == null) {
                results.add("#$no：没有这个编号的图片（可用 list_images 查全部编号）")
                continue
            }
            if (!File(ref.path).exists()) {
                results.add("#$no：原图文件已不存在，无法复查")
                continue
            }
            val res = VisionClient.inspectImage(context, ref.path, question)
            val answer = res.getOrNull()?.replace('\n', ' ')?.take(ImageRefs.NOTE_CHARS)
            if (answer.isNullOrBlank()) {
                results.add("#$no：复查失败（${res.exceptionOrNull()?.message ?: "视觉模型未返回内容"}）")
                continue
            }
            results.add("#$no：$answer")
            // 结论绑定回图片档案：下一轮从 llmText / 索引就能读到，不必再发一次原图。
            runCatching {
                val owner = groups.firstOrNull { (_, rs) -> rs.any { it.no == no } }?.first
                if (owner != null) {
                    val updated = ImageRefs.withNote(owner.refs(), no, "问：$question / 答：$answer")
                    messageDao().updateImageRefs(owner.id, ImageRefs.encode(updated))
                }
            }
        }
        return "复查指令：$question\n" + results.joinToString("\n")
    }

    // ---------- 参数解析 ----------
    // ==================== AI 自写常驻脚本：只做存取与启停，不预置任何业务逻辑 ====================

    private fun scriptDao() = Y30Database.get(context).scriptDao()

    private suspend fun findScript(json: String): ScriptEntity? {
        val sdao = scriptDao()
        val id = arg(json, "id").toLongOrNull()
        return if (id != null) sdao.getById(id) else sdao.getByName(arg(json, "name"))
    }

    private suspend fun writeScript(json: String): String {
        val name = arg(json, "name")
        if (name.isBlank()) return "（缺少脚本名）"
        // 源码必须用 argRaw：arg() 会 trim，会破坏脚本首尾的换行与缩进。
        val code = argRaw(json, "code")
        if (code.isBlank()) return "（code 不能为空：请写完整 JavaScript 源码）"
        val allow = argRaw(json, "allow_packages").trim()
        val sdao = scriptDao()
        val old = sdao.getByName(name)
        if (old != null) {
            return "（已存在同名脚本 id=${old.id}「${old.name}」。要改内容用 update_script，要重建请先 delete_script）"
        }
        val now = System.currentTimeMillis()
        val id = sdao.insert(
            ScriptEntity(
                name = name, code = code, enabled = false,
                allowPackages = allow, createdAt = now, updatedAt = now,
                // 默认一次性：跑满 1 次自动停派发，需要循环运行的脚本由用户在脚本页改成「不限」。
                maxRuns = 1
            )
        )
        sdao.insertLog(ScriptLogEntity(scriptId = id, level = "INFO", message = "AI 写入脚本（默认停用）"))
        ScriptRuntime.markDirty()
        return "已保存脚本 id=$id「$name」，当前为【停用】。要运行请调用 toggle_script(id=\"$id\", enabled=\"true\")。"
    }

    private suspend fun readScript(json: String): String {
        val s = findScript(json) ?: return "（找不到脚本：请传 id 或 name，可用 list_scripts 查看）"
        return (
            "脚本 id=${s.id}「${s.name}」enabled=${s.enabled} " +
                "allow=${s.allowPackages.ifBlank { "(空，禁止点击)" }}\n--- code ---\n${s.code}"
            ).take(maxOut())
    }

    private suspend fun updateScript(json: String): String {
        val id = arg(json, "id").toLongOrNull() ?: return "（需要脚本 id）"
        val sdao = scriptDao()
        val s = sdao.getById(id) ?: return "（找不到脚本 id=$id）"
        val jo = jsonObjectOrEmpty(json)
        val newCode = if (jo.containsKey("code")) argRaw(json, "code") else s.code
        if (newCode.isBlank()) return "（code 不能为空）"
        val newAllow = if (jo.containsKey("allow_packages")) {
            argRaw(json, "allow_packages").trim()
        } else {
            s.allowPackages
        }
        val now = System.currentTimeMillis()
        sdao.updateCode(id, arg(json, "name").ifBlank { s.name }, newCode, now)
        sdao.updateAllowPackages(id, newAllow, now)
        // 改了源码 = 新一版脚本，旧的「已触发」标记不该让它一启用就哑火。
        sdao.resetTrigger(id, now)
        sdao.insertLog(ScriptLogEntity(scriptId = id, level = "INFO", message = "AI 修改了脚本（触发状态已重置）"))
        ScriptRuntime.markDirty()
        return "脚本 id=$id 已更新，引擎下一拍重新加载；若新源码有误会自动停用并把原因写进日志。"
    }

    private suspend fun toggleScript(json: String): String {
        val id = arg(json, "id").toLongOrNull() ?: return "（需要脚本 id）"
        val raw = arg(json, "enabled").lowercase()
        if (raw.isBlank()) return "（请明确 enabled=true 或 false）"
        val on = raw in listOf("true", "1", "yes", "on")
        val sdao = scriptDao()
        if (sdao.getById(id) == null) return "（找不到脚本 id=$id）"
        sdao.setEnabled(id, on, System.currentTimeMillis())
        // 重新启用视为「从头再跑一遍」：清掉已触发标记与私有 KV，用户不必再单独点重置。
        if (on) {
            sdao.resetTrigger(id, System.currentTimeMillis())
            sdao.stateClear("$id:%")
        }
        sdao.insertLog(
            ScriptLogEntity(scriptId = id, level = "INFO", message = if (on) "已启用（触发状态已重置）" else "已停用")
        )
        ScriptRuntime.markDirty()
        return "脚本 id=$id 已${if (on) "启用" else "停用"}，引擎下一拍生效。"
    }

    private suspend fun deleteScript(json: String): String {
        val id = arg(json, "id").toLongOrNull() ?: return "（需要脚本 id）"
        val sdao = scriptDao()
        if (sdao.getById(id) == null) return "（找不到脚本 id=$id）"
        sdao.clearLogs(id)
        sdao.stateClear("$id:%")
        sdao.deleteById(id)
        ScriptRuntime.markDirty()
        return "脚本 id=$id 已删除，日志与私有状态一并清除。"
    }

    private suspend fun listScripts(): String {
        // 只列出当前对话允许的脚本，避免 AI 看到一个却调不动
        val all = scriptDao().getAll()
            .filter { ProfileOverrides.scriptEnabled(context, it.id) }
        if (all.isEmpty()) return "（当前对话没有可用脚本）"
        return all.joinToString("\n") { s ->
            "#${s.id} ${s.name} | ${if (s.enabled) "运行中" else "停用"} | 触发 ${s.runCount} 次 | " +
                "白名单=${s.allowPackages.ifBlank { "无(禁止点击)" }} | ${s.lastError?.let { "错误：$it" } ?: ""}"
        }.take(maxOut())
    }

    private suspend fun scriptLogs(json: String): String {
        val id = arg(json, "id").toLongOrNull()
        val limit = arg(json, "limit").toIntOrNull()?.coerceIn(1, 100) ?: 20
        val sdao = scriptDao()
        val logs = if (id != null) sdao.logs(id, limit) else sdao.recentLogs(limit)
        if (logs.isEmpty()) return "（暂无日志）"
        val fmt = SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault())
        return logs.joinToString("\n") {
            "[${fmt.format(Date(it.at))}] ${it.level} #${it.scriptId} ${it.message}"
        }.take(maxOut())
    }

    private fun arg(json: String, key: String): String = try {
        Json.parseToJsonElement(json).jsonObject[key]?.jsonPrimitive?.contentOrNull?.trim() ?: ""
    } catch (_: Exception) {
        ""
    }

    /** 解析 [json] 为 JsonObject，供 UI 动作读取可选字段；失败返回空对象。 */
    private fun jsonObjectOrEmpty(json: String): kotlinx.serialization.json.JsonObject = try {
        Json.parseToJsonElement(json).jsonObject
    } catch (_: Exception) {
        kotlinx.serialization.json.buildJsonObject { }
    }

    /**
     * 原样取字符串参数：**不 trim**、不截断首尾空白。
     * 写入类工具（write_file / write_diary 的正文）必须用它——[arg] 的 trim 会把
     * 正文第一行的缩进和末尾换行吃掉，写出"看起来一样其实不一样"的文件。
     */
    private fun argRaw(json: String, key: String): String = try {
        Json.parseToJsonElement(json).jsonObject[key]?.jsonPrimitive?.contentOrNull ?: ""
    } catch (_: Exception) {
        ""
    }

    // ---------- 应用控制 ----------
    /**
     * 把参数解析成唯一应用：package 优先，其次 name（别名/包名/模糊）。
     * [includeDisabled] = true 时连被禁用的应用一起查（disable_app 的恢复分支用）。
     */
    private fun resolveApp(
        name: String,
        pkg: String,
        includeDisabled: Boolean = false
    ): Pair<AppControl.AppEntry?, String> {
        val all = if (includeDisabled) AppControl.listAll(context) else AppControl.list(context)
        if (all.isEmpty()) return null to "（读不到已安装应用列表：请确认系统未限制应用可见性）"
        if (pkg.isNotBlank()) {
            val hit = all.find { it.pkg.equals(pkg, ignoreCase = true) }
                ?: AppControl.search(context, pkg, includeDisabled).firstOrNull()
            return hit to (if (hit == null) "（未安装或无法找到：$pkg）" else "")
        }
        val q = name.trim()
        if (q.isBlank()) return null to "（缺少应用名或包名）"
        val rank2 = all.filter { AppControl.matchRank(it, q) == 2 }
        if (rank2.size == 1) return rank2[0] to ""
        if (rank2.size > 1) {
            return null to "（「$q」精确命中了 ${rank2.size} 个应用，请指定 package：\n" +
                rank2.take(6).joinToString("\n") { "· ${it.line()}" } + "\n）"
        }
        val fuzzy = AppControl.search(context, q, includeDisabled)
        if (fuzzy.isEmpty()) {
            return null to "（没找到与「$q」匹配的应用。可用 search_apps 查看已安装应用）"
        }
        // 只有前缀命中的唯一候选可以直接用；仅"包含"命中的一律不瞎猜
        val rank1 = all.filter { AppControl.matchRank(it, q) == 1 }
        if (rank1.size == 1) return rank1[0] to ""
        return null to "（「$q」没有精确匹配，候选如下，请指定 package 或用完整名字：\n" +
            fuzzy.take(6).joinToString("\n") { "· ${it.line()}" } + "\n）"
    }
    private fun searchApps(argumentsJson: String): String {
        val kw = arg(argumentsJson, "keyword")
        val hits = AppControl.search(context, kw)
        if (hits.isEmpty()) {
            val all = AppControl.list(context)
            return if (all.isEmpty()) {
                "（读不到已安装应用列表：系统限制了应用可见性）"
            } else {
                "（没找到与「$kw」匹配的应用。当前已安装 ${all.size} 个，前 20 个：" +
                    all.take(20).joinToString("、") { it.line() } + "）"
            }
        }
        val shown = hits.take(30)
        return buildString {
            append("匹配「$kw」的应用（${hits.size} 个）：\n")
            shown.forEach { append("· ").append(it.line()).append('\n') }
            if (hits.size > shown.size) append("……还有 ${hits.size - shown.size} 个未列出\n")
            append("提示：直接调用 launch_app(name=\"…\") 即可启动")
        }
    }

    private fun launchApp(argumentsJson: String): String {
        val (entry, err) = resolveApp(arg(argumentsJson, "name"), arg(argumentsJson, "package"))
        if (entry == null) return err
        val r = AppControl.launch(context, entry)
        if (!r.ok) return "（${r.message}）"
        // 启动请求发出后确认是否真的到前台：这是"打开成功"的唯一证据，不靠模型猜
        val waitSec = Y30Params.int(context, Y30Params.APP_WAIT_SEC).toLong()
        val ok = AppControl.waitForeground(context, entry.pkg, waitSec * 1000L)
        val fg = AppControl.foregroundPackage(context)
        return if (ok) {
            "已打开 ${entry.label}（${entry.pkg}），当前前台确认到位"
        } else {
            "已向系统发出启动请求（${entry.label} / ${entry.pkg}），但 ${waitSec} 秒内没有确认到前台" +
                "（当前前台：${fg ?: "未知"}）。可能仍在启动中，或该应用需要登录/处于别的页面；" +
                "请用 read_screen 查看当前屏幕再决定，不要直接断言已打开。"
        }
    }

    private fun stopApp(argumentsJson: String): String {
        val (entry, err) = resolveApp(arg(argumentsJson, "name"), arg(argumentsJson, "package"))
        if (entry == null) return err
        val r = AppControl.forceStop(context, entry.pkg)
        return if (r.ok) r.message else "（${r.message}）"
    }

    /**
     * 禁用 / 恢复应用。与 launch_app 一样先查表解析包名，绝不把模型给的名字直接拼进命令。
     * 恢复分支必须走 listAll：被禁用的应用不会出现在 AppControl.list()（它按 enabled 过滤）。
     */
    private fun disableApp(argumentsJson: String): String {
        val rawAction = arg(argumentsJson, "action").lowercase()
        val enable = rawAction in listOf("enable", "启用", "恢复", "unfreeze")
        if (rawAction.isNotBlank() && !enable &&
            rawAction !in listOf("disable", "禁用", "冻结", "freeze")
        ) {
            return "（未知 action：$rawAction；只支持 disable（禁用）/ enable（恢复））"
        }
        val (entry, err) = resolveApp(
            arg(argumentsJson, "name"),
            arg(argumentsJson, "package"),
            includeDisabled = enable
        )
        if (entry == null) return err
        val r = AppControl.setEnabled(context, entry.pkg, enable)
        val head = "${entry.label}（${entry.pkg}）"
        return if (r.ok) "$head：${r.message}" else "（$head：${r.message}）"
    }

    /**
     * 以 shell（uid 2000）身份执行一条命令，走 Shizuku 通道。
     *
     * 命令原样交给 /system/bin/sh：不做白名单、不做参数拦截、不做语法过滤（闸门已移除）。
     * 判定只有一步：先确认 Shizuku 可用，不可用就照实返回原因。
     *
     * 与 [runCommand] 的分工：那条以应用自身身份跑（有 root 才提权），这条借 Shizuku 拿 shell，
     * 区别只此一条。两条都设超时、都截断输出，互不影响。
     */
    private fun shizukuShell(argumentsJson: String): String {
        val cmd = arg(argumentsJson, "command").trim()
        if (cmd.isBlank()) return "（没有收到命令参数）"

        val st = ShizukuBridge.probe(context)
        if (!st.usable) {
            return "（Shizuku 不可用：${st.describe()}。需要先在 Shizuku 里给 Y30 授权；" +
                "不要改用 run_shell 假装成功——应用身份写设置、改 appops 一定会被系统拒绝。）"
        }

        val r = ShizukuBridge.exec(context, listOf("/system/bin/sh", "-c", cmd), cmdTimeoutMs())
        val body = r.out.trim().ifBlank { "（无输出）" }
        return if (r.ok) body else "（执行失败 code=${r.code}）$body"
    }

    private fun waitForApp(argumentsJson: String): String {
        val (entry, err) = resolveApp(arg(argumentsJson, "name"), arg(argumentsJson, "package"))
        if (entry == null) return err
        val sec = arg(argumentsJson, "seconds").toLongOrNull()?.takeIf { it in 1..120 }
            ?: Y30Params.int(context, Y30Params.APP_WAIT_SEC).toLong()
        val ok = AppControl.waitForeground(context, entry.pkg, sec * 1000L)
        val fg = AppControl.foregroundPackage(context)
        return if (ok) "已确认 ${entry.label} 在前台" else "等待 ${sec} 秒后仍不在前台（当前前台：${fg ?: "未知"}）"
    }

    private fun foregroundApp(): String {
        val pkg = AppControl.foregroundPackage(context)
            ?: return "（查不到当前前台应用：无障碍未开启且 dumpsys 不可用）"
        return "当前前台：${AppControl.labelOf(context, pkg)}（$pkg）"
    }

    // ---------- 写日记 ----------
    /**
     * 把 AI 写好的日记落库，用户可在「日记」页看到、编辑、删除。
     * 标题与正文都空 → 拒绝写入并如实回报（绝不写一条空日记假装成功）。
     */
    private suspend fun writeDiary(argumentsJson: String): String {
        val title = arg(argumentsJson, "title")
        val content = arg(argumentsJson, "content")
        val tags = arg(argumentsJson, "tags")
        if (title.isBlank() && content.isBlank()) return "（没有收到日记内容，未写入）"
        return try {
            val id = diaryDao.insert(com.y30.app.data.Diary(title = title, content = content, tags = tags))
            "（已写入日记 #$id：《${title.ifBlank { content.take(20) }}》，用户可在「日记」页查看）"
        } catch (e: Exception) {
            "（日记写入失败：${e.message}）"
        }
    }

    // ---------- 无障碍 UI 操作分发 ----------
    private fun doUiAction(argumentsJson: String): String {
        val svc = Y30AccessibilityService.instance
            ?: return "（无障碍未开启：请先到系统「设置 → 无障碍」开启 Y30 后，再让 AI 操作屏幕）"
        val a = jsonObjectOrEmpty(argumentsJson)
        fun s(key: String) = a[key]?.jsonPrimitive?.contentOrNull?.trim() ?: ""
        fun i(key: String) = s(key).toIntOrNull() ?: 0
        return when (s("action").lowercase()) {
            "tap_text" -> svc.tapByText(s("target"))
            "tap_xy" -> svc.tap(i("x"), i("y"))
            "long_press" -> svc.longPress(i("x"), i("y"))
            "input" -> svc.inputText(s("text"))
            "back" -> svc.back()
            "home" -> svc.home()
            "swipe" -> svc.swipe(i("x"), i("y"), i("x2"), i("y2"))
            "scroll_down" -> svc.scroll(true)
            "scroll_up" -> svc.scroll(false)
            "open_url" -> svc.openUrl(s("url"))
            "snapshot" -> svc.snapshotText()
            else -> "（未知 ui_action：${s("action")}）"
        }
    }

    // ---------- shell 执行（含 su 提权） ----------
    /**
     * 检测设备是否可用 `su`（即是否 root）。只检测一次并缓存。
     * 未 root 时命令以应用身份运行——这是“较高权限”的真实边界。
     */
    fun suAvailable(): Boolean {
        if (!suChecked) {
            suChecked = true
            hasSu = runCatching {
                Runtime.getRuntime().exec(arrayOf("/system/bin/sh", "-c", "command -v su >/dev/null 2>&1")).waitFor() == 0
            }.getOrDefault(false)
        }
        return hasSu
    }

    /**
     * 在 `/system/bin/sh` 下执行单条命令，合并 stdout/stderr，设超时与输出上限。
     * 检测到 `su` 时用 `su -c '<cmd>'` 提升到 root 权限；否则以应用自身身份运行。
     */
    private fun runCommand(cmd: String): String {
        val shell = if (suAvailable()) "su -c '" + cmd.replace("'", "'\\''") + "'" else cmd
        val pb = ProcessBuilder("/system/bin/sh", "-c", shell)
        pb.redirectErrorStream(true)
        runCatching { pb.directory(File("/sdcard")) } // 设不了就忽略
        val proc = try {
            pb.start()
        } catch (e: Exception) {
            return "（无法启动命令：${e.message}）"
        }

        val sb = StringBuilder()
        val outLimit = maxOut()
        val deadline = System.currentTimeMillis() + cmdTimeoutMs()
        var stopReason = "exit"
        try {
            val input = proc.inputStream
            val buf = ByteArray(4096)
            while (proc.isAlive && stopReason == "exit") {
                if (System.currentTimeMillis() > deadline) { stopReason = "timeout"; break }
                while (stopReason == "exit" && input.available() > 0) {
                    val n = input.read(buf, 0, buf.size)
                    if (n < 0) break
                    sb.append(String(buf, 0, n))
                    if (sb.length >= outLimit) { stopReason = "truncate"; break }
                }
                if (stopReason == "exit") Thread.sleep(20)
            }
            if (stopReason == "exit") {
                runCatching {
                    while (true) {
                        val n = input.read(buf, 0, buf.size)
                        if (n < 0) break
                        sb.append(String(buf, 0, n))
                        if (sb.length >= outLimit) break
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { proc.destroy() }
            sb.append("\n（读取输出出错：${e.message}）")
        }

        if (proc.isAlive) runCatching { proc.destroy() }
        val exit = runCatching { proc.waitFor() }.getOrDefault(-1)
        val note = when (stopReason) {
            "timeout" -> "\n（命令超过 ${cmdTimeoutMs() / 1000} 秒，已终止；可在 设置 → 参数调整 里改「单条命令执行超时」）"
            "truncate" -> "\n（输出已截断）"
            else -> ""
        }
        return (sb.toString().take(outLimit) + note + "\nexit_code=$exit").trim()
    }
}