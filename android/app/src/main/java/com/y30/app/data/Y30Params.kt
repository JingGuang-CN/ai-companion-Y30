package com.y30.app.data

import android.content.Context

/**
 * 全局「参数调整」仓库。
 *
 * 背景：原先散落在各处的“能力上限 / 超时 / 节奏”常数都是写死在代码里的，用户改不了。
 * 这里把它们集中成一张参数表（[all]），由「设置 → 参数调整」页读写。
 *
 * 约定：
 * - 每个参数的**默认值 = 改造前的硬编码值**，用户没动过时行为与改造前完全一致；
 * - 读取一律经过 [min]..[max] 收敛，越界值不会写坏运行逻辑；
 * - 使用点每次用前读取，改完立即生效、无需重启；
 * - [hint] 是给用户看的通俗说明：调大 / 调小分别会发生什么、这个数绑定了什么。
 */
object Y30Params {

    private const val PREFS = "y30_params"

    enum class Kind { INT, FLOAT, BOOL }

    /** 一个可调参数的定义。key 是持久化键，也是跨页面识别的唯一标识。 */
    data class ParamSpec(
        val key: String,
        val group: String,
        val title: String,
        val hint: String,
        val kind: Kind,
        val def: Float,
        val min: Float,
        val max: Float,
        val unit: String = ""
    )

    // ==================== 参数表（唯一事实来源：读取与 UI 都以此为准）====================

