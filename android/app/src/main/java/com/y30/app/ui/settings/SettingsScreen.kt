package com.y30.app.ui.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.AdminPanelSettings
import androidx.compose.material.icons.rounded.Api
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.BugReport
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.DataUsage
import androidx.compose.material.icons.rounded.Description
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.FavoriteBorder
import androidx.compose.material.icons.rounded.Info
import androidx.compose.material.icons.rounded.Memory
import androidx.compose.material.icons.rounded.Notifications
import androidx.compose.material.icons.rounded.RecordVoiceOver
import androidx.compose.material.icons.rounded.Storage
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel

/**
 * 设置首页（导航壳）。
 *
 * 这里只放「模块清单 + 路由 + 卡片」，各页面实现按域拆到同包的 Section 文件：
 * - SettingsAccessSection.kt    API 配置 / TTS
 * - SettingsCharacterSection.kt 提示词 / 情感变量 / 向量记忆
 * - SettingsBehaviorSection.kt  参数调整 / 心跳 / 各编辑器
 * - SettingsSystemSection.kt    辅助·权限 / 存储 / 关于
 * - SettingsDiagSection.kt      日志管理 / 调试与诊断
 * - MessageAssistantSection.kt  消息助手
 * - SettingsCommon.kt           顶栏与通用样式
 * - SettingsViewModel.kt        状态与读写
 */
private data class Module(
    val key: String,
    val group: String,
    val icon: ImageVector,
    val title: String,
    val subtitle: String
)

/**
 * 一级模块清单，按「类型」分组而非按历史顺序堆叠。
 * group 的顺序就是首页分区的显示顺序；同一 group 内保持这里的先后。
 */
private val modules = listOf(
    // ① 连上模型与发声通道
    Module("api", "接入与服务", Icons.Rounded.Api, "API 配置", "聊天模型 / 图片识别模型接入"),
    Module("tts", "接入与服务", Icons.Rounded.RecordVoiceOver, "TTS 语音", "语速 / 音调 / Kuki 云端音源"),

    // ② 角色本体、人格与记忆
    Module("prompt", "角色与对话", Icons.Rounded.AutoAwesome, "提示词", "自撰提示词 / 内置提示词改写与开关"),
    Module(
        "character", "角色与对话", Icons.Rounded.FavoriteBorder, "情感变量",
        "L3 通道 / 生理 tick / 隐藏饥饿 / 注入总闸"
    ),
    Module(
        "profile", "角色与对话", Icons.Rounded.Tune, "对话档案",
        "按对话注入 / 提示词白名单 / 数值 / SHA-256 / 配置覆盖"
    ),
    Module("memory", "角色与对话", Icons.Rounded.Memory, "向量记忆", "记忆开关 / 查看 / 删除 / 清空"),

    // ③ 她什么时候说话、怎么说话、能做什么
    Module(
        "params", "行为与自动化", Icons.Rounded.Tune, "参数调整",
        "超时 / 轮次 / 字数上限 / 语音概率 / 记忆间隔"
    ),
    Module("heart", "行为与自动化", Icons.Rounded.Favorite, "心跳·触达", "主动问候 / 时段曲线 / 繁忙时段 / F3 判定"),
    Module(
        "notif", "行为与自动化", Icons.Rounded.Notifications, "消息助手",
        "谁来找我了：记录 / 写记忆 / 主动提醒"
    ),
    Module(
        "script", "行为与自动化", Icons.Rounded.Description, "常驻脚本",
        "AI 自写的定时 / 事件脚本：源码 / 启停 / 日志"
    ),

    // ④ 系统授权与高权限桥接
    Module(
        "perm", "权限与系统", Icons.Rounded.AdminPanelSettings, "辅助·权限",
        "系统授权 / Root 与 Shizuku / 数据权限"
    ),

    // ⑤ 只服务于排查问题
    Module("log", "调试与诊断", Icons.Rounded.Description, "日志管理", "日志级别 / 日常日志 / 心跳探针"),
    Module(
        "debug", "调试与诊断", Icons.Rounded.BugReport, "调试与诊断",
        "开发者开盒 / 日志叠加层 / 心跳审计"
    ),

    Module("usage", "调试与诊断", Icons.Rounded.DataUsage, "Token 仪表盘", "上下文占用 / 缓存命中率 / 用途与对话分账"),
    // ⑥ 本机数据与说明
    Module("storage", "数据与关于", Icons.Rounded.Storage, "存储", "图片缓存与占用"),
    Module("about", "数据与关于", Icons.Rounded.Info, "关于", "版本与说明")
)

@Composable
fun SettingsScreen(modifier: Modifier = Modifier, vm: SettingsViewModel = viewModel()) {
    var opened by rememberSaveable { mutableStateOf<String?>(null) }
    when (opened) {
        "api" -> ApiDetail(onBack = { opened = null }, vm)
        "params" -> ParamsDetail(onBack = { opened = null }, vm)
        "perm" -> PermDetail(onBack = { opened = null })
        "prompt" -> PromptDetail(onBack = { opened = null })
        "log" -> LogDetail(onBack = { opened = null }, vm)
        "script" -> ScriptDetail(onBack = { opened = null })
        "heart" -> HeartbeatDetail(onBack = { opened = null })
        // 情感注入的唯一入口在「对话档案」，本页不再接收 onOpenProfile
        "character" -> CharacterDetail(onBack = { opened = null })
        "profile" -> ConversationProfileDetail(onBack = { opened = null })
        "notif" -> MessageAssistantDetail(onBack = { opened = null })
        "debug" -> DebugDetail(onBack = { opened = null })
        "usage" -> UsageDetail(onBack = { opened = null })
        "memory" -> MemoryDetail(onBack = { opened = null }, vm)
        "tts" -> TtsDetail(onBack = { opened = null }, vm)
        "storage" -> StorageDetail(onBack = { opened = null })
        // 关于页自带完整顶栏与 BackHandler，直接路由，不再套一层 AboutDetail 别名
        "about" -> AboutScreen(onBack = { opened = null })
        else -> SettingsList(modifier, open = { opened = it })
    }
}

@Composable
private fun SettingsList(modifier: Modifier, open: (String) -> Unit) {
    Column(modifier.fillMaxSize().padding(horizontal = 16.dp).verticalScroll(rememberScrollState())) {
        Text(
            "设置",
            style = MaterialTheme.typography.headlineSmall,
            modifier = Modifier.padding(top = 12.dp, bottom = 8.dp)
        )
        // 按 group 分区：groupBy 保留首次出现顺序，正好等于 modules 里的排列
        modules.groupBy { it.group }.forEach { (group, list) ->
            Text(
                group,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(start = 8.dp, top = 10.dp, bottom = 6.dp)
            )
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                list.forEach { m -> ModuleCard(m, onClick = { open(m.key) }) }
            }
            Spacer(Modifier.height(4.dp))
        }
        Spacer(Modifier.height(20.dp))
    }
}

@Composable
private fun ModuleCard(m: Module, onClick: () -> Unit) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        modifier = Modifier.fillMaxWidth(),
        shape = RoundedCornerShape(28.dp),
        color = scheme.surfaceContainerHigh
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 18.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Icon(m.icon, contentDescription = null, tint = scheme.primary)
            Column(
                Modifier.weight(1f).padding(start = 16.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(m.title, style = MaterialTheme.typography.titleMedium)
                Text(m.subtitle, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            Icon(Icons.Rounded.ChevronRight, contentDescription = "进入", tint = scheme.onSurfaceVariant)
        }
    }
}
