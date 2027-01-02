package com.yoruprism.app.service

import com.yoruprism.app.data.NotifRecord

object NotifFilter {

    private val SENSITIVE = listOf(
        "支付", "收款", "付款", "退款", "转账", "红包", "余额", "账单", "扣款", "入账",
        "已到账", "提现", "充值", "消费", "元)", "¥", "￥",
        "验证码", "校验码", "动态码", "密码",
        "银行卡", "尾号", "信用卡", "借记卡",
        "订单", "配送", "骑手", "外卖", "快递", "取件", "签收",
        "发票", "缴", "还款", "逾期"
    )

    private val NON_HUMAN_TITLES = listOf(
        "微信支付", "微信团队", "服务通知", "订阅号", "公众号", "小程序",
        "支付宝", "系统通知", "安全中心", "验证码", "短信通知",
        "QQ安全中心", "腾讯客服", "群公告", "公告"
    )

    sealed class Verdict {
        object Allow : Verdict()
        data class LocalOnly(val reason: String) : Verdict()
        data class Drop(val reason: String) : Verdict()
    }

    fun judge(record: NotifRecord): Verdict {
        val title = record.title.trim()
        val content = record.content.trim()
        val all = "$title\n$content"

        for (kw in SENSITIVE) {
            if (all.contains(kw, ignoreCase = true)) {
                return Verdict.LocalOnly("命中敏感词「$kw」：不写记忆")
            }
        }

        for (t in NON_HUMAN_TITLES) {
            if (title.contains(t, ignoreCase = true)) {
                return Verdict.LocalOnly("通知主体「$t」不是人：不写记忆")
            }
        }

        if (content.isBlank()) return Verdict.Drop("正文为空")
        val meaningful = content.filter { it.isLetterOrDigit() || it.code > 0x4E00 }
        if (meaningful.length < 2) return Verdict.Drop("正文没有有效文字（可能只有表情/数字）")
        if (content.length <= 2 && record.kind != "im") return Verdict.Drop("正文过短")

        return Verdict.Allow
    }

    fun allowMemory(record: NotifRecord): Boolean = judge(record) is Verdict.Allow

    fun scrub(text: String): String {
        var s = Regex("""\d{6,}""").replace(text, "***")
        s = Regex("""[¥￥]\s*\d+(\.\d+)?""").replace(s, "[金额]")
        return s
    }
}