    // —— 模型对话 ——
    val TOOL_ROUNDS = ParamSpec(
        key = "tool_rounds", group = "模型对话", kind = Kind.INT,
        title = "工具调用最多轮次", def = 6f, min = 1f, max = 30f, unit = "轮",
        hint = "AI 每完成一次「调用工具 → 看结果 → 再决定下一步」算一轮。调大：能连续做更多步，长任务更容易做完，但更慢、更费 token；调小：很快就收手，复杂任务会中途停下并提示已达上限。"
    )
    val MODEL_MAX_TOKENS = ParamSpec(
        key = "model_max_tokens", group = "模型对话", kind = Kind.INT,
        title = "单轮最多输出", def = 0f, min = 0f, max = 32000f, unit = "token",
        hint = "限制 AI 单条回复的长度上限，单位是服务端计量的 token（不同模型折算成汉字的数量不一样），0 = 不限制、交给服务端决定。调大：单条回复能写更长；调小：回复写一半就会被截断。"
    )
    val TEMPERATURE = ParamSpec(
        key = "temperature", group = "模型对话", kind = Kind.FLOAT,
        title = "回复随机度（temperature）", def = 0.7f, min = 0f, max = 2f,
        hint = "越小越保守稳定（接近 0 时几乎总选最可能的说法），越大越发散、有创意，也越容易跑题或乱编。日常聊天 / 角色扮演建议 0.6–0.9。"
    )
    val HISTORY_MESSAGES = ParamSpec(
        key = "history_messages", group = "模型对话", kind = Kind.INT,
        title = "每轮携带历史条数", def = 20f, min = 2f, max = 100f, unit = "条",
        hint = "每次提问时最多把最近多少条对话一起发给模型（实际还会被下面的「上下文预算」再卡一道）。" +
            "窗口超限时一次性丢掉最旧的一整块、而不是每轮丢一条 —— 请求前缀能保持不动，服务端缓存可逐轮命中。" +
            "调大：记得更久、上下文更连贯，但更慢更贵；调小：更省，但 AI 容易忘了刚说过的话。"
    )
    val CONTEXT_BUDGET_TOKENS = ParamSpec(
        key = "context_budget_tokens", group = "模型对话", kind = Kind.INT,
        title = "上下文预算（估算 token）", def = 16000f, min = 2000f, max = 64000f, unit = "token",
        hint = "主循环每轮最多带多少历史内容（按字数粗估：中文约 1 字 1 token、英文约 3 字符 1 token，不是账单口径）。" +
            "它和「每轮携带历史条数」一起管窗口，哪个先到按哪个截。" +
            "调大：记得更久但单轮更贵、缓存命中率也更难保住；调小：更省但更早忘事。"
    )
    /**
     * 思考强度（DeepSeek V3.2 / R1 系列的 `thinking` 参数）。
     *
     * 取值与各家的接口对齐：
     *   -1 = 关闭思考（最快、最省，但不擅长推理）
     *    0 = 模型默认（服务端决定）
     *    1 = 标准思考
     *    2 = 深度思考（最慢、最贵，适合复杂问题）
     * 不支持该参数的模型/中转会忽略它或报 400，此时把这一项调回「关闭」即可。
     */
    val THINKING_LEVEL = ParamSpec(
        key = "thinking_level", group = "模型对话", kind = Kind.INT,
        title = "模型思考强度", def = 0f, min = -1f, max = 2f,
        hint = "-1=关闭思考（最快，适合日常闲聊）；0=模型默认；1=标准思考；2=深度思考（最慢最费，适合推理题）。" +
            "思考过程会收进每条 AI 回复的「思考框」里，可展开查看。注意：部分中转/模型不支持这个参数，" +
            "若开关后报错，调回 0 或 -1 即可。"
    )
    val STREAM_MODE = ParamSpec(
        key = "stream_mode", group = "模型对话", kind = Kind.BOOL,
        title = "流式接收回复", def = 1f, min = 0f, max = 1f,
        hint = "开启后 AI 的回复是「边生成边传回来」的：只要数据还在源源不断到达，就证明 AI 还活着，永远不会因为「总耗时长」被判超时——这是判断 AI 存活的关键。关闭则退化成「等整段回复一次性返回」，此时 AI 思考多久就等于静默多久，容易被误判成超时。个别中转不支持流式时会自动回退到非流式。"
    )
    val STREAM_USAGE = ParamSpec(
        key = "stream_usage", group = "模型对话", kind = Kind.BOOL,
        title = "流式请求携带用量统计", def = 1f, min = 0f, max = 1f,
        hint = "开启后流式请求会附带 stream_options.include_usage=true，服务端在最后一个数据块返回本次的 token 用量（上下文大小 / 缓存命中 / 输出量），「Token 仪表盘」靠它记账。DeepSeek 官方接口与多数 OpenAI 兼容服务都支持；个别中转不认识这个字段会报错，此时关掉即可（仪表盘随之没有新数据，不影响聊天）。"
    )
    val HTTP_READ_TIMEOUT_SEC = ParamSpec(
        key = "http_read_timeout_sec", group = "模型对话", kind = Kind.INT,
        title = "单轮静默上限（超时判定）", def = 90f, min = 5f, max = 600f, unit = "秒",
        hint = "注意：这是「每一轮」单独计时，不是所有轮次累加的总时间——每向 AI 发一次请求就重新计时，做多少轮都不会累计。判定依据是「AI 还活不活」：只要还在收到数据（含思考过程）就不算超时；只有连续这么多秒一个字节都没有，才判定「AI 未响应」。开思考模式的模型可能思考很久，可调大。"
    )
    val HTTP_CONNECT_TIMEOUT_SEC = ParamSpec(
        key = "http_connect_timeout_sec", group = "模型对话", kind = Kind.INT,
        title = "连接等待超时", def = 15f, min = 1f, max = 60f, unit = "秒",
        hint = "只作用于「连上服务器」这一步（还没开始传输内容）。网络差或走代理时调大能少些「连不上」；调小则更快报错。它不参与 AI 思考时间的判定。"
    )

    // —— 工具执行 ——
    val TOOL_OUTPUT_CHARS = ParamSpec(
        key = "tool_output_chars", group = "工具执行", kind = Kind.INT,
        title = "单次工具输出上限", def = 8000f, min = 200f, max = 50000f, unit = "字",
        hint = "一次工具（命令 / 读屏 / 读数据）的结果最多回填给 AI 多少字，超出部分被丢弃。调大：AI 能看到更完整的输出（比如很长的日志、目录）；调小：省 token，但 AI 可能看不到关键内容。"
    )
    val CMD_TIMEOUT_SEC = ParamSpec(
        key = "cmd_timeout_sec", group = "工具执行", kind = Kind.INT,
        title = "单条命令执行超时（终端侧）", def = 15f, min = 1f, max = 300f, unit = "秒",
        hint = "只管「终端命令本身」跑多久，与 AI 是否响应无关（终端响应一般是秒级、小指令毫秒级，只有大而难的任务才需要多给十秒）。调大：能跑完耗时的命令（下载、扫描）；调小：长命令会被中途掐断并提示「命令超时」。"
    )

