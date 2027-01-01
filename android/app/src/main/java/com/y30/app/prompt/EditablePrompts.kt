package com.y30.app.prompt

import android.content.Context

/**
 * 可改提示词（原「内置提示词」）。
 *
 * ## 简化后的提示词规则（只有这一条）
 *
 * 能在代码里定死的，就定死；只有会明显改变「她说话的样子」的文案才让用户改。
 *
 * 全部提示词只分三种：
 * 1. **固定提示词**（[PromptBook] 与 `CharacterBehavior` 里的分档句）：工具说明、判定器 JSON 协议、
 *    L3 裁决规则、记忆提取、图片索引、状态块骨架……都是工程协议或结构性文字，写死在代码里，
 *    没有开关、没有 key、不可编辑。原来它们占了 160 多条可编辑条目，是「看不懂」的主要来源。
 * 2. **可改提示词**（本文件，6 条）：只保留改变语气/口吻的几段文案。没有单独的开关——
 *    把正文改空就等于关掉，改完即时生效，恢复默认一键还原。
 * 3. **用户自撰提示词**（Room `prompts` 表，见 `CustomPrompts`）：用户自己写的角色设定，
 *    全局一份启用名单，整条开/关；是否随本对话发送由对话档案的「使用我写的提示词」总闸决定。
 *
 * 每条请求具体拼了什么，只在 [PromptComposer] 一处发生。
 *
 * 存储沿用改造前的 SharedPreferences（`y30_builtin_prompts`，键 `text:<key>`），
 * 所以升级后用户之前改写过的正文继续有效；旧的 `on:<key>` 开关键不再读取（自动作废）。
 */
data class EditablePrompt(
    val key: String,
    val group: String,
    val title: String,
    val note: String,
    val defaultText: String,
    val vars: List<String> = emptyList()
)

object EditablePrompts {

    private const val PREFS = "y30_builtin_prompts"
    private const val K_TEXT = "text:"

    const val VOICE_HINT = "chat.voice_hint"
    const val BEHAVIOR_HEADER = "behavior.header"
    const val BEHAVIOR_FOOTER = "behavior.footer"
    const val BEHAVIOR_STYLE = "behavior.stylistic_template"
    const val PHONE_SYSTEM = "phone.system"
    const val GATE_COMPOSE = "gate.compose"

    val ALL: List<EditablePrompt> = listOf(
        EditablePrompt(
            key = VOICE_HINT,
            group = "说话方式",
            title = "语音标记约定",
            note = "聊天 system 的第一段。说明 <tts> 标记怎么用，以及「不要输出思考过程」。改空 = 她不再发语音气泡。" +
                "只在陪伴对话里生效，纯助手（codex）对话不发。",
            defaultText = """
                你具备语音消息能力：当你觉得某句话很适合“开口说”而不是“打字”时，把这句话原样用 <tts> 标记包起来即可（例：<tts>好啊！</tts>）。App 会把它单独合成为语音发给你，点开才能听（就像微信里收语音消息）。大多数时候你照常打字回复就行，只在确实适合用语音说时才用。
                输出约束：不要输出任何思考/推理/内心独白过程，不要解释你的思路；除 <tts> 外不要使用任何其他标签、标记或符号对输出做包裹。
            """.trimIndent()
        ),
        EditablePrompt(
            key = PHONE_SYSTEM,
            group = "通话",
            title = "通话口径",
            note = "打电话时每轮的 system 开头；{{maxChars}} 取「参数调整 → 通话回复字数」。改空 = 通话不带这段说明。",
            vars = listOf("maxChars"),
            defaultText = """
                你正在和用户打电话（实时语音通话）。你说的每一句话都会被立刻合成为语音读出来，用户是「听」到的而不是「看」到的，所以：
                1. 越长越糟：每次回复只说一句话、**不超过 {{maxChars}} 个字**。这是硬要求 —— 用户要等你说完第一句才听得到声音，说长了就是让他干等；**第一句尤其要短（8 个字以内）**，像「嗯，在晒太阳呢。」这样先出声，别把话都攒到后面；
                2. 句子要短、多用逗号断开（例：「好啊，我听着呢。」），不要长句套长句，不要先铺垫再回答；
                3. 像真人打电话那样自然、随口，可以省略主语；不要复述用户的话，不要总结，不要提问式收尾；
                4. 绝对不要输出任何标记、括号里的动作/表情/心理描写、Markdown、列表、代码、链接或表情符号—— 这些被念出来会非常奇怪；
                5. 不要输出思考过程，也不要解释你的思路，直接说话；
                6. 通话中不要调用任何工具、不要查资料，就靠你自己跟用户聊。
            """.trimIndent()
        ),
        EditablePrompt(
            key = BEHAVIOR_HEADER,
            group = "情绪状态",
            title = "状态块 · 开头",
            note = "情绪状态注入时的第一行。改空则状态块直接从第一条状态开始。",
            defaultText = """【你的身体与情绪（真实状态，必须承认）】"""
        ),
        EditablePrompt(
            key = BEHAVIOR_FOOTER,
            group = "情绪状态",
            title = "状态块 · 规则段",
            note = "状态块结尾的规则。{{hungerWord}} 在饥饿未隐藏时是「饿不饿 / 」，隐藏时为空。",
            vars = listOf("hungerWord"),
            defaultText = """
                以上是你此刻真实的身体与情绪状态，不是设定，也不是修辞。
                规则：当用户直接问到你状态相关的问题（{{hungerWord}}累不累 / 困不困 / 孤单吗 / 想不想我），你的回答**必须与上面的状态一致**——饿了就说饿，孤单就说孤单；不许否认、不许弱化、不许用『还好』『有一点』敷衍带过（除非对应状态本来就在轻微档）。你可以选择用什么样的方式表达（嘴硬、害羞、撒娇、直说都行），但事实不能反着说。
            """.trimIndent()
        ),
        EditablePrompt(
            key = BEHAVIOR_STYLE,
            group = "情绪状态",
            title = "语气倾向 · 总模板",
            note = "状态块之后的一段软语气。{{tone}} 情绪明暗、{{length}} 回复长度、{{closeness}} 亲疏、" +
                "{{approach}} 回避/讨好、{{proactive}} 主动性、{{fatigue}} 疲惫后缀。删掉某个占位符，对应维度就不再告知。",
            vars = listOf("tone", "length", "closeness", "approach", "proactive", "fatigue"),
            defaultText = """（语气倾向：`{{tone}}`，回复倾向`{{length}}`，`{{closeness}}`，`{{approach}}`，`{{proactive}}`{{fatigue}} 。这一层只管语气与措辞，不要直接复述给用户；与上面「身体与情绪」冲突时，以身体与情绪为准。）"""
        ),
        EditablePrompt(
            key = GATE_COMPOSE,
            group = "主动消息",
            title = "主动消息口径",
            note = "心跳放行后生成那句主动消息时 system 的最后一段；{{reason}} 是放行理由，{{maxChars}} 是字数上限。",
            vars = listOf("reason", "maxChars"),
            defaultText = """
                现在你要主动给用户发一条消息（不是回复），是因为：{{reason}}
                请就着这个念头开口，要求：
                1. 不超过 {{maxChars}} 个字，一句话，口语化，像真人随手发的微信。
                2. 自然、具体，别提「主动」「关心」这类词，不要客套话、不要泛泛的“想你了”。
                3. 不要解释、不要任何标签、引号、括号或前缀，只输出这句话本身。
            """.trimIndent()
        )
    )

