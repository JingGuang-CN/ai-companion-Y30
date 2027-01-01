package com.y30.app.ui.settings

import android.content.Context
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ArrowBack
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.y30.app.data.BuiltinPrompts
import com.y30.app.data.ConversationPrefs
import com.y30.app.data.ConversationProfile
import com.y30.app.data.ProfileAudit
import com.y30.app.data.ProfileCheckout
import com.y30.app.data.ProfileOverrides
import com.y30.app.data.ProfileV2
import com.y30.app.data.Y30Params
import com.y30.app.domain.character.CharacterHolder
import com.y30.app.memory.MemoryPrefs
import com.y30.app.net.ApiConfig
import com.y30.app.notify.NotifCapturePrefs
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 「对话档案」设置页：按对话管理情感注入、提示词白名单、数值快照、
 * SHA-256 退出校验与各作用域的配置覆盖。
 *
 * 所有数据都在 [ConversationProfile]（SharedPreferences + JSON），不碰 Room，
 * 因此本页的任何操作都不会触发数据库迁移。
 */
@Composable
fun ConversationProfileDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    var version by remember { mutableStateOf(0) }
    val cid = ConversationPrefs.currentId(context)
    // version 变化时重读档案，保证改完立刻反映到 UI
    val p = remember(cid, version) { ConversationProfile.get(context, cid) }

    var showPrompts by remember { mutableStateOf(false) }
    var showLog by remember { mutableStateOf(false) }
    // 高级项默认收起：首屏只呈现用户真正需要决策的几项。
    var advancedOpen by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    var expandedSections by remember { mutableStateOf<Set<String>>(emptySet()) }
    var confirmPreset by remember { mutableStateOf<String?>(null) }
    var permText by remember { mutableStateOf(p.overrides["perm:allowed"] ?: "") }
    var scriptText by remember { mutableStateOf(p.overrides["script:enabled_ids"] ?: "") }

    Column(
        Modifier.fillMaxSize().padding(16.dp).verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = onBack) { Icon(Icons.Rounded.ArrowBack, "返回") }
            Text("对话设置", style = MaterialTheme.typography.titleLarge)
        }
        Text(
            "每个对话各存一套设置，切换对话时自动生效。下面只列最常用的几项，其余调试项收在页面底部。",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )

        // ── 常用设置：只暴露用户真正需要决策的开关 ──────────────
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text("常用设置", style = MaterialTheme.typography.titleMedium)
                Text(
                    "当前类型：${presetLabel(p.preset)}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    "普通对话 = 有人格、有记忆、会主动找你；codex = 只回答，不主动、不注入情感。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row {
                    TextButton(onClick = { confirmPreset = ProfileV2.PRESET_COMPANION }) {
                        Text("切换为普通对话")
                    }
                    TextButton(onClick = { confirmPreset = ProfileV2.PRESET_CODEX }) {
                        Text("切换为 codex")
                    }
                }
                SimpleSwitch(
                    title = "注入情感提示词",
                    hint = "把当前心情、精力、状态写成一段话给 AI 参考",
                    checked = ProfileV2.inject(context, cid),
                    onChange = { on ->
                        ProfileV2.putCustom(context, cid, ProfileV2.C_INJECT, if (on) "1" else "0")
                        ConversationProfile.setInject(context, cid, on)
                        version++
                    }
                )
                SimpleSwitch(
                    title = "使用我写的提示词",
                    hint = "提示词页里自己写的条目；与情感提示词互不牵连，codex 下也默认生效",
                    checked = ProfileV2.customPromptsEnabled(context, cid),
                    onChange = { on ->
                        ProfileV2.putCustom(context, cid, ProfileV2.P_CUSTOM_ENABLED, if (on) "1" else "0")
                        version++
                    }
                )
                SimpleSwitch(
                    title = "允许主动开口",
                    hint = "AI 可以在你没说话时主动找你聊",
                    checked = ProfileV2.proactive(context, cid),
                    onChange = { on ->
                        ProfileV2.putCustom(context, cid, ProfileV2.H_PROACTIVE, if (on) "1" else "0")
                        version++
                    }
                )
                SimpleSwitch(
                    title = "启用向量记忆",
                    hint = "记住聊天里的重要信息，之后回答时自动引用",
                    checked = MemoryPrefs.enabled(context),
                    onChange = { on ->
                        ProfileV2.putCustom(context, cid, ProfileV2.M_ENABLED, if (on) "1" else "0")
                        MemoryPrefs.setEnabled(context, on)
                        version++
                    }
                )
                SimpleSwitch(
                    title = "主动提醒",
                    hint = "有人发消息时，AI 可以主动提醒你",
                    checked = NotifCapturePrefs.proactive(context),
                    onChange = { on ->
                        ProfileV2.putCustom(context, cid, ProfileV2.N_PROACTIVE, if (on) "1" else "0")
                        NotifCapturePrefs.setProactive(context, on)
                        version++
                    }
                )
            }
        }

        // ── 高级设置入口（默认收起）─────────────────────────────
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("高级设置", style = MaterialTheme.typography.titleMedium)
                        Text(
                            "原始配置键、提示词白名单、结算摘要、按对话覆盖等调试项",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { advancedOpen = !advancedOpen }) {
                        Text(if (advancedOpen) "收起" else "展开")
                    }
                }
                if (advancedOpen) {
                    Text(
                        "本对话 ID：$cid ｜ ${ProfileV2.summary(context, cid)} ｜ " +
                            if (ProfileV2.isComplete(context, cid)) "档案已写满" else "未写满的项跟随全局",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }

        // ── 以下全部是高级项，默认不渲染 ────────────────────────
        if (advancedOpen) {

        // ── 8 段明细（改的是本对话，不碰全局）───────────────────
        ProfileSectionsCard(
            cid = cid,
            cfg = p.cfg,
            expanded = expandedSections,
            onToggleSection = { title ->
                expandedSections =
                    if (title in expandedSections) expandedSections - title else expandedSections + title
            },
            onWrite = { path, on ->
                ProfileV2.putCustom(context, cid, path, if (on) "1" else "0")
                version++
            }
        )

        // ── 情感注入与提示词白名单 ──────────────────────────────
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("情感注入", style = MaterialTheme.typography.titleMedium)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("本对话注入情感提示词")
                        Text(
                            "关闭后本对话完全不注入心理状态文本；设置页里的全局总闸仍是总开关",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = ProfileV2.inject(context, cid), onCheckedChange = { on ->
                        // v2 的读取点是 ProfileV2.inject（cfg 优先），只写 v1 字段会变成空操作
                        ProfileV2.putCustom(context, cid, ProfileV2.C_INJECT, if (on) "1" else "0")
                        ConversationProfile.setInject(context, cid, on)
                        version++
                    })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("启用提示词白名单")
                        Text(
                            "只放行勾选的 behavior.* 条目；关闭 = 全部内置提示词照常生效",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(checked = p.whitelistMode, onCheckedChange = {
                        ConversationProfile.setWhitelist(context, cid, it, p.whitelist)
                        version++
                    })
                }
                TextButton(onClick = { showPrompts = !showPrompts }) {
                    Text(if (showPrompts) "收起提示词列表" else "展开提示词列表（已选 ${p.whitelist.size} 条）")
                }
                if (showPrompts) {
                    val entries = BuiltinPrompts.all.filter { it.key.startsWith("behavior.") }
                    entries.forEach { e ->
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Checkbox(
                                checked = e.key in p.whitelist,
                                onCheckedChange = { on ->
                                    val next = if (on) p.whitelist + e.key else p.whitelist - e.key
                                    ConversationProfile.setWhitelist(context, cid, true, next)
                                    version++
                                }
                            )
                            Column(Modifier.weight(1f)) {
                                Text(e.title, style = MaterialTheme.typography.bodyMedium)
                                Text(
                                    e.key,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── 本对话独立的情感数值 ────────────────────────────────
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("本对话情感数值", style = MaterialTheme.typography.titleMedium)
                Text(
                    "已存 ${if (p.values.isBlank()) 0 else p.values.split('|').size} 个变量。" +
                        "切换对话时先把旧对话数值结算落档，再载入新对话数值，彼此独立演化。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                TextButton(onClick = {
                    CharacterHolder.current()?.resetConversationValues(context, cid)
                    message = "本对话 26 个变量已重置为默认值"
                    version++
                }) { Text("重置本对话数值为默认") }
            }
        }

        // ── 退出结算与 SHA-256 ──────────────────────────────────
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("退出结算 · SHA-256", style = MaterialTheme.typography.titleMedium)
                Text("配置摘要：${ProfileCheckout.short(p.lastConfigHash)}", style = MaterialTheme.typography.bodySmall)
                Text("完整摘要：${ProfileCheckout.short(p.lastFullHash)}", style = MaterialTheme.typography.bodySmall)
                val lastAt = if (p.lastExitAt > 0L) {
                    SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()).format(Date(p.lastExitAt))
                } else "尚未结算"
                Text(
                    "上次退出：$lastAt ｜ 第 ${p.exitCount} 次 ｜ 来源：${p.lastExitReason.ifBlank { "—" }}",
                    style = MaterialTheme.typography.bodySmall
                )
                Text(
                    "配置摘要只在设置变动时改变，是「每次退出对比」真正要盯的值；" +
                        "完整摘要含数值，会随 tick 演化改变，属正常现象。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row {
                    Button(onClick = {
                        val values = CharacterHolder.current()?.snapshotSerialized() ?: ""
                        val r = ProfileCheckout.checkout(context, cid, "手动结算", values)
                        message = when {
                            r.skipped -> "与上次结算一致且间隔过短，已跳过重复记录"
                            r.first -> "首次建档，已生成基线摘要"
                            r.configChanged -> "配置摘要发生变化，已记录"
                            else -> "配置一致；${if (r.fullChanged) "数值有演化" else "数值未变"}"
                        }
                        version++
                    }) { Text("立即结算") }
                    TextButton(onClick = { showLog = !showLog }) {
                        Text(if (showLog) "收起校验日志" else "查看校验日志")
                    }
                }
                if (message.isNotBlank()) {
                    Text(message, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
                }
                if (showLog) {
                    Text(
                        ProfileAudit.text(context).ifBlank { "（暂无日志）" },
                        style = MaterialTheme.typography.bodySmall
                    )
                    TextButton(onClick = {
                        ProfileAudit.clear(context)
                        version++
                    }) { Text("清空日志") }
                }
            }
        }

        // ── 通用配置覆盖 ────────────────────────────────────────
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("按对话配置覆盖", style = MaterialTheme.typography.titleMedium)
                Text(
                    "参数/多轮对话、API、TTS、脚本、应用内权限。读取时优先本对话覆盖，" +
                        "未设置则回落到全局设置。API 密钥可覆盖但不会写进摘要或日志。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                ConversationProfile.DOMAINS.forEach { domain ->
                    val count = p.overrides.keys.count { it.startsWith("$domain:") }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("$domain ｜ $count 项覆盖", Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                        TextButton(onClick = {
                            clearOverrides(context, cid, domain)
                            version++
                        }) { Text("清除") }
                    }
                }
                Row {
                    Button(onClick = {
                        saveCurrentAsOverrides(context, cid)
                        message = "已把当前生效的参数 / API / TTS 设置存为本对话覆盖"
                        version++
                    }) { Text("保存当前设置为本对话覆盖") }
                }
                TextField(
                    value = scriptText,
                    onValueChange = { scriptText = it },
                    label = { Text("脚本启用 id（逗号分隔，留空 = 全部启用）") },
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(onClick = {
                    ProfileOverrides.put(context, cid, ConversationProfile.DOMAIN_SCRIPT, "enabled_ids", scriptText)
                    version++
                }) { Text("保存脚本启用名单") }
                TextField(
                    value = permText,
                    onValueChange = { permText = it },
                    label = { Text("工具/脚本权限白名单（逗号分隔，留空 = 全放行）") },
                    modifier = Modifier.fillMaxWidth()
                )
                TextButton(onClick = {
                    val names = permText.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    ProfileOverrides.setPermAllowed(context, cid, names)
                    version++
                }) { Text("保存权限白名单") }
                TextButton(onClick = {
                    clearOverrides(context, cid, null)
                    message = "已清除本对话的全部配置覆盖"
                    version++
                }) { Text("清除本对话全部覆盖") }
            }
        }

        Text(
            "已有档案的对话：" + ConversationProfile.allCids(context)
                .joinToString(", ") { it.take(8) + "…" }.ifBlank { "（无）" },
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        } // end 高级设置
    }

    confirmPreset?.let { preset ->
        AlertDialog(
            onDismissRequest = { confirmPreset = null },
            title = { Text("套用「${presetLabel(preset)}」预设？") },
            text = {
                Text(
                    "会把本对话的档案整份覆盖成该预设：参数取当前全局值，" +
                        "情感 / 记忆 / 心跳 / 提示词开关按预设重置。消息记录不受影响。"
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    ProfileV2.applyPreset(context, cid, preset)
                    message = "已套用「${presetLabel(preset)}」预设"
                    confirmPreset = null
                    version++
                }) { Text("覆盖") }
            },
            dismissButton = { TextButton(onClick = { confirmPreset = null }) { Text("取消") } }
        )
    }
}