    // —— 数据与读屏 ——
    val DATA_LIMIT = ParamSpec(
        key = "data_limit", group = "数据与读屏", kind = Kind.INT,
        title = "数据工具返回条数", def = 30f, min = 1f, max = 200f, unit = "条",
        hint = "读取通讯录 / 短信 / 通话记录 / 日程时，一次最多给 AI 多少条。调大：信息更全；调小：更省 token，但 AI 只知道最近几条。"
    )
    val DATA_ITEM_CHARS = ParamSpec(
        key = "data_item_chars", group = "数据与读屏", kind = Kind.INT,
        title = "每条数据截断字数", def = 120f, min = 20f, max = 2000f, unit = "字",
        hint = "每条数据（例如一条短信正文）最多保留多少字，超出部分截掉。调大：能读到完整长短信；调小：只看到开头。"
    )
    val SCREEN_MAX_NODES = ParamSpec(
        key = "screen_max_nodes", group = "数据与读屏", kind = Kind.INT,
        title = "读屏最多节点数", def = 140f, min = 20f, max = 2000f, unit = "个",
        hint = "读屏时最多抓取多少个带文字的控件。调大：长列表 / 复杂页面的信息更全；调小：更快，但可能漏掉下方内容。"
    )
    val SCREEN_MAX_DEPTH = ParamSpec(
        key = "screen_max_depth", group = "数据与读屏", kind = Kind.INT,
        title = "读屏最大层级", def = 10f, min = 1f, max = 50f, unit = "层",
        hint = "读屏向下遍历控件树的最大层数。调大：能读到更深的嵌套内容；调小：省时间，但深层控件读不到。"
    )
    // —— 应用与文件操作 ——
    val FILE_READ_CHARS = ParamSpec(
        key = "file_read_chars", group = "工具执行", kind = Kind.INT,
        title = "读文件最大字数", def = 20000f, min = 1000f, max = 200000f, unit = "字",
        hint = "AI 读取文件时一次最多返回多少字，超出部分截断。调大：能一次读完长文件（更费 token）；调小：更省，但只能看到开头。"
    )
    val APP_WAIT_SEC = ParamSpec(
        key = "app_wait_sec", group = "工具执行", kind = Kind.INT,
        title = "等待应用到前台秒数", def = 8f, min = 1f, max = 60f, unit = "秒",
        hint = "调用启动应用 / 等待应用到前台时，最多等多久确认目标应用真的出现在屏幕上。调大：慢设备/冷启动更稳；调小：反馈更快，但可能误报「没打开」。"
    )

    // —— 语音输入（本地语音转文字）——
    val STT_SILENCE_SEC = ParamSpec(
        key = "stt_silence_sec", group = "语音输入", kind = Kind.FLOAT,
        title = "说完停顿多久自动结束", def = 2.4f, min = 0.4f, max = 8f, unit = "秒",
        hint = "语音识别时，你停下来不说话超过这么多秒，就当作「这句说完了」自动结束并出字。" +
            "调小：说完立刻结束、来得快，但你中途想词儿的停顿可能被当成说完了，句子被截成两半；" +
            "调大：愿意耐心等你，但每次说完都要多等一会儿才结束。日常 2~3 秒最合适。"
    )
    val STT_MAX_SEC = ParamSpec(
        key = "stt_max_sec", group = "语音输入", kind = Kind.INT,
        title = "单次录音上限", def = 60f, min = 5f, max = 300f, unit = "秒",
        hint = "点一次麦克风最多录多久，到点自动结束并出字（防止忘了关一直录）。" +
            "调大：可以一口气说完很长的段落；调小：每次只能说短句，话说长了会被截断。"
    )

