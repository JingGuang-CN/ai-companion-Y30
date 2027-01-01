package com.y30.app.ui.settings

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import com.y30.app.data.Y30Params
import com.y30.app.domain.heartbeat.HeartbeatPrefs
import com.y30.app.ui.components.DebugLevel
import com.y30.app.ui.components.DebugLogger

/** 由 SettingsScreen.kt 拆分而来（设置归位）。页面级函数请保持 internal，供路由调用。 */

@Composable
internal fun ParamsDetail(onBack: () -> Unit, vm: SettingsViewModel) {
    BackHandler { onBack() }
    val context = LocalContext.current
    var tick by remember { mutableStateOf(0) }   // 用于改值后刷新「当前生效」文案

    Column(detailContainer(Modifier)) {
        DetailHeader("参数调整", onBack)
        Spacer(Modifier.height(8.dp))
        Text(
            "这里集中了原先写死在程序里的能力上限、超时与心跳节奏。改完立即生效、无需重启；" +
                "每项都写明了调大 / 调小分别会怎样，「恢复默认」可随时回到出厂值。" +
                "数值超出允许范围时不会被保存。\n" +
                "关于超时：程序不设「总时长上限」，也没有轮次间的累计计时——每一轮各自独立计时。" +
                "判定依据是「AI 是否还活着」：只要数据还在传（含思考过程）就永不超时，" +
                "只有连续静默超过「单轮静默上限」才判定 AI 未响应；终端命令的耗时另由「单条命令执行超时」管。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Spacer(Modifier.height(12.dp))

        Y30Params.groups.forEach { group ->
            Text(group, style = MaterialTheme.typography.titleMedium,
                modifier = Modifier.padding(top = 4.dp, bottom = 6.dp))
            Surface(
                shape = RoundedCornerShape(28.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                    Y30Params.all.filter { it.group == group }.forEach { spec ->
                        ParamRow(spec, current = Y30Params.value(context, spec), onChanged = { tick++ })
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
        }

        // —— 发消息行为（原来误放在 TTS 页：它控制「发不发语音消息」，不是合成参数）——
        Text("发消息行为", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 4.dp, bottom = 6.dp))
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val voiceProb by vm.ttsVoiceProb.collectAsState()
                Text("单轮语音输出概率（实验）", style = MaterialTheme.typography.titleSmall)
                Text("每轮按此概率抽签，抽中则这条回复强制带一条语音消息（内容由 AI 自选）。0% 即从不主动发语音。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Text("概率：${(voiceProb * 100).toInt()}%",
                    style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.primary)
                Slider(value = voiceProb, onValueChange = { vm.setTtsVoiceProb(it) },
                    valueRange = 0f..1f, steps = 9)
            }
        }
        Spacer(Modifier.height(12.dp))

        // —— 向量记忆参数（原来埋在「向量记忆」功能页里）——
        Text("向量记忆", style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 4.dp, bottom = 6.dp))
        Surface(
            shape = RoundedCornerShape(28.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val every by vm.summaryEvery.collectAsState()
                Text("对话总结间隔（用户消息轮数）：$every 轮", style = MaterialTheme.typography.titleSmall)
                Text("攒够这么多轮用户消息后，记忆副包会把这段对话提炼成长期记忆。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
                Slider(value = every.toFloat(), onValueChange = { vm.setSummaryEvery(it.toInt()) },
                    valueRange = 10f..100f, steps = 8)
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}
/** 单个参数的一行：标题 + 通俗说明 + 数值输入 + 允许范围 + 恢复默认。 */
@Composable
internal fun ParamRow(
    spec: Y30Params.ParamSpec,
    current: Float,
    onChanged: () -> Unit
) {
    val context = LocalContext.current
    // 输入框文本只由用户输入驱动；需求：越界不落库，只提示
    var text by remember { mutableStateOf(Y30Params.text(current, spec)) }
    val parsed = text.trim().toFloatOrNull()
    // 开关类参数没有“范围”概念，只对数值参数判越界
    val bad = spec.kind != Y30Params.Kind.BOOL &&
        (parsed == null || parsed < spec.min || parsed > spec.max)

    Column {
        Text(spec.title, style = MaterialTheme.typography.titleSmall)
        Text(spec.hint, style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(8.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (spec.kind == Y30Params.Kind.BOOL) {
                // 开关类参数用 Switch，比输入框更直观
                Switch(
                    checked = current >= 0.5f,
                    onCheckedChange = { on ->
                        Y30Params.set(context, spec, if (on) 1f else 0f)
                        onChanged()
                    }
                )
                Spacer(Modifier.width(10.dp))
            } else {
                TextField(
                    value = text,
                    onValueChange = { raw ->
                        text = raw
                        val v = raw.trim().toFloatOrNull() ?: return@TextField
                        // 只在合法区间内保存，避免把运行逻辑写坏
                        if (v >= spec.min && v <= spec.max) {
                            Y30Params.set(context, spec, v)
                            onChanged()
                        }
                    },
                    modifier = Modifier.width(128.dp),
                    label = { Text(if (spec.unit.isBlank()) "值" else spec.unit) },
                    singleLine = true,
                    isError = bad,
                    keyboardOptions = KeyboardOptions(
                        // 浮点参数需要小数点，整数参数用纯数字键盘避免误输入
                        keyboardType = if (spec.kind == Y30Params.Kind.FLOAT) KeyboardType.Decimal else KeyboardType.Number
                    ),
                    shape = RoundedCornerShape(16.dp),
                    colors = fieldColors()
                )
                Spacer(Modifier.width(10.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (spec.kind == Y30Params.Kind.BOOL) {
                        "默认 ${Y30Params.text(spec.def, spec)}"
                    } else {
                        "允许 ${Y30Params.text(spec.min, spec)}–${Y30Params.text(spec.max, spec)}${spec.unit}" +
                            "　默认 ${Y30Params.text(spec.def, spec)}${spec.unit}"
                    },
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    if (bad) "超出允许范围，未生效" else "当前生效 ${Y30Params.text(current, spec)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = if (bad) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary
                )
            }
            TextButton(
                enabled = current != spec.def,
                onClick = {
                    Y30Params.reset(context, spec)
                    text = Y30Params.text(spec.def, spec)
                    onChanged()
                }
            ) { Text("恢复默认") }
        }
    }
}
/**
 * 24 段时段权重编辑器。
 *
 * 为什么压缩成两行而不是 24 条滑块：24 条一次性铺开会把设置页拉得极长、根本没法对比。
 * 这里按 0~23 小时排成一个紧凑的两列网格，每格是「小时 + 迷你滑块 + 百分比」。
 * 改动即时落盘（[TimeWeights.save]），心跳下一拍就按新曲线走。
 */
@Composable
internal fun HourWeightsEditor(ctx: Context) {
    var weights by remember { mutableStateOf(com.y30.app.domain.heartbeat.TimeWeights.load(ctx)) }
    val scheme = MaterialTheme.colorScheme

    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (row in 0 until 12) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.fillMaxWidth()) {
                for (col in 0 until 2) {
                    val h = row * 2 + col
                    Column(Modifier.weight(1f)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("%02d".format(h), style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant, modifier = Modifier.width(22.dp))
                            Slider(
                                value = weights[h],
                                onValueChange = {
                                    weights = weights.copyOf().also { w -> w[h] = it }
                                },
                                onValueChangeFinished = {
                                    com.y30.app.domain.heartbeat.TimeWeights.save(ctx, weights)
                                },
                                valueRange = 0f..1f,
                                modifier = Modifier.weight(1f)
                            )
                            Text("%.0f%%".format(weights[h] * 100),
                                style = MaterialTheme.typography.labelSmall,
                                color = scheme.onSurfaceVariant, modifier = Modifier.width(34.dp))
                        }
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                weights = com.y30.app.domain.heartbeat.TimeWeights.DEFAULT.copyOf()
                com.y30.app.domain.heartbeat.TimeWeights.save(ctx, weights)
            }) { Text("恢复默认曲线") }
        }
    }
}
/**
 * 繁忙时段编辑器：列表 + 逐条编辑 + 增删。
 *
 * 逐条可改的东西：起止小时（0~24，支持跨零点）、削减系数（0=禁止，滑块 0~1）、
 * 是否在节假日生效、限定星期（1~7）。
 *
 * 交互取舍：不做时间轮盘/拖拽选择器——太花、在设置页里不好点。
 * 用「点一次 +1 小时」的步进按钮最稳：04:00 到 16:00 也只是点几下，而且不会被误触。
 */
@Composable
internal fun BusyWindowsEditor(ctx: Context) {
    var windows by remember { mutableStateOf(com.y30.app.domain.heartbeat.BusySchedule.load(ctx)) }
    val scheme = MaterialTheme.colorScheme

    fun persist(next: List<com.y30.app.domain.heartbeat.BusyWindow>) {
        com.y30.app.domain.heartbeat.BusySchedule.save(ctx, next)
        windows = next
    }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        if (windows.isEmpty()) {
            Text("（还没有配置繁忙时段）", style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant)
        }
        windows.forEachIndexed { idx, w ->
            Surface(shape = RoundedCornerShape(16.dp), color = scheme.surfaceContainer,
                modifier = Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    // 标题行：名称 + 删除
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (w.label.isBlank()) "时段 ${idx + 1}" else w.label,
                            style = MaterialTheme.typography.titleSmall,
                            modifier = Modifier.weight(1f)
                        )
                        TextButton(onClick = {
                            persist(com.y30.app.domain.heartbeat.BusySchedule.remove(ctx, w.id))
                        }) { Text("删除") }
                    }
                    Text(com.y30.app.domain.heartbeat.BusySchedule.describe(w),
                        style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)

                    // 起止：步进按钮 +1h（跨零点由 covers 处理）
                    fun updateHour(start: Boolean, delta: Int) {
                        val next = if (start) {
                            w.copy(startHour = ((w.startHour + delta) % 24 + 24) % 24)
                        } else {
                            w.copy(endHour = ((w.endHour - 1 + delta) % 24 + 24) % 24 + 1)
                        }
                        persist(windows.map { if (it.id == w.id) next else it })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("开始", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(34.dp))
                        TextButton(onClick = { updateHour(true, -1) }) { Text("−") }
                        Text("%02d:00".format(w.startHour), style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { updateHour(true, +1) }) { Text("＋") }
                        Spacer(Modifier.width(16.dp))
                        Text("结束", style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(34.dp))
                        TextButton(onClick = { updateHour(false, -1) }) { Text("−") }
                        Text(if (w.endHour == 24) "24:00" else "%02d:00".format(w.endHour),
                            style = MaterialTheme.typography.bodyMedium)
                        TextButton(onClick = { updateHour(false, +1) }) { Text("＋") }
                    }

                    // 削减系数
                    Text("削减到 %.0f%%（0 = 完全禁止开口）".format(w.factor * 100),
                        style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = w.factor,
                        valueRange = 0f..1f,
                        onValueChange = { v ->
                            val next = w.copy(factor = v)
                            windows = windows.map { if (it.id == w.id) next else it }
                        },
                        onValueChangeFinished = {
                            com.y30.app.domain.heartbeat.BusySchedule.save(ctx, windows)
                        }
                    )

                    // 星期选择（1=周一 … 7=周日）
                    Text("生效日期", style = MaterialTheme.typography.labelMedium)
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        (1..7).forEach { day ->
                            val on = w.weekdays.contains(day)
                            FilterChip(
                                selected = on,
                                onClick = {
                                    val next = w.copy(
                                        weekdays = if (on) w.weekdays - day else w.weekdays + day
                                    )
                                    persist(windows.map { if (it.id == w.id) next else it })
                                },
                                label = { Text("周" + "一二三四五六日"[day - 1]) }
                            )
                        }
                    }

                    // 节假日是否生效
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("节假日不生效", style = MaterialTheme.typography.labelMedium)
                            Text(
                                "周末/法定节假日默认停用这条（学生周末不上课）。关掉 = 节假日也照常削减。",
                                style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = w.offOnHoliday,
                            onCheckedChange = { v ->
                                val next = w.copy(offOnHoliday = v)
                                persist(windows.map { if (it.id == w.id) next else it })
                            }
                        )
                    }
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            TextButton(onClick = {
                persist(
                    com.y30.app.domain.heartbeat.BusySchedule.add(
                        ctx,
                        com.y30.app.domain.heartbeat.BusyWindow(
                            id = 0, startHour = 8, endHour = 16, factor = 0.1f,
                            offOnHoliday = true, weekdays = setOf(1, 2, 3, 4, 5), label = "上课/上班"
                        )
                    )
                )
            }) { Text("＋ 添加时段") }
            if (windows.isNotEmpty()) {
                TextButton(onClick = {
                    com.y30.app.domain.heartbeat.BusySchedule.clear(ctx)
                    windows = emptyList()
                }) { Text("清空") }
            }
        }
    }
}
@Composable
internal fun HeartbeatDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val ctx = LocalContext.current
    // P3：心跳状态按对话隔离。设置页改的是**当前这个对话**的 K / 心情 / 开关与额度。
    val cid = com.y30.app.data.ConversationPrefs.currentId(ctx)
    var hb by remember { mutableStateOf(HeartbeatPrefs.enabledFor(ctx, cid)) }
    var k by remember { mutableStateOf(HeartbeatPrefs.k(ctx, cid)) }
    var mood by remember { mutableStateOf(HeartbeatPrefs.mood(ctx, cid)) }
    var showStatus by remember { mutableStateOf(HeartbeatPrefs.showStatus(ctx)) }
    var f3On by remember { mutableStateOf(com.y30.app.domain.heartbeat.F3Prefs.enabled(ctx)) }
    var f3Model by remember { mutableStateOf(com.y30.app.domain.heartbeat.F3Prefs.model(ctx)) }

    Column(detailContainer(Modifier)) {
        DetailHeader("心跳 · 主动触达", onBack)
        Spacer(Modifier.height(12.dp))

        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("启用心跳", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "AI 按「想说话的曲线」自己决定何时开口：刚聊完几乎不打扰，" +
                                "隔一会儿慢慢想说话，也可能隔几天突然来一句（节奏可在「参数调整 → 心跳节奏」里改）",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = hb, onCheckedChange = { v ->
                        hb = v
                        HeartbeatPrefs.setEnabledFor(ctx, cid, v)
                        if (v) {
                            // **不再写时间锚**：旧代码在这里写 last_user，于是你每进一次设置页看心跳，
                            // 静置计时就归零、概率回到最低——「越观察越不开口」（P2 观察者效应）。
                            // 现在观察行为只记在独立槽位；只有该对话从无锚点时，才顺手立一个基线，
                            // 否则首次采样会把静置算成「1970 年至今」。
                            HeartbeatPrefs.setLastSettingsTouch(ctx, cid, System.currentTimeMillis())
                            if (HeartbeatPrefs.lastUser(ctx, cid) == 0L) {
                                HeartbeatPrefs.setLastUser(
                                    ctx, cid, System.currentTimeMillis(), "设置页启用基线"
                                )
                            }
                            DebugLogger.log(
                                DebugLevel.INFO, "HB",
                                "会话$cid 心跳已启用，每 ${Y30Params.intFor(ctx, cid, Y30Params.HB_TICK_SEC)} 秒检测一次"
                            )
                        } else {
                            DebugLogger.log(DebugLevel.INFO, "HB", "会话$cid 心跳已关闭")
                        }
                    })
                }

                Text("关系健康度 K ", style = MaterialTheme.typography.bodyMedium)
                Slider(value = k, valueRange = 0.10f..0.93f, onValueChange = { k = it },
                    onValueChangeFinished = { HeartbeatPrefs.setK(ctx, cid, k) })
                Text("当前 K = %.2f（越高越愿意主动，整体开口频率越高）".format(k),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                Text("心情 M ", style = MaterialTheme.typography.bodyMedium)
                Slider(value = mood, valueRange = -0.5f..0.5f, onValueChange = { mood = it },
                    onValueChangeFinished = { HeartbeatPrefs.setMood(ctx, cid, mood) })
                Text("当前 M = %+.2f（正向促进主动，负向克制）".format(mood),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)

                // —— 今日额度：今天该说几句、已经说了几句 ——
                Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        val target = com.y30.app.domain.heartbeat.DailyQuota.target(ctx, cid)
                        val spent = com.y30.app.domain.heartbeat.DailyQuota.spent(ctx, cid)
                        val dt = com.y30.app.domain.heartbeat.DayType.of(ctx)
                        Text("今日额度", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "今天 AI 最多主动说 %.0f 句，已说 %.0f 句（自然日结算，0 点重置）".format(target, spent),
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Text(
                            "今天判定为：${dt.label}（来源：${dt.source}）",
                            style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        TextButton(onClick = {
                            com.y30.app.domain.heartbeat.DayType.refreshOnline(ctx)
                        }) { Text("更新节假日数据") }
                    }
                }

                // —— 时间权重曲线：24 段 ——
                Text("时段权重曲线（24 段）", style = MaterialTheme.typography.titleSmall)
                Text(
                    "决定一天的话往哪些钟点撒。权重越高越可能在那小时找你；调到 0 = 那个钟点完全不开口。" +
                        "这是「不规则曲线」：默认早晨、傍晚高，深夜低，可随时改。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                HourWeightsEditor(ctx)

                // —— 繁忙时段：多个、可设削减或禁止 ——
                Text("繁忙时段", style = MaterialTheme.typography.titleSmall)
                Text(
                    "上课/上班/睡觉这些时段里，AI 的权重被削减（默认降到 10%），额度攒着、出时段后回补；" +
                        "也可以设成禁止开口。节假日默认不降级（由日历和 F3 判定）。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                BusyWindowsEditor(ctx)

                // —— F3 日型判定器 ——
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("F3 日型判定（每轮）", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "每轮从你的话里听「放假 / 调休 / 补课」，决定今天繁忙时段是否生效。" +
                                "用主 API Key，可单独指定一个小模型来控制成本；上下文仅本轮（≤2048 token）。默认关。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = f3On, onCheckedChange = { v ->
                        f3On = v
                        com.y30.app.domain.heartbeat.F3Prefs.setEnabled(ctx, v)
                    })
                }
                if (f3On) {
                    // 与文件里其它输入框保持一致：用 TextField（本文件未引入 OutlinedTextField，
                    // 不做无谓的样式混搭——统一 Material3 默认外观）。
                    TextField(
                        value = f3Model,
                        onValueChange = { v ->
                            f3Model = v
                            com.y30.app.domain.heartbeat.F3Prefs.setModel(ctx, v)
                        },
                        label = { Text("F3 使用的模型名（留空=跟随主模型）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                    val last = remember(f3Model, showStatus) {
                        com.y30.app.domain.heartbeat.F3Prefs.lastSummary(ctx)
                    }
                    if (last.isNotBlank()) {
                        Text("最近一次判定：$last", style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }

                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("在通知栏显示此刻概率", style = MaterialTheme.typography.titleSmall)
                        Text(
                            "把「现在想开口的概率 / 曲线峰值 / 还有多久到峰值」实时摆在通知栏。" +
                                "默认关；打开后一眼看出概率到底在不在涨，不必再靠「有没有收到消息」猜。",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = showStatus, onCheckedChange = { v ->
                        showStatus = v
                        HeartbeatPrefs.setShowStatus(ctx, v)
                        DebugLogger.log(DebugLevel.INFO, "HB", if (v) "心跳状态通知已开启" else "心跳状态通知已关闭")
                    })
                }

                Text("开发者日志叠加层、模型门放行率与心跳审计已归位到「调试与诊断」。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
}