// ── 8 段档案明细 ──────────────────────────────────────────────

private data class ProfileSectionSpec(
    val title: String,
    val hint: String,
    val match: (String) -> Boolean,
    val toggles: List<Pair<String, String>> = emptyList()
)

private val PROFILE_SECTIONS = listOf(
    ProfileSectionSpec("① 提示词", "内置 key 与自撰提示词（正文 SHA）", { it.startsWith("prompts.") }),
    ProfileSectionSpec(
        "② 情感", "L3 / 生理演化 / 行为折算 / 饥饿隐藏",
        { it.startsWith("character.") },
        listOf(
            ProfileV2.C_L3 to "L3 每轮产出变量增量",
            ProfileV2.C_TICK to "生理变量随真实时间演化",
            ProfileV2.C_BEHAVIOR to "心理状态折算进提示词",
            ProfileV2.C_HUNGER to "对 AI 隐藏饥饿值"
        )
    ),
    ProfileSectionSpec(
        "③ 记忆", "向量记忆开关、摘要频率与召回条数",
        { it.startsWith("memory.") },
        listOf(ProfileV2.M_ENABLED to "启用向量记忆")
    ),
    ProfileSectionSpec(
        "④ 参数", "参数调整整份快照（心跳 9 项归下一段）",
        { it.startsWith("params.") && !it.startsWith("params.hb_") }
    ),
    ProfileSectionSpec(
        "⑤ 心跳·触达", "主动开口总闸 + 9 个节奏参数",
        { it.startsWith("heartbeat.") || it.startsWith("params.hb_") },
        listOf(ProfileV2.H_PROACTIVE to "允许主动开口")
    ),
    ProfileSectionSpec(
        "⑥ 消息助手", "记录通知 / 主动提醒 / 沉淀记忆",
        { it.startsWith("notify.") },
        listOf(
            ProfileV2.N_ENABLED to "记录通知",
            ProfileV2.N_PROACTIVE to "主动提醒",
            ProfileV2.N_TO_MEMORY to "沉淀进记忆"
        )
    ),
    ProfileSectionSpec("⑦ 日志·调试·诊断", "日志级别、开发者开盒、日志叠加层", { it.startsWith("diag.") }),
    ProfileSectionSpec("⑧ 存储", "图片保留上限", { it.startsWith("storage.") })
)