    // —— 打电话（实时语音通话）——
    val PHONE_BARGE_ENABLED = ParamSpec(
        key = "phone_barge_enabled", group = "打电话", kind = Kind.BOOL,
        title = "允许打断 AI 说话", def = 1f, min = 0f, max = 1f,
        hint = "开启后，AI 正在说话时你也可以直接开口，它会立刻停下来听你说（像真人打电话那样可以抢话）。" +
            "关闭后，AI 说话期间麦克风不参与打断判定，必须等它说完你才能说 —— 更不容易被环境噪音误打断，但插话要等。"
    )
    val PHONE_BARGE_MIN_CHARS = ParamSpec(
        key = "phone_barge_min_chars", group = "打电话", kind = Kind.INT,
        title = "打断门槛：识别出几个字算插话", def = 2f, min = 1f, max = 10f, unit = "字",
        hint = "AI 说话时，必须在麦克风里认出这么多个字，才判定为「你在插话」并掐断 AI 的语音。" +
            "调小（如 1）：抢话更灵敏、几乎你一开口就断，但手机外放时 AI 自己的声音可能被误认成你在说话，导致它自己打断自己；" +
            "调大：更稳，不容易误打断，但你要多说几个字它才停下来。外放（免提）建议 3~5 字，戴耳机 1~2 字即可。"
    )
    val PHONE_SPEAKER_DEFAULT = ParamSpec(
        key = "phone_speaker_default", group = "打电话", kind = Kind.BOOL,
        title = "通话默认开免提", def = 0f, min = 0f, max = 1f,
        hint = "每次开始通话时是否默认从外放（免提）出声。关闭则默认走听筒（贴耳听，声音更清楚、也最不容易让 AI 的声音被麦克风收进去）。" +
            "通话界面里随时可以手动切换，这个开关只决定「一开始用哪个」。"
    )

    val PHONE_REPLY_MAX_CHARS = ParamSpec(
        key = "phone_reply_max_chars", group = "打电话", kind = Kind.INT,
        title = "通话每轮最多说几个字", def = 20f, min = 10f, max = 100f, unit = "字",
        hint = "要求 AI 在电话里每轮回复不超过这么多字（会写进它的行为要求里）。" +
            "调小（如 15）：说得更少更短，你更快听到它开口，一来一回更像真人打电话，但一次聊不了太多信息；" +
            "调大（如 60）：一次能说清更多事，但你得起码等它把第一句写完、也更久才轮到你说话。" +
            "注意：这只是「要求」，模型偶尔会多说几个字，不会硬切（硬切会把话截断，听起来更糟）。"
    )
    val PHONE_LOCAL_TTS_FIRST = ParamSpec(
        key = "phone_local_tts_first", group = "打电话", kind = Kind.BOOL,
        title = "通话优先用手机本地语音引擎", def = 1f, min = 0f, max = 1f,
        hint = "开启（默认）：通话时用手机本地的神经语音合成，**出声快**（不联网、不用等服务器），音色一般。" +
            "关闭：跟随你在语音朗读设置里配的 Kuki 音色 —— 音色好，但每句话都要先发到服务器再取回来，" +
            "在电话里会明显慢一拍（尤其长句）。也就是说：想「像打电话」就开着，想「音色好听」就关掉。"
    )
    val PHONE_DISABLE_THINKING = ParamSpec(
        key = "phone_disable_thinking", group = "打电话", kind = Kind.BOOL,
        title = "通话时关掉模型思考", def = 1f, min = 0f, max = 1f,
        hint = "开启（默认）：通话请求里明确告诉模型「不要先思考，直接回答」" +
            "（DeepSeek 的 Chat Completions 接口用 thinking=disabled 关闭思考模式）。" +
            "这样它省掉先说前想 3~5 秒的那段，你更快听到它开口 —— 代价是回答更浅、不擅长推理和算数。" +
            "关闭：保持模型默认（会先思考再回答），回答更有条理，但每轮都可能多等好几秒。" +
            "补充：开着思考模式时，接口会忽略随机度（temperature）参数；关掉思考后随机度才真正生效。" +
            "注意：这是 DeepSeek 自己的字段，换用别家中转/模型时如果报错，把它关掉即可。"
    )

