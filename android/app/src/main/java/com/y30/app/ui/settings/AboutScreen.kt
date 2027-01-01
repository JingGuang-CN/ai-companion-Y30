package com.y30.app.ui.settings

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.y30.app.BuildConfig

/**
 * 「关于」页：把 Y30 到底是什么、能做什么、边界在哪、数据去了哪，一次说清楚。
 *
 * 写作原则（与整个项目一致）：
 * - 只写**真的实现过**的能力（对着代码逐条核对，不写"未来会"）；
 * - 能力旁边同时写**它的前提与限制**——只写"能做什么"不写"什么时候做不到"就是吹牛；
 * - 明确列出数据流向与权限，让用户知道自己的东西去了哪。
 */
@Composable
fun AboutScreen(onBack: () -> Unit) {
    BackHandler { onBack() }
    Column(
        Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 16.dp)
    ) {
        Spacer(Modifier.height(24.dp))
        Text("关于 Y30", style = MaterialTheme.typography.headlineSmall)
        Spacer(Modifier.height(4.dp))
        Text(
            "版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(20.dp))

        IntroCard()
        Spacer(Modifier.height(16.dp))

        // —— 一、它是什么 ——
        SectionTitle("一、这是什么")
        BodyCard {
            Paragraph(
                "Y30 不是又一个聊天 App。它想做的，是一个**住在这部手机里、并且真的能动手**的 AI 伙伴。"
            )
            Bullet("会自己找你", "不只在等你开口。它有自己的时间感：刚聊完几乎不打扰，安静一会儿会慢慢想说话，一天里也有" +
                "它更活跃的时段（傍晚最想开口，深夜大多会忍住）。每天能主动说几句是可调的（默认 5～50 句之间，按关系亲疏落在哪一档）。")
            Bullet("有身体和情绪", "饱、饿、困、累、压力、孤单、好感、依恋……这些是持续变化的内部状态，不是随口说说的设定。" +
                "你问它饿不饿，它会照实回答——饿了就说饿，不会用「还好」敷衍你。")
            Bullet("能操作手机", "读屏幕、点按、输入、滑动、打开任意已安装的应用，以及读写文件。")
            Bullet("记得你", "会把值得长期记住的事变成「记忆」，并在之后对话中自动想起来。")
        }
        Spacer(Modifier.height(16.dp))

        // —— 二、具体能力 ——
        SectionTitle("二、具体能做什么")

        CapabilityCard(
            "💬 对话",
            listOf(
                "接入任意 OpenAI 兼容接口（DeepSeek / OpenAI / 第三方中转），Key 只存在你手机里。",
                "可以发语音消息（本地合成，不需要联网 TTS）。",
                "能看图：另配一个视觉模型后，你发的图片会先被识别成一段文字描述再进入对话。",
                "打电话模式：语音对话，支持打断，可让它先不「思考」以加快响应。"
            )
        )
        CapabilityCard(
            "📱 操作手机",
            listOf(
                "打开应用：说「打开微信」即可，按应用名查表启动，而不是靠模型猜命令。",
                "读屏幕：返回带坐标与控件类型的结构化界面，AI 能据此决定点哪里。",
                "代操作：按文字或坐标点击、长按、输入、滑动、滚动、打开链接。",
                "查应用：列出已安装应用、搜索、查看当前前台是哪个应用、强制停止（停止需要 root）。",
                "前提：需要在系统「无障碍」里授权。未授权时以上操作会如实告诉你做不到，不会假装成功。"
            )
        )
        CapabilityCard(
            "🔔 谁来找我了",
            listOf(
                "微信 / QQ 等应用弹出消息通知时，记录「谁发的、说了什么」——只读通知栏里你本来就能看到的内容。",
                "不读聊天数据库、不自动回复。",
                "按**内容**过滤：支付、验证码、账单、订单配送、公众号推文一律不入库，避免被当成你身上发生的事实。",
                "AI 可以直接查询「刚才有人找我吗」，也可以在对话中知道这件事。",
                "前提：需在系统「通知使用权」里授权。是否让这些内容进入长期记忆，默认关闭、需你手动开启。"
            )
        )
        CapabilityCard(
            "🧠 记忆",
            listOf(
                "对话中提炼值得记住的事实、偏好，随时可以搜索、编辑、删除。",
                "记忆有「重量」：被用到的会慢慢变重要，长期用不到的会逐渐变轻，最终被回收——不会无限堆积。",
                "记忆也会随时间淡去（事实半年、偏好 30 天、临时事件一小时为半衰期），符合人的记忆规律。"
            )
        )
        CapabilityCard(
            "📅 日程感知",
            listOf(
                "能判断今天是不是工作日 / 法定节假日 / 调休上班（内置 2026 年安排，并支持联网更新后续年份）。",
                "可以设置多个「繁忙时段」（如周一到周五 8:00–16:00 上课）：这段时间它几乎不打扰，额度攒着，" +
                    "等你闲下来再补回来。节假日默认不降级。"
            )
        )
        CapabilityCard(
            "📊 数据与工具",
            listOf(
                "读取通讯录、短信、日历、通话记录（均需你在系统里逐项授权）。",
                "查实时天气。",
                "读写、删除文件（有危险路径保护，不会一键删光存储）。",
                "执行 shell / 安卓命令（未 root 时以应用自身权限运行）。",
                "写日记：它觉得值得留下的日子，会写进「日记」页，你可以随时改或删。"
            )
        )
        Spacer(Modifier.height(16.dp))

        // —— 三、它不会做什么 ——
        SectionTitle("三、它不会做的事")
        BodyCard {
            Bullet("不会偷偷联网上传你的数据", "所有对话、记忆、日记都存在本机数据库里。除了你配置的模型接口，" +
                "唯一的外部请求是节假日数据（可在设置里关闭）。")
            Bullet("不会假装成功", "权限没给、模型没配、操作被系统拒绝时，它会明确告诉你原因，" +
                "而不是编一句「已经帮你打开了」。")
            Bullet("不会无限打扰", "有每日额度上限、夜间抑制、繁忙时段；你正在看聊天页时不会重复推通知。")
            Bullet("不会自动回复别人", "它只知道「有人找你」，回不回、怎么回，始终是你自己决定。")
        }
        Spacer(Modifier.height(16.dp))

        // —— 四、权限 ——
        SectionTitle("四、需要的权限与原因")
        BodyCard {
            PermLine("无障碍", "读屏幕、代点击。核心能力，不授权则无法操作手机。")
            PermLine("通知使用权", "知道谁来找你了。不授权则无法感知消息。")
            PermLine("所有文件访问", "读写手机文件。不授权则只能访问应用自己的目录。")
            PermLine("通知", "AI 主动找你时弹出提醒。")
            PermLine("电池优化白名单", "让它在后台活下去，否则退到后台就可能被系统冻结。")
            PermLine("通讯录 / 短信 / 日历 / 通话", "按需读取，逐项授权，可随时撤销。")
        }
        Spacer(Modifier.height(16.dp))

        // —— 五、已知边界 ——
        SectionTitle("五、已知边界（如实说明）")
        BodyCard {
            Bullet("强制停止应用需要 root", "未 root 设备上系统会拒绝，这不是 bug。")
            Bullet("通知被折叠时内容不全", "只能拿到通知栏里显示的摘要，拿不到完整聊天记录。")
            Bullet("节假日数据是第三方来源", "内置 2026 年安排；之后的年份依靠联网更新，拉不到时会退化为「只按周末算」。")
            Bullet("厂商系统可能杀后台", "部分 ROM 会限制后台运行，需在系统设置里允许自启动/后台运行。")
            Bullet("它有脾气也有限度", "状态会随时间与互动变化，但不会无中生有地编造你身上发生过的事。")
        }
        Spacer(Modifier.height(16.dp))

        // —— 六、技术信息 ——
        SectionTitle("六、技术信息")
        BodyCard {
            TechLine("界面", "Jetpack Compose + Material 3")
            TechLine("本地存储", "Room（对话 / 日记 / 记忆 / 工具记录 / 通知记录）")
            TechLine("本地向量记忆", "bge-small-zh 中文向量模型（ONNX），完全离线")
            TechLine("本地语音", "sherpa-onnx 离线神经网络语音合成")
            TechLine("模型接口", "OpenAI 兼容 Chat Completions（支持流式）")
            TechLine("最低系统", "Android 8.0（API 26）")
        }
        Spacer(Modifier.height(24.dp))

        Text(
            "Y30 会持续更新。你提的每一条问题，都会变成它的一部分。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 32.dp)
        )
    }
}