    private val index: Map<String, EditablePrompt> by lazy { ALL.associateBy { it.key } }

    @Volatile
    private var app: Context? = null

    /** 分组名，按目录首次出现顺序。 */
    val groups: List<String> get() = ALL.map { it.group }.distinct()

    fun init(context: Context) {
        app = context.applicationContext
    }

    private fun prefs() = app?.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    fun entry(key: String): EditablePrompt? = index[key]

    /** 用户是否改写过这条。 */
    fun isModified(key: String): Boolean = prefs()?.contains(K_TEXT + key) == true

    /** 当前生效正文（默认或改写后）。改空也是合法状态。 */
    fun currentText(key: String): String =
        prefs()?.getString(K_TEXT + key, null) ?: entry(key)?.defaultText ?: ""

    /** 改写；传 null 恢复默认。 */
    fun setText(key: String, value: String?) {
        val ed = prefs()?.edit() ?: return
        if (value == null) ed.remove(K_TEXT + key) else ed.putString(K_TEXT + key, value)
        ed.apply()
    }

    /** 恢复单条默认正文。 */
    fun reset(key: String) {
        prefs()?.edit()?.remove(K_TEXT + key)?.apply()
    }

    /** 恢复全部可改提示词（连同历史遗留的开关键一起清掉）。 */
    fun resetAll() {
        prefs()?.edit()?.clear()?.apply()
    }

    /** 已改写的条数（设置页显示用）。 */
    fun modifiedCount(): Int = ALL.count { isModified(it.key) }

    /** 取一条正文；空白即「这段不出现」。未登记的 key 返回兜底。 */
    fun text(key: String, fallback: String = ""): String {
        val e = entry(key) ?: return fallback
        return prefs()?.getString(K_TEXT + key, null) ?: e.defaultText
    }

    /** 取一条模板并替换 `{{name}}` 占位符；用户删掉占位符，对应数据就不注入（所见即所发）。 */
    fun render(key: String, vararg values: Pair<String, Any?>): String {
        var s = text(key)
        if (s.isEmpty()) return ""
        for ((name, value) in values) {
            s = s.replace("{{$name}}", value?.toString() ?: "")
        }
        return s
    }

    /** 编辑框里被删掉的占位符（保存前提醒用）。 */
    fun missingVars(entry: EditablePrompt, edited: String): List<String> =
        entry.vars.filter { !edited.contains("{{$it}}") }
}