    // —— 心跳节奏 ——
    val HB_TICK_SEC = ParamSpec(
        key = "hb_tick_sec", group = "心跳节奏", kind = Kind.INT,
        title = "心跳检测间隔", def = 8f, min = 2f, max = 60f, unit = "秒",
        hint = "后台多久检查一次「该不该主动找你」。调小：时机更准，但后台更活跃、略耗电；调大：省电，但可能晚几分钟才开口。"
    )
    val HB_PEAK_HOURS = ParamSpec(
        key = "hb_peak_hours", group = "心跳节奏", kind = Kind.FLOAT,
        title = "最想开口的等待时长（峰值）", def = 3f, min = 0.5f, max = 24f, unit = "小时",
        hint = "AI 从「刚聊完」到「最想主动找你」大概要等多久。它决定这条「想说话的曲线」什么时候冲到最高点。" +
            "调小：刚安静一会儿就想开口，节奏更黏、更主动；调大：更能沉住气，往往隔大半天才来一句。" +
            "注意：不是到点必响 —— 峰值只是概率最高处，是否真开口还要过「模型门」判断。"
    )
    val HB_FREQ_MAX = ParamSpec(
        key = "hb_freq_max", group = "心跳节奏", kind = Kind.FLOAT,
        title = "每天最多几句（关系最好时）", def = 50f, min = 1f, max = 60f, unit = "句/天",
        hint = "关系最好的时候，AI 每天主动说话的**上限**（按自然日结算，到晚上清零重算）。" +
            "这是硬上限：一天说过这么多句就不再主动开口。设 50 = 平均每半小时一句（夜间会被时段权重压低）。"
    )
    val HB_FREQ_MIN = ParamSpec(
        key = "hb_freq_min", group = "心跳节奏", kind = Kind.FLOAT,
        title = "每天至少几句（关系最冷时）", def = 5f, min = 1f, max = 60f, unit = "句/天",
        hint = "关系最冷淡时，AI 每天仍然会主动说几句 —— **不会因为关系变差就彻底不说话**。" +
            "关系 K 只决定「落在下限和上限之间的哪一档」；繁忙时段削减的是分配时段，不会把这个下限改小。"
    )
    val HB_K_STRENGTH = ParamSpec(
        key = "hb_k_strength", group = "心跳节奏", kind = Kind.FLOAT,
        title = "关系影响强度", def = 1f, min = 0.2f, max = 3f,
        hint = "关系健康度 K 决定落在「最少几句 ~ 最多几句」区间里的哪个位置。调大：关系稍远就明显偏低；" +
            "调小：关系好坏对句数的差别不明显。注意：无论如何都不会突破上面两个上下限。"
    )
    val HB_RETIRE = ParamSpec(
        key = "hb_retire", group = "心跳节奏", kind = Kind.FLOAT,
        title = "退让强度", def = 1f, min = 0f, max = 3f,
        hint = "AI 连发几条没被回之后，收敛得多快（像真人「发了没人理，就不好意思再发」）。" +
            "调大：更容易知趣收手、更玻璃心；调小：更执着、更能自说自话。0 = 完全不退让。"
    )
    val HB_NIGHT = ParamSpec(
        key = "hb_night", group = "心跳节奏", kind = Kind.FLOAT,
        title = "夜间抑制", def = 2f, min = 0f, max = 5f,
        hint = "深夜到凌晨这段压低开口意愿的强度。调大：夜里更安静、几乎不来消息（更礼貌）；" +
            "调小：深夜也可能来消息（更像失眠的真人）。0 = 昼夜完全一样。"
    )
    val HB_REOPEN = ParamSpec(
        key = "hb_reopen", group = "心跳节奏", kind = Kind.FLOAT,
        title = "跨天重开倾向", def = 1f, min = 0f, max = 3f,
        hint = "久不联系之后，还会不会突然「死灰复燃」地发一条（就像隔几天/几个月又想起对方）。" +
            "调大：尾巴更厚，隔很久也可能来一句；调小：久了就慢慢淡忘，基本不再主动。" +
            "它决定曲线尾巴的高低——设成 0 就是「久不聊就彻底沉寂」。"
    )
    val HB_DENY_BIAS = ParamSpec(
        key = "hb_deny_bias", group = "心跳节奏", kind = Kind.FLOAT,
        title = "答否倾向（压谄媚）", def = 1f, min = 0f, max = 3f,
        hint = "「模型门」在决定要不要开口时，偏向「不说」的程度。大模型天生爱顺从、爱帮你把事办了，" +
            "问它「该不该发」很容易一律答「是」，那样这道门就形同虚设。调大：更多时候它自己决定闭嘴（更克制、更像真人）；" +
            "调小：更主动、几乎拦不住。"
    )
    val HB_MSG_MAX_CHARS = ParamSpec(
        key = "hb_msg_max_chars", group = "心跳节奏", kind = Kind.INT,
        title = "主动消息最长字数", def = 50f, min = 10f, max = 200f, unit = "字",
        hint = "AI 主动找你时那条消息最多写多少字。调小：更像随手一句（推荐）；调大：能说更完整的事，但也更不像真人发的短消息。"
    )