/**
 * 8 段明细。开关只写本对话（[ProfileV2.putCustom]），展开是原始键值，
 * 便于核对「这个值到底是从档案来的还是回落全局的」。
 */
@Composable
private fun ProfileSectionsCard(
    cid: String,
    cfg: Map<String, String>,
    expanded: Set<String>,
    onToggleSection: (String) -> Unit,
    onWrite: (String, Boolean) -> Unit
) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = scheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text("本对话档案 · 8 段", style = MaterialTheme.typography.titleMedium)
            Text(
                "这里改的只属于本对话（$cid）；没落档的键跟随全局。展开可看原始键值。",
                style = MaterialTheme.typography.bodySmall,
                color = scheme.onSurfaceVariant
            )
            PROFILE_SECTIONS.forEach { sec ->
                val entries = cfg.filterKeys(sec.match).toSortedMap()
                val open = sec.title in expanded
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text(sec.title, style = MaterialTheme.typography.titleSmall)
                        Text(
                            "${sec.hint} ｜ ${entries.size} 键",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    }
                    TextButton(onClick = { onToggleSection(sec.title) }) {
                        Text(if (open) "收起" else "展开")
                    }
                }
                sec.toggles.forEach { (path, label) ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text(label, style = MaterialTheme.typography.bodyMedium)
                            Text(
                                if (path in cfg) path else "$path（未落档，跟随全局）",
                                style = MaterialTheme.typography.bodySmall,
                                color = scheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = cfg[path] == "1",
                            onCheckedChange = { on -> onWrite(path, on) }
                        )
                    }
                }
                if (open) {
                    if (entries.isEmpty()) {
                        Text(
                            "（这一段没有落档键，全部跟随全局）",
                            style = MaterialTheme.typography.bodySmall,
                            color = scheme.onSurfaceVariant
                        )
                    } else {
                        entries.forEach { (path, value) ->
                            Row(Modifier.fillMaxWidth().padding(vertical = 1.dp)) {
                                Text(path, Modifier.weight(1f), style = MaterialTheme.typography.bodySmall)
                                Text(
                                    displayValue(path, value),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = scheme.primary
                                )
                            }
                        }
                    }
                }
                Box(
                    Modifier.fillMaxWidth().height(1.dp)
                        .background(scheme.outlineVariant.copy(alpha = 0.3f))
                )
            }
        }
    }
}

