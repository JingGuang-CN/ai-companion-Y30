package com.yoruprism.app.data

import android.content.Context

/**
 * 图片直通模式（主模型多模态）的上下文生命周期管理。
 *
 * 与旧「视觉模型描述代理」按开关二选一：
 * - **直通开**：图片以 image_url 内联进主请求，模型当场看图当场答；请求时附加
 *   「回复末尾写 <cap> 图注」的指令（[CAP_INSTRUCTION]），App 解析后只存进图片索引，
 *   既不渲染也不回放进历史——图片本体就是信息源，图注只负责喂索引。
 * - **活跃窗口**：图片发出那轮 + 之后 2 轮内联（共 3 次请求可见）；第 4 次起从历史
 *   撤下，原位置留占位行提示模型用 view_image 调取。撤场每张图只断一次前缀缓存。
 * - **调取**：view_image(no) 后该图重新活跃 [ACTIVE_ROUNDS] 轮（调取轮 + 后 2 轮），
 *   调取的原图以 user 消息附在工具结果之后（tool role 按协议只支持纯文本）。
 * - **直通关**：一切照旧（视觉模型首看描述 + inspect_image 复查），view_image 不注册。
 */
object ImageWindow {

    /** 图片内联的活跃轮数：发出那轮算第 1 轮。 */
    const val ACTIVE_ROUNDS = 3

    private const val PREFS = "yoruprism_image_window"

    /** 记录一次调取：[userCount] = 调取发生时该对话的用户消息总数。 */
    fun markRecalled(context: Context, cid: String, no: Int, userCount: Int) {
        if (no <= 0) return
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putInt(key(cid, no), userCount).apply()
    }

    /** 最近一次调取时的用户消息总数；从未调取过返回 null。 */
    fun recallAt(context: Context, cid: String, no: Int): Int? {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val k = key(cid, no)
        if (!sp.contains(k)) return null
        return sp.getInt(k, Int.MAX_VALUE).takeIf { it != Int.MAX_VALUE }
    }

    /**
     * 某张图在本轮请求是否内联。
     * [after] = 图片所在消息之后已有的用户消息数（发出那轮 = 0，第 2 次请求 = 1…）；
     * [userTotal] = 本轮请求时对话内用户消息总数；[recallAt] = 最近一次调取时的总数。
     */
    fun isInline(after: Int, recallAt: Int?, userTotal: Int): Boolean =
        after < ACTIVE_ROUNDS ||
            (recallAt != null && userTotal - recallAt in 0 until ACTIVE_ROUNDS)

    /**
     * 请求时附加的图注指令。**不入库**——只在带内联图片的请求里临时附加到该用户消息上，
     * 历史回放用的是库里存的干净正文。它随图片内联/撤场一起出现/消失，
     * 前缀断点与图片撤场重合，不产生额外的缓存失效。
     */
    const val CAP_INSTRUCTION =
        "\n\n[程序附加]回复的最末尾请追加图注：本条消息中的每张图片各写一行 " +
            "<cap no=\"编号\">不超过100字的画面概括</cap>；单张图可省略 no 属性。" +
            "图注由程序解析保存，不计入你的正文，也不会展示给用户。"

    /** 用户消息里图片已内联的标记行（让模型把 content 数组里的图和编号对上号）。 */
    fun inlineMark(no: Int): String = "[图 #$no 原图已内联]"

    /** 图片撤出历史后的占位行（替换原图的位置）。 */
    fun evictedMark(no: Int): String = "[图 #$no 已撤出上下文，需要看原图时调用 view_image 按编号调取]"

    private val CAP =
        Regex("""<cap(?:\s+no\s*=\s*"(\d+)")?\s*>(.*?)</cap>""", RegexOption.DOT_MATCHES_ALL)

    /**
     * 从回复中抽出图注。返回（剥除图注后的正文，(编号, 概括) 列表）；
     * 编号 0 = 模型省略了 no 属性，由调用方落到本轮的全部图片上。
     */
    fun extractCaps(text: String): Pair<String, List<Pair<Int, String>>> {
        val caps = CAP.findAll(text)
            .map { (it.groupValues[1].toIntOrNull() ?: 0) to it.groupValues[2].trim() }
            .filter { it.second.isNotEmpty() }
            .toList()
        if (caps.isEmpty()) return text to emptyList()
        return CAP.replace(text, "").trimEnd() to caps
    }

    private fun key(cid: String, no: Int) = "r_${cid}_$no"
}