    // —— 情感时钟（2026-11-13 用户决策：生理变量只随时间变化）——
    val CHAR_RISE_HOUR = ParamSpec(
        key = "char_rise_hour", group = "情感时钟", kind = Kind.FLOAT,
        title = "开始上升的时刻", def = 5.5f, min = 0f, max = 23f, unit = "时",
        hint = "默认 5.5 = 上午 5:30。从这个时刻起，精力等「白天高」的变量在过渡时长内升到最高点；" +
            "困意反向，此时开始降到最低点。用小数表示分钟，例如 6.25 = 6:15。"
    )
    val CHAR_FALL_HOUR = ParamSpec(
        key = "char_fall_hour", group = "情感时钟", kind = Kind.FLOAT,
        title = "开始回落的时刻", def = 21.5f, min = 0f, max = 23.9f, unit = "时",
        hint = "默认 21.5 = 晚上 9:30。从这个时刻起，精力等变量在过渡时长内降到最低点；困意反向升到最高点。" +
            "若你原本指的是上午 9:30，把这里改成 9.5 即可。两个锚点之间的时段保持端点值不变。"
    )
    val CHAR_RAMP_MINUTES = ParamSpec(
        key = "char_ramp_minutes", group = "情感时钟", kind = Kind.INT,
        title = "过渡时长（到最低/最高点）", def = 30f, min = 1f, max = 180f, unit = "分钟",
        hint = "从锚点时刻开始，用多少分钟线性走到最低/最高点。默认 30 分钟。调小几乎瞬间切换；调大过渡更平滑。"
    )
    val CHAR_REGRESS_HOURS = ParamSpec(
        key = "char_regress_hours", group = "情感时钟", kind = Kind.FLOAT,
        title = "情绪回归时间常数", def = 12f, min = 1f, max = 72f, unit = "小时",
        hint = "关系/情绪变量向各自基准缓慢回归的快慢，防止长期顶在 0 或 100。调小：情绪平复更快、关系也更容易回到基准；" +
            "调大：状态更持久。关系类变量按这个值的 3 倍计算，保留长期相处的变化。"
    )
    val CHAR_SLEEP_HOUR = ParamSpec(
        key = "char_sleep_hour", group = "情感时钟", kind = Kind.FLOAT,
        title = "入睡时刻", def = 23f, min = 0f, max = 23.9f, unit = "时",
        hint = "默认 23 = 晚上 11 点。从这个时刻起她真的「睡了」：精力压到最低、困意拉满，心跳不再主动开口；" +
            "此时你发消息，等于把她叫醒，她会回得很短、含糊、带睡意。和上面的「开始回落的时刻」是两件事——" +
            "回落只是精力变低，入睡才是停止主动。与入睡时刻相同则视为不睡。"
    )
    val CHAR_WAKE_HOUR = ParamSpec(
        key = "char_wake_hour", group = "情感时钟", kind = Kind.FLOAT,
        title = "醒来时刻", def = 7f, min = 0f, max = 23.9f, unit = "时",
        hint = "默认 7 = 早上 7 点。醒来后有约 45 分钟的过渡：精力和困意从睡眠值慢慢走到白天值，" +
            "不会一睁眼就精神满格。允许跨零点，例如 23.5 入睡、7 醒来。"
    )

