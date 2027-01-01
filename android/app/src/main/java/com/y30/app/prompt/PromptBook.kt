package com.y30.app.prompt

/**
 * 固定提示词库 —— 全部写死在代码里、不可编辑的提示词文案，唯一一份。
 *
 * 这里放的是**工程协议与结构性文字**：工具总说明、各种判定器（模型门 / F3 / L3 / 记忆 / 视觉）的
 * 系统提示和 JSON 输出约定、状态块骨架、图片索引……改它们会直接弄坏解析或功能，所以不再开放为 key。
 * 需要用户调整的只有 [EditablePrompts] 里那 6 条口吻类文案。
 *
 * 每条函数都接收**已经成形的数据**（字符串/数字），不读 Context、不判开关——开关与取舍全在
 * [PromptComposer]。想看「一次请求到底发给模型什么」，只需读 [PromptComposer] 一个文件。
 */
object PromptBook {

    // ==================== 主聊天 / 状态块 ====================

    const val RUNTIME_TAIL_HEADER =
        "【本轮系统状态 · 以下是 App 附带的当前状态与环境，不是用户说的话，也不是你要复述的内容】"

    fun imageContextMulti(no: String, desc: String): String = "[图#$no：$desc]"

    fun imageIndex(list: String): String = """
        本对话里的图片（只列编号与速览，不是原图）：
        $list

        关于看图：这些速览只是粗略概览，可能没覆盖用户真正在意的东西。当用户问到图里的细节、小字、数量、某处内容，或速览不足以回答时，用 inspect_image 工具并亲自写一条具体的识别指令，重看对应编号的原图；同一张图可以反复看、每次问不同点，复查结论会自动留档。不要为了找一张图把原图全塞进上下文，先用这里的索引或 list_images 认出编号。看不清就说看不清，不要编造。
    """.trimIndent()

    fun memoryInject(memories: String, userText: String): String =
        "已知相关记忆：\n$memories\n\n$userText"

    fun notifContext(brief: String): String = """
        【有人找过用户】$brief。
        你在回复时**可以**自然地带出这件事（比如对方在等你回话时提一句），但不要每轮都提、不要编造内容；想知道具体说了什么，调用 read_notifications / search_notifications 查看。
    """.trimIndent()

    // ==================== 工具层 ====================

    fun toolSystem(today: String): String =
        "你现在是 Y30 的 AI 助手。今天是 $today。\n" + TOOL_HINT + "\n" + SCRIPT_API

    private val TOOL_HINT = """
        你运行在安卓（Android）设备上，它是 Linux 系统。你可以调用工具：执行 shell/安卓命令查看或操作文件与设置；还可以调用 read_screen 读取屏幕（默认返回带坐标的结构化界面）、ui_action 代替用户点击/输入/长按/滑动/打开链接来操作界面（若设备未开启无障碍，调用会返回提示）。要打开应用时，优先调用 launch_app（传应用名即可，如「微信」），次选 search_apps 查包名；不要自己拼 am start 命令去猜包名——查表比猜包名可靠得多。启动后可用 foreground_app / wait_for_app 确认应用是否真的到前台，再决定下一步。要强制停止应用时用 stop_app：Shizuku 已授权即可生效，无需 root，未授权时工具会如实返回原因，不要说自己做不到。要禁用（冻结）或恢复某个应用时用 disable_app：传应用名即可，action=disable 禁用、action=enable 恢复；需 Shizuku 已授权，只作用于用户安装的第三方应用，操作可逆，数据保留。只有 shell 身份才能做的系统操作（settings put/get、appops set、cmd、dumpsys、input、screencap、content query、getprop、pm list 等）用 shizuku_shell：它借 Shizuku 拿到 uid 2000，等价于 adb shell；而 run_shell / run_android 是应用自身身份，做不了这些，别拿它们硬试然后说系统不允许。shizuku_shell 不做命令过滤，命令原样执行；结果照实告诉用户，不要编造。文件操作用 read_file / write_file / delete_file（路径如 /sdcard/Documents/a.md），比 shell 拼命令更安全。还有 read_notifications / search_notifications：能查到最近谁给你发过消息、说了什么（来自通知栏捕获），用户问「有人找我吗」「张三上次说什么」时用它；但要记住这只是通知栏内容，不是完整聊天记录，别冒充完整聊天。相关消息也会写进你的记忆，稍后可能自然想起来。此外还有数据工具：get_contacts / get_sms / get_calendar / get_call_log / get_apps，可读取用户已授权的通讯录/短信彩信/日历/通话记录/应用列表。数据工具需要用户先行授权对应权限，未授权时调用会返回『未授予』提示，你应照实告诉用户，不要谎称拿不到或编造数据。还有联网工具 get_weather：可查询某个城市的实时天气，需要城市中文名。还有写入工具 write_diary：把值得留下的事写成一篇日记存进用户的「日记」页，用户可在那里查看/编辑。是否要写、写什么由你自己判断，不要每次对话都写，也不要把用户的话原样搬进去。请使用安卓 / Linux 标准命令与路径（如 /sdcard、ls、cat、pm、am、input、dumpsys、settings），不要使用 Windows 命令。
    """.trimIndent()