/** 布尔类键显示成「开/关」，数值参数原样显示（参数里的 "1" 不是开关）。 */
private fun displayValue(path: String, raw: String): String {
    val boolPath = path.startsWith("character.") || path.startsWith("heartbeat.") ||
        path.startsWith("notify.") || path.startsWith("prompts.") ||
        path == ProfileV2.M_ENABLED || path == ProfileV2.D_OPEN_BOX || path == ProfileV2.D_OVERLAY
    if (!boolPath) return raw
    return when (raw) {
        "1", "true", "on" -> "开"
        "0", "false", "off" -> "关"
        else -> raw
    }
}

/** 常用项统一外观：一行标题 + 一句中文说明 + 开关，不出现任何点分键或技术术语。 */
@Composable
private fun SimpleSwitch(
    title: String,
    hint: String,
    checked: Boolean,
    onChange: (Boolean) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium)
            Text(
                hint,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

private fun presetLabel(preset: String): String = when (preset) {
    ProfileV2.PRESET_COMPANION -> "普通对话"
    ProfileV2.PRESET_CODEX -> "codex"
    ProfileV2.PRESET_CUSTOM -> "自定义（已偏离预设）"
    else -> "未套用预设（全部跟随全局）"
}

/** 把当前生效的各域设置固化成本对话覆盖。脚本/权限名单是用户手填的，不在这里动。 */
private fun saveCurrentAsOverrides(c: Context, cid: String) {
    for (spec in Y30Params.all) {
        val v = Y30Params.value(c, spec)
        val text = when (spec.kind) {
            Y30Params.Kind.INT -> v.toInt().toString()
            Y30Params.Kind.BOOL -> if (v >= 0.5f) "1" else "0"
            else -> v.toString()
        }
        ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_PARAM, spec.key, text)
    }
    val api = ApiConfig.load(c)
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "base_url", api.baseUrl)
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "api_key", api.apiKey)
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "model", api.model)
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "enabled", if (api.enabled) "1" else "0")
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "vision_base_url", api.visionBaseUrl)
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "vision_api_key", api.visionApiKey)
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "vision_model", api.visionModel)
    ProfileOverrides.put(c, cid, ConversationProfile.DOMAIN_API, "vision_enabled", if (api.visionEnabled) "1" else "0")

    val st = c.getSharedPreferences("y30_settings", Context.MODE_PRIVATE)
    ProfileOverrides.put(
        c, cid, ConversationProfile.DOMAIN_TTS, "tts_enabled",
        if (ProfileOverrides.ttsBool(c, "tts_enabled", st.getBoolean("tts_enabled", true))) "1" else "0"
    )
    ProfileOverrides.put(
        c, cid, ConversationProfile.DOMAIN_TTS, "tts_rate",
        ProfileOverrides.ttsFloat(c, "tts_rate", st.getFloat("tts_rate", 1.0f)).toString()
    )
    ProfileOverrides.put(
        c, cid, ConversationProfile.DOMAIN_TTS, "tts_pitch",
        ProfileOverrides.ttsFloat(c, "tts_pitch", st.getFloat("tts_pitch", 1.0f)).toString()
    )
    ProfileOverrides.put(
        c, cid, ConversationProfile.DOMAIN_TTS, "tts_voice_prob",
        ProfileOverrides.ttsFloat(c, "tts_voice_prob", st.getFloat("tts_voice_prob", 0.3f)).toString()
    )
}

/** domain 为 null 时清除全部覆盖。 */
private fun clearOverrides(c: Context, cid: String, domain: String?) {
    val p = ConversationProfile.get(c, cid)
    val next: Map<String, String> = if (domain == null) emptyMap()
    else p.overrides.filterKeys { !it.startsWith("$domain:") }
    ConversationProfile.save(c, cid, p.copy(overrides = next))
}