// ---------------- 内部组件 ----------------

@Composable
private fun IntroCard() {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.primaryContainer,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text("Y30", style = MaterialTheme.typography.headlineMedium,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onPrimaryContainer)
            Text(
                "一个住在手机里、有自己时间感、并且能真的动手的 AI 伙伴。",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onPrimaryContainer
            )
        }
    }
}

@Composable
private fun SectionTitle(title: String) {
    Text(
        title,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(bottom = 8.dp)
    )
}

@Composable
private fun BodyCard(content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) { content() }
    }
}

@Composable
private fun Paragraph(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium)
}

/** 小标题 + 说明的组合条目。 */
@Composable
private fun Bullet(title: String, desc: String) {
    Row(Modifier.fillMaxWidth()) {
        Box(
            Modifier
                .padding(top = 7.dp)
                .size(6.dp)
                .background(MaterialTheme.colorScheme.primary, RoundedCornerShape(50))
        )
        Spacer(Modifier.width(10.dp))
        Column {
            Text(title, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium)
            Text(
                desc,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun CapabilityCard(emojiTitle: String, items: List<String>) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth().padding(bottom = 10.dp)
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(emojiTitle, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
            items.forEach { t ->
                Row(Modifier.fillMaxWidth()) {
                    Text("·", style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary)
                    Spacer(Modifier.width(8.dp))
                    Text(t, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

@Composable
private fun PermLine(name: String, why: String) {
    Row(Modifier.fillMaxWidth()) {
        Text(name, style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium, modifier = Modifier.width(120.dp))
        Text(why, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun TechLine(k: String, v: String) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Text(k, style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.Medium, modifier = Modifier.width(120.dp))
        Text(v, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}