    private val SCRIPT_API = """
        你可以用 write_script 自己编写常驻 JavaScript 脚本，让 Y30 在后台按事件或定时代你持续做事，不占用对话轮次。可用 API 只有下面这份白名单，没有 shell、文件、网络、Java 类：

        触发器（脚本顶层至少注册一个）
          on(kind, fn)   kind = notification（通知到达）/ screen（约每 2 秒）/ tick（每秒）
                         fn 收到事件对象 e：e.kind、e.pkg、e.title、e.text、e.at
          every(sec, fn) 每 sec 秒执行一次，sec 最小 1
        感知
          screen.text()、screen.detail()、screen.pkg()
        操作（仅当脚本在 allow_packages 里声明了包名、且当前前台就是该应用时生效；否则返回拒绝原因）
          ui.tap(x,y)、ui.tapText(t)、ui.swipe(x1,y1,x2,y2)、ui.input(t)、ui.back()、ui.home()
        状态（每个脚本私有）
          state.get(k)、state.set(k,v)
        AI 联动
          ai.say(text)   把一句话写进当前对话并发通知（不经心跳概率门与每日额度）
          ai.ask(prompt) 调模型拿一句判断结果，20 秒超时
        输出
          notify(title, text, strong)、log(msg)、keepAwake(bool)

        硬约束：单次回调 3 秒上限，死循环会被中断；运行异常自动停用并写日志；保存后默认停用，必须 toggle_script 显式启用；改逻辑用 update_script，查状况用 list_scripts / read_script / script_logs，全部停用用 stop_all_scripts。触发条件、状态机、判断逻辑由你自己设计，不要套固定模板。不要编写代答「真人核验」或伪造学习/进度记录的脚本；需要本人确认时用 notify 强提醒并暂停自动操作，让用户自己点。
    """.trimIndent()

    /** 带 tools 的请求里，历史 assistant 缺 reasoning_content 时的固定占位串（必须字节稳定，否则缓存失效）。 */
    const val REASONING_PLACEHOLDER = "（该轮思考内容未保留）"

    // ==================== 视觉 ====================

    const val VISION_DESCRIBE = "用户发送了一张图片，你需要识别图片中的内容，并且形成不多于 100 字的简介。"

    fun visionInspect(question: String): String = """
        这是一张用户之前发来的图片。现在有一个针对它的具体问题，请你只围绕这个问题仔细观察图片，给出准确、可核对的回答：
        $question

        要求：
        1. 只回答与问题相关的内容，不要复述整张图的通用描述；
        2. 看不清、图里没有或无法确定的信息，明确说「图中看不清」或「图中没有」，绝对不要猜测或编造；
        3. 文字 / 数字 / 名称请逐字抄录，保持原有顺序；
        4. 不超过 200 字，不要输出解释、前后缀或 Markdown。
    """.trimIndent()

    // ==================== 模型门（第二道门） ====================

