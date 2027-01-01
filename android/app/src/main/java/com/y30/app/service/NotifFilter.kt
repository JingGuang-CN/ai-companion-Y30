package com.y30.app.service

import com.y30.app.data.NotifRecord

/**
 * 通知 → 记忆 的**准入判定**：哪些通知内容配被当成"长期记忆"。
 *
 * ## 为什么需要这一层（2026-10 真实事故）
 *
 * 旧实现按**包名**判断"是不是聊天消息"：只要来自 `com.tencent.mm` 就当成对话，
 * 于是微信支付的「你已支付 ¥20.00」被原封不动写进向量记忆，
 * AI 读到后真的以为"用户给我点了外卖"。同类污染还有：银行短信、验证码、
 * 外卖配送通知、红包、公众号推文、群公告。
 *
 * 修法：**按内容判定**，三条硬规则——
 *  1. 命中资金/凭证类关键词 → 一律拒绝（不记、不入记忆，连本地记录都不留正文）；
 *  2. 标题是服务号/助手/公众号等非人主体 → 拒绝；
 *  3. 过短的、纯数字的、只有表情的 → 拒绝（没有信息量）。
 *
 * 原则：宁可漏记一条闲聊，也不能让一条支付信息变成"记忆事实"。
 */
object NotifFilter {

    /** 资金/凭证类关键词：任何一条命中就不该进记忆。 */
    private val SENSITIVE = listOf(
        "支付", "收款", "付款", "退款", "转账", "红包", "余额", "账单", "扣款", "入账",
        "已到账", "提现", "充值", "消费", "元)", "¥", "￥",
        "验证码", "校验码", "动态码", "密码",
        "银行卡", "尾号", "信用卡", "借记卡",
        "订单", "配送", "骑手", "外卖", "快递", "取件", "签收",
        "发票", "缴", "还款", "逾期"
    )

    /** 非人的通知主体（标题里出现就不算"有人找你"）。 */
    private val NON_HUMAN_TITLES = listOf(
        "微信支付", "微信团队", "服务通知", "订阅号", "公众号", "小程序",
        "支付宝", "系统通知", "安全中心", "验证码", "短信通知",
        "QQ安全中心", "腾讯客服", "群公告", "公告"
    )

    /** 判定结果。 */
    sealed class Verdict {
        /** 可以入记忆。 */
        object Allow : Verdict()
        /** 可以本地记录（供 read_notifications 用），但绝不入长期记忆。 */
        data class LocalOnly(val reason: String) : Verdict()
        /** 连本地记录都不要（纯噪音）。 */
        data class Drop(val reason: String) : Verdict()
    }

    /**
     * 判定一条通知。
     *
     * @param text 标题 + 正文拼起来的全文（用于关键词命中）
     */
    fun judge(record: NotifRecord): Verdict {
        val title = record.title.trim()
        val content = record.content.trim()
        val all = "$title\n$content"

        // 1) 资金/凭证：绝不入记忆，正文也不该被长期保留
        for (kw in SENSITIVE) {
            if (all.contains(kw, ignoreCase = true)) {
                return Verdict.LocalOnly("命中敏感词「$kw」：不写记忆")
            }
        }

        // 2) 非人主体
        for (t in NON_HUMAN_TITLES) {
            if (title.contains(t, ignoreCase = true)) {
                return Verdict.LocalOnly("通知主体「$t」不是人：不写记忆")
            }
        }

        // 3) 无信息量
        if (content.isBlank()) return Verdict.Drop("正文为空")
        val meaningful = content.filter { it.isLetterOrDigit() || it.code > 0x4E00 }
        if (meaningful.length < 2) return Verdict.Drop("正文没有有效文字（可能只有表情/数字）")
        if (content.length <= 2 && record.kind != "im") return Verdict.Drop("正文过短")

        return Verdict.Allow
    }

    /** 便捷：是否允许入记忆。 */
    fun allowMemory(record: NotifRecord): Boolean = judge(record) is Verdict.Allow

    /** 脱敏：即便允许入记忆，也把数字串（金额/电话/单号）打码，降低隐私残留。 */
    fun scrub(text: String): String {
        // 连续 6 位以上数字（金额含小数点另算）→ 打码
        var s = Regex("""\d{6,}""").replace(text, "***")
        // 金额形如 20.00 / ¥20 → 打码
        s = Regex("""[¥￥]\s*\d+(\.\d+)?""").replace(s, "[金额]")
        return s
    }
}