    /** 全部参数（顺序即 UI 展示顺序）。 */
    val all: List<ParamSpec> = listOf(
        TOOL_ROUNDS, MODEL_MAX_TOKENS, TEMPERATURE, HISTORY_MESSAGES, CONTEXT_BUDGET_TOKENS, STREAM_MODE, STREAM_USAGE, THINKING_LEVEL,
        HTTP_CONNECT_TIMEOUT_SEC, HTTP_READ_TIMEOUT_SEC,
        TOOL_OUTPUT_CHARS, CMD_TIMEOUT_SEC,
        DATA_LIMIT, DATA_ITEM_CHARS, SCREEN_MAX_NODES, SCREEN_MAX_DEPTH,
        STT_SILENCE_SEC, STT_MAX_SEC,
        PHONE_BARGE_ENABLED, PHONE_BARGE_MIN_CHARS, PHONE_SPEAKER_DEFAULT,
        PHONE_REPLY_MAX_CHARS, PHONE_LOCAL_TTS_FIRST, PHONE_DISABLE_THINKING,
        HB_TICK_SEC, HB_PEAK_HOURS, HB_FREQ_MIN, HB_FREQ_MAX, HB_K_STRENGTH, HB_RETIRE,
        HB_NIGHT, HB_REOPEN, HB_DENY_BIAS, HB_MSG_MAX_CHARS,
        CHAR_RISE_HOUR, CHAR_FALL_HOUR, CHAR_RAMP_MINUTES, CHAR_REGRESS_HOURS,
        CHAR_SLEEP_HOUR, CHAR_WAKE_HOUR
    )

    /** 分组名列表（用于 UI 分卡片）。 */
    val groups: List<String> = all.map { it.group }.distinct()

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    /**
     * 读整数参数（越界一律收敛到合法区间，坏值不会影响运行）。
     *
     * 读序（v2 起四层，越靠前优先级越高）：
     * 1. 本对话档案 `cfg["params.<key>"]` —— 新建对话那一刻整份快照写入，此后完全独立；
     * 2. v1 覆盖层 `param:<key>` —— 老档案与「设置页单点保存」仍在用，保留兼容；
     * 3. 全局 SP（`y30_params`）；
     * 4. [ParamSpec.def]。
     *
     * 改这里而不是改三十几个调用点，是因为所有参数读取本来就收敛在本 object 内。
     */
    fun int(c: Context, spec: ParamSpec): Int = intFor(c, ConversationPrefs.currentId(c), spec)

    fun intFor(c: Context, cid: String, spec: ParamSpec): Int {
        val ov = ProfileV2.paramOverride(c, cid, spec.key)?.toIntOrNull()
            ?: ProfileOverrides.rawFor(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key)?.toIntOrNull()
        val base = ov ?: prefs(c).getInt(spec.key, spec.def.toInt())
        return base.coerceIn(spec.min.toInt(), spec.max.toInt())
    }

    /** 读浮点参数（读序同 [intFor]）。 */
    fun float(c: Context, spec: ParamSpec): Float = floatFor(c, ConversationPrefs.currentId(c), spec)

    fun floatFor(c: Context, cid: String, spec: ParamSpec): Float {
        val ov = ProfileV2.paramOverride(c, cid, spec.key)?.toFloatOrNull()
            ?: ProfileOverrides.rawFor(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key)?.toFloatOrNull()
        val base = ov ?: prefs(c).getFloat(spec.key, spec.def)
        return base.coerceIn(spec.min, spec.max)
    }

    /** 读开关参数（0/1 → false/true）。 */
    fun bool(c: Context, spec: ParamSpec): Boolean = boolFor(c, ConversationPrefs.currentId(c), spec)

    fun boolFor(c: Context, cid: String, spec: ParamSpec): Boolean {
        val ov = ProfileV2.paramOverride(c, cid, spec.key)
            ?: ProfileOverrides.rawFor(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key)
        return ov?.let { it == "1" || it.equals("true", true) }
            ?: prefs(c).getBoolean(spec.key, spec.def >= 0.5f)
    }

    /** 读参数（统一成 Float，便于 UI 展示；开关为 0/1）。 */
    fun value(c: Context, spec: ParamSpec): Float = valueFor(c, ConversationPrefs.currentId(c), spec)

    fun valueFor(c: Context, cid: String, spec: ParamSpec): Float = when (spec.kind) {
        Kind.INT -> intFor(c, cid, spec).toFloat()
        Kind.BOOL -> if (boolFor(c, cid, spec)) 1f else 0f
        else -> floatFor(c, cid, spec)
    }