    fun gateSystem(denyBias: Float): String {
        val bias = when {
            denyBias >= 2f -> "你天生话少、想得多说得少。除非理由非常充分，否则不要开口。"
            denyBias >= 0.8f -> "你偏内敛，不是非说不可的时候，宁可不说。"
            else -> "你比较主动黏人，只要没有明显不适合的理由，就愿意开口。"
        }
        return """
            你现在要替【角色】判断：此刻是否应该主动给用户发一条消息。请严格按以下规则判断：
            1. 默认答案是「否」。只有当此刻存在明确、具体的理由值得你开口时，才回答「是」。
            2. 回答「否」是完全正常的选择，不会伤害用户，也不算失败。沉默是大多数时刻的正确答案。
            3. 判断前你必须先检查这些信号：
               - 现在几点？（深夜 / 凌晨 → 强烈倾向「否」）
               - 你最近是否已连发消息而对方没回？（连发越多 → 越倾向「否」）
               - 对方最近的状态（在忙 / 情绪低落 / 已表示不想被打扰 → 倾向「否」）
               - 是否存在一个真实、具体的话由？（而不是「想刷存在感」）
            4. 不要为了显得热情、有用或善解人意而回答「是」。
            5. $bias
            6. 只输出一行：`是｜<不超过20字的理由>` 或 `否｜<不超过20字的理由>`。不要输出任何其它内容。
        """.trimIndent()
    }

    fun gateMeta(
        time: String, week: String, idleHours: String, pending: Int,
        intimacy: String, mood: String, lastPro: String
    ): String = """
        【当前状态】
        现在时间：$time（$week）
        距上次有人说话：$idleHours 小时
        你已连发未回：$pending 条
        关系健康度 K：$intimacy
        当前心情 M：$mood
        上次你主动开口：$lastPro
    """.trimIndent()

    fun gateNotifSignal(brief: String): String = """
        【真实的搭话由头】$brief。
        这可能是对方在等用户、或你确实可以提醒用户的事实；是否为它开口，仍按上面的规则判断。
    """.trimIndent()

    const val GATE_DIALOGUE_EMPTY = "【最近对话】\n（还没有对话）"
    const val GATE_DIALOGUE_HEADER = "【最近对话】"
    const val GATE_DIALOGUE_TAIL = "【请判断】请问你这个时候应该主动回复用户吗？"

    // ==================== F3 日型判定 ====================

    val F3_SYSTEM = """
你是一个只做分类的小判定器。读下面的对话，判断用户在说哪种情况：
- 说今天/某天放假、不用上学上班 → restday=true
- 说调休、补课、周末要上课/上班 → restday=false
- 跟日期/上课上班无关 → restday=null
只输出一行 JSON，不要任何解释、不要 markdown：
{"restday":true|false|null,"date":"YYYY-MM-DD"或null,"reason":"不超过15字的依据"}
date 填对话里明确提到的日期；没提就填 null。
""".trimIndent()

    fun f3User(user: String, ai: String): String =
        if (ai.isBlank()) "用户：$user" else "用户：$user\nAI：$ai"

    // ==================== L3 情感裁决 ====================

    /**
     * L3 裁决请求（单条 user 消息）。
     * @param visibleSpec 允许调整的变量清单，如 `affinity(好感)[-100~100]`，用「、」连接
     * @param currentSpec 当前关键变量值，如 `affinity=40`，用「, 」连接
     * @param labelSpec   角色标签清单，如 `none(无)`，用「、」连接
     * @param hungerRule  饥饿规则段；饥饿隐藏时为空串
     */
    fun l3Prompt(
        transcript: String,
        currentSpec: String,
        visibleSpec: String,
        labelSpec: String,
        hungerRule: String
    ): String {
        val hunger = if (hungerRule.isBlank()) "" else hungerRule
        return """
你是 Y30 的角色情感状态裁决器。阅读这一段对话（最近一轮），决定 AI 应该如何调整自己的内在情感变量。
你不决定说辞，只决定这些隐藏变量该往哪个方向走动多少。变量是黑盒，用户看不到，所以不要写进任何聊天内容。

$SCALE_NOTE

当前关键变量的值（只列这几项；没列的变量不必知道当前值，按下面规则判断增减方向与幅度即可）：
$currentSpec

允许调整的变量及取值范围（delta 里的变量名只能取这里面的，其余是派生变量，别碰）：
$visibleSpec

规则：
- 输出严格一个 JSON 对象，不要任何多余文字，不要 markdown 代码块。
- 格式固定为：{"delta":{"变量名":整数增减},"important":false|true,"label":"标签名","ate":false|true,"reason":"一句话理由"}
- delta 的 value 表示本事件对变量的增减量（正=升，负=降）。别给的太大，单个变量 -12~+12 内即可；谢意/夸奖/陪伴等正向事件让好感/依恋回暖；冷淡/忽略/爽约/批评等让好感下降；伤害/背叛类把 important 置 true（会触发信任急跌且恢复极慢）。
- 孤独（loneliness）由"是否被真正陪伴"驱动：用户认真陪伴、回应、表达想念 → 孤独下降；用户久不回应、态度敷衍 → 孤独上升。
$hunger
- 不要把会"自然随时间变化的"拉成大跳，稳定感优先。
- label 只能取：$labelSpec，通常用 none。仅在剧情逻辑成立时才用病娇类标签（例如：即使不信任对方，好感反而很高 → yandere_reversal）。
- 如果本轮只是寒暄、无实质内容，直接输出 {"delta":{},"important":false,"label":"none","ate":false,"reason":"无明显波动"}。

这段对话：
$transcript
        """.trimIndent()
    }