    /**
     * 写参数（自动收敛到合法区间）。
     *
     * 落点规则（v2）：
     * - 本对话已是**完整档案**（[ProfileV2.isComplete]）→ 写本对话 `params.<key>`，
     *   从此这个滑块只影响这个对话。这是「每个对话都要记录用户调整的参数」的落地点；
     * - 否则沿用 v1：有覆盖写覆盖，没覆盖写全局 —— 保证升级后行为不变。
     */
    fun set(c: Context, spec: ParamSpec, v: Float) = setFor(c, ConversationPrefs.currentId(c), spec, v)

    fun setFor(c: Context, cid: String, spec: ParamSpec, v: Float) {
        val clamped = v.coerceIn(spec.min, spec.max)
        if (ProfileV2.isComplete(c, cid)) {
            ProfileV2.put(c, cid, ProfileV2.paramPath(spec.key), encode(spec, clamped))
            return
        }
        if (ProfileOverrides.rawFor(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key) != null) {
            ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key, encode(spec, clamped))
            return
        }
        val e = prefs(c).edit()
        when (spec.kind) {
            Kind.INT -> e.putInt(spec.key, clamped.toInt())
            Kind.FLOAT -> e.putFloat(spec.key, clamped)
            Kind.BOOL -> e.putBoolean(spec.key, clamped >= 0.5f)
        }
        e.apply()
    }

    /** 恢复默认：完整档案清本对话的 `params.<key>`；否则沿用 v1「有覆盖清覆盖，没覆盖删全局键」。 */
    fun reset(c: Context, spec: ParamSpec) {
        val cid = ConversationPrefs.currentId(c)
        if (ProfileV2.isComplete(c, cid) && ProfileV2.paramOverride(c, cid, spec.key) != null) {
            ProfileV2.remove(c, cid, ProfileV2.paramPath(spec.key))
            return
        }
        if (ProfileOverrides.rawFor(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key) != null) {
            ProfileOverrides.clear(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key)
        } else {
            prefs(c).edit().remove(spec.key).apply()
        }
    }

    /** 参数值的显示文本（整数不带小数，浮点保留两位，开关显示「开 / 关」）。 */
    fun text(v: Float, spec: ParamSpec): String = when (spec.kind) {
        Kind.FLOAT -> "%.2f".format(v)
        Kind.BOOL -> if (v >= 0.5f) "开" else "关"
        else -> v.toInt().toString()
    }

    // ==================== 整份快照（对话档案 v2 用）====================

    /**
     * **全局层**快照：只读 `y30_params` 与本表默认值，**不叠任何按对话覆盖**。
     *
     * 用途：给新建对话写初始参数。必须走全局层——新对话创建的那一刻 `current_id` 可能还停在
     * 上一个对话，若按「当前生效值」抄，新对话就会莫名继承别人的覆盖，正是 v2 要消灭的漂移。
     */
    fun snapshotGlobal(c: Context): Map<String, String> {
        val p = prefs(c)
        return all.associate { spec ->
            val raw = when (spec.kind) {
                Kind.INT -> p.getInt(spec.key, spec.def.toInt()).toFloat()
                Kind.FLOAT -> p.getFloat(spec.key, spec.def)
                Kind.BOOL -> if (p.getBoolean(spec.key, spec.def >= 0.5f)) 1f else 0f
            }
            spec.key to encode(spec, raw.coerceIn(spec.min, spec.max))
        }
    }

    /** **当前生效**快照（已叠按对话覆盖），用于导出 / 对比 / 排查「显示值与生效值不一致」。 */
    fun snapshot(c: Context): Map<String, String> = all.associate { it.key to encode(it, value(c, it)) }

    /** 持久化文本：整数不带小数点，浮点去掉多余的 `.0`，开关固定 `1`/`0`。 */
    private fun encode(spec: ParamSpec, v: Float): String = when (spec.kind) {
        Kind.INT -> v.toInt().toString()
        Kind.BOOL -> if (v >= 0.5f) "1" else "0"
        Kind.FLOAT -> if (v == v.toInt().toFloat()) v.toInt().toString() else v.toString()
    }
}