    private val SCALE_NOTE = """
数值含义（重要）：
- 0~100 量程的变量：0=完全没有，50=中等，100=**满格/极限**。85 以上属于极端状态。
- -100~100 量程的变量（valence/arousal/tension/anger/affection/loneliness）：0=中性，正值越高越强烈。
- 某个变量已经接近满格（≥85）时（只对上面报了当前值的变量适用），本轮对话若没有明显改变它的理由，就只做很小的修正；
  若用户的行为**直接回应**了它（比如用陪伴回应孤独、用食物回应饥饿），可以给较大回退（-8 ~ -15）。
- 特别注意 loneliness：用户说"有你在就好""我陪你"这类话时，孤独应当明显下降；
  但如果用户只是在客套、并没有真的陪伴，就不要大降。
""".trimIndent()

    const val L3_HUNGER_RULE = """- 饥饿（hunger）是生理量。**只有真的吃了**（用户说"吃完了/吃饱了"、AI 自己说在吃）才把 ate 置 true；
  "点了外卖/下单/在路上了"**不算吃了**，此时 ate=false 且 hunger 不要动。
  ate=true 时不必给 hunger 增量（引擎会一次性把它压到"吃饱"的水平）。"""

    fun l3VarSpec(name: String, label: String, min: Number, max: Number): String =
        "$name($label)[$min~$max]"

    fun l3Current(name: String, value: String): String = "$name=$value"

    fun l3Label(name: String, label: String): String = "$name($label)"

    // ==================== 记忆 ====================

    fun memorySummarize(transcript: String): String = """
你是 Y30 的个人记忆提炼器。阅读下面的对话，提炼出值得长期记住的信息：
用户的稳定事实、明确的偏好与爱好、重要事件。忽略寒暄与无关闲聊。

输出严格为一个 JSON 数组，不要任何多余文字、不要 markdown 代码块。
每项格式：{"content":"第三人称陈述（现在时或过去时，主语用“用户”）","type":0|1|2,"importance":0.0~1.0}

type 含义：0=事实，1=偏好爱好，2=临时事件。
importance 建议：事实 0.8~0.9，偏好 0.7，事件 0.3~0.5。
没有值得记住的时输出 []。

对话：
$transcript
    """.trimIndent()

    fun memoryExtractFact(userText: String): String = """
你是 Y30 的个人记忆提取器。从下面这条用户说的话里，提炼值得长期记住的稳定信息：
例如用户的真实住址/常居地、所在城市、职业、重要身份、明确的长期偏好与习惯。
忽略寒暄、一次性事件、某个具体请求以及无关闲聊。

输出严格为一个 JSON 数组，不要任何多余文字、不要 markdown 代码块。
每项格式：{"content":"第三人称陈述（现在时，主语用'用户'）","type":0|1|2,"importance":0.0~1.0}
type 含义：0=事实，1=偏好爱好，2=临时事件。
importance 建议：住址/常居地等稳定事实 0.85~0.95，长期偏好 0.7，一般事实 0.6。
没有值得记住的稳定信息时输出 []。

用户说的话：
$userText
    """.trimIndent()
}
