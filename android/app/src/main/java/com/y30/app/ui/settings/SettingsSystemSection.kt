package com.y30.app.ui.settings

import android.Manifest
import android.os.Build
import android.content.Intent
import android.net.Uri
import android.provider.Settings as AndroidSettings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.produceState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.y30.app.data.ImageStore
import com.y30.app.data.Y30Database
import com.y30.app.data.refs
import com.y30.app.tools.ShizukuBridge
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 由 SettingsScreen.kt 拆分而来（设置归位）。页面级函数请保持 internal，供路由调用。 */

/**
 * 权限行。granted 三态：
 * - true  → 已开启；
 * - false → 可检测且未开启，给「去授权」；
 * - null  → 系统不提供查询接口（如 ROM 的「自启动」厂商开关），如实显示"需系统确认"，不猜、不假装绿灯。
 */
internal data class PermRowSpec(
    val label: String,
    val desc: String,
    val granted: Boolean?,
    val onOpen: () -> Unit
)

/**
 * 权限页。
 *
 * 「高权限桥接」（Root / Shizuku）与普通授权行分两组渲染：Root 是三态检测、
 * Shizuku 是主动探测 + 授权请求，交互形态与 [PermRowSpec] 的「点一下去系统设置」不同。
 */
@Composable
internal fun PermDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    var tick by remember { mutableStateOf(0) }
    // Shizuku 状态：惰性探测，避免每次进设置页都做 binder 往返
    var shizukuState by remember { mutableStateOf("未检测（点右侧按钮）") }
    // 从系统授权页返回（ON_RESUME）时刷新状态
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val acc = remember(tick) { Perms.accessibilityEnabled(context) }
    val overlay = remember(tick) { Perms.overlayGranted(context) }
    val files = remember(tick) { Perms.allFilesGranted(context) }
    val root = remember(tick) { Perms.rootAvailable() }
    val mic = remember(tick) { Perms.hasRecordAudio(context) }
    val notif = remember(tick) { Perms.notificationsEnabled(context) }
    val battery = remember(tick) { Perms.ignoringBatteryOptimizations(context) }
    val usage = remember(tick) { Perms.usageAccessGranted(context) }
    val writeSettings = remember(tick) { Perms.writeSettingsGranted(context) }
    val notifAccess = remember(tick) { Perms.notifListenerGranted(context) }
    val pkg = context.packageName
    val appDetailIntent = { runCatching {
        context.startActivity(Intent(AndroidSettings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$pkg")))
    } }

    // 运行时权限：系统弹窗返回后刷新状态
    val micLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val notifLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }

    // 数据类"普通权限"（联系人/日历/短信/摄像头/通话/存储），每项独立弹授权框
    val contactLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val calendarLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val smsLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val cameraLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val callLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    val mediaLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { tick++ }
    // 一键申请全部未授予的普通权限
    val allLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { tick++ }
    val leftover = remember(tick) { Perms.requestableDangerous(context) }
    val contact = Perms.hasPermission(context, Manifest.permission.READ_CONTACTS)
    val calendar = Perms.hasPermission(context, Manifest.permission.READ_CALENDAR)
    val sms = Perms.hasPermission(context, Manifest.permission.READ_SMS)
    val camera = Perms.hasPermission(context, Manifest.permission.CAMERA)
    val call = Perms.hasPermission(context, Manifest.permission.READ_CALL_LOG)
    val media = Perms.hasPermission(context, if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)
    val wifiGranted = if (Build.VERSION.SDK_INT >= 33) Perms.hasPermission(context, Manifest.permission.NEARBY_WIFI_DEVICES) else Perms.hasPermission(context, Manifest.permission.ACCESS_WIFI_STATE)

    val rows = listOf(
        PermRowSpec(
            "无障碍服务", "让 AI 读取屏幕，并代替你点击 / 输入 / 滑动。这是操作手机的核心。", acc
        ) {
            runCatching { context.startActivity(Intent(AndroidSettings.ACTION_ACCESSIBILITY_SETTINGS)) }
        },
        PermRowSpec("悬浮窗", "允许显示在其他应用上层（SYSTEM_ALERT_WINDOW）。", overlay) {
            runCatching {
                context.startActivity(Intent(AndroidSettings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$pkg")))
            }
        },
        PermRowSpec("全部文件访问", "读写设备存储的所有文件（MANAGE_EXTERNAL_STORAGE）。", files) {
            runCatching {
                context.startActivity(
                    Intent(AndroidSettings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:$pkg"))
                )
            }
        },
        PermRowSpec(
            "麦克风", "用于未来的语音输入。当前尚未启用语音，若已授予也可随时拒绝，不影响现有功能。", mic
        ) { micLauncher.launch(Manifest.permission.RECORD_AUDIO) },
        PermRowSpec(
            "通知", "AI 每发出一条消息都会推送一条通知，通知正文就是消息内容，点击可回到聊天页；常驻服务另有一条静音通知。Android 13+ 需手动允许才能弹通知。", notif
        ) {
            if (Build.VERSION.SDK_INT >= 33) {
                notifLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            } else {
                runCatching {
                    context.startActivity(Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(
                        AndroidSettings.EXTRA_APP_PACKAGE, context.packageName
                    ))
                }
            }
        },
        PermRowSpec(
            "电池优化白名单", "加入后心跳可在后台长期存活，减少被系统休眠点亮。不会削弱你的使用。", battery
        ) {
            // 首选弹"忽略电池优化"授权页；个别 ROM 不支持时退回全局电池设置页
            val ok = runCatching {
                context.startActivity(
                    Intent(AndroidSettings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$pkg"))
                )
            }.isSuccess
            if (!ok) {
                runCatching { context.startActivity(Intent(AndroidSettings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
            }
        },
        PermRowSpec(
            "使用情况访问权限", "可读取应用使用时长/最近访问列表（PACKAGE_USAGE_STATS）。需在系统页手动开启。", usage
        ) {
            runCatching { context.startActivity(Intent(AndroidSettings.ACTION_USAGE_ACCESS_SETTINGS)) }
        },
        PermRowSpec(
            "通知使用权（谁来找我了）",
            "让 AI 知道你收到了谁的消息：微信/QQ 等应用弹出通知时，记录「谁发的、说了什么」，" +
                "写进本地数据库与向量记忆。只读系统通知栏，不读聊天数据库、不自动回复。" +
                "打开后可在系统页里找到「Y30 消息助手」并允许。",
            notifAccess
        ) {
            runCatching {
                context.startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
            }.onFailure {
                // 个别 ROM 不认这个 action，退回它的 App 通知详情页
                runCatching {
                    context.startActivity(
                        Intent(AndroidSettings.ACTION_APP_NOTIFICATION_SETTINGS)
                            .putExtra(AndroidSettings.EXTRA_APP_PACKAGE, context.packageName)
                    )
                }
            }
        },
        PermRowSpec(
            "修改系统设置", "允许调整系统设置项（WRITE_SETTINGS），如修改后 AI 可按需读取配置。需在系统页手动开启。", writeSettings
        ) {
            runCatching {
                context.startActivity(Intent(AndroidSettings.ACTION_MANAGE_WRITE_SETTINGS, Uri.parse("package:$pkg")))
            }
        },
        PermRowSpec(
            "WiFi 控制", "连接/断开 WiFi、读取网络与附近设备（ACCESS/CHANGE_WIFI_STATE、NEARBY_WIFI_DEVICES）。普通权限多为自动授予。", wifiGranted
        ) {
            runCatching { context.startActivity(Intent(AndroidSettings.ACTION_WIFI_SETTINGS)) }
        },
        PermRowSpec(
            "常驻后台服务",
            "前台服务运行时有一条静音常驻通知，用于降低被系统回收的概率，也保证 AI 的主动消息能送达。打开应用或开机时会自动拉起。",
            com.y30.app.service.Y30ForegroundService.running
        ) { appDetailIntent() },
        PermRowSpec(
            "开机自启动",
            "代码侧已接好开机广播（BOOT_COMPLETED）与常驻服务；但 ColorOS 等 ROM 的『自启动』是厂商开关，应用读不到它的状态，所以这里不显示绿灯，如需请到应用详情里手动允许。",
            null
        ) { appDetailIntent() }
    )
    // 「高权限桥接」不进 rows：Root 是三态检测、Shizuku 是主动探测+授权，交互形态与普通授权行不同。

    Column(detailContainer(Modifier)) {
        DetailHeader("辅助·权限", onBack)
        Spacer(Modifier.height(8.dp))
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            rows.forEach { PermRow(it) }

            // —— 高权限桥接：Root 检测 + Shizuku 授权 ——
            // 两者都是「让 AI 拿到 shell 身份」的通道，原本 Shizuku 误放在情感变量页，现归位到此。
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                    Text("高权限桥接", style = MaterialTheme.typography.titleMedium)
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Root（su）", style = MaterialTheme.typography.titleSmall)
                            Text("检测到 su 时，AI 的 shell 命令会自动提权；未 root 时只作能力检测。",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                        }
                        Text(
                            if (root) "已检测到" else "未检测到",
                            style = MaterialTheme.typography.labelLarge,
                            color = if (root) MaterialTheme.colorScheme.primary
                                    else MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f)) {
                            Text("Shizuku（shell 权限桥）", style = MaterialTheme.typography.titleSmall)
                            Text(
                                "让应用借用 adb shell 身份执行系统命令（如强制停止其它应用），无需 root。"
                                    + "需先安装并启动 Shizuku 本体。\n当前：" + shizukuState,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        TextButton(onClick = {
                            val st = ShizukuBridge.probe(context)
                            // 已装但未授权 → 发一次授权请求（Shizuku 会弹通知）
                            shizukuState = if (st is ShizukuBridge.State.Unauthorized) {
                                val r = ShizukuBridge.requestPermission(context)
                                r + "\n当前：" + ShizukuBridge.probe(context).describe()
                            } else st.describe()
                        }) { Text("检测 / 授权") }
                    }
                }
            }
            Surface(
                shape = RoundedCornerShape(24.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                modifier = Modifier.fillMaxWidth()
            ) {
                Text(
                    "关于「仅次于系统」：无障碍 / 悬浮窗 / 全文件这三类属于普通授权，未 root 也能拿到。" +
                        "而真正的系统级特权（priv-app）需要 root 后用 MT 管理器等把 Y30 转为系统应用才可获得，" +
                        "二者并非同一层级。此设备当前未 root，故暂未达到“仅次于系统”。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(16.dp)
                )
            }
        }

        // 「谁来找我了」的三个功能开关已归位到独立的「消息助手」页，
        // 本页只保留授权状态（上面的「通知使用权」行），避免功能开关与系统授权混在一起。
        Spacer(Modifier.height(12.dp))

        // —— 数据类"普通权限"（授权后 AI 可读取）——
        Text(
            "数据权限（AI 可读取）",
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(top = 8.dp, bottom = 4.dp)
        )
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(Modifier.padding(16.dp)) {
                Text(
                    "逐项授权后，「AI 数据访问」工具才能读取对应数据（联系人/短信/日历等）。" +
                        "尚未授予 ${leftover.size} 项。",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Spacer(Modifier.height(10.dp))
                Button(
                    onClick = { allLauncher.launch(leftover.toTypedArray()) },
                    enabled = leftover.isNotEmpty(),
                    modifier = Modifier.fillMaxWidth()
                ) { Text(if (leftover.isEmpty()) "已全部授予" else "一键申请全部（${leftover.size}）") }
            }
        }
        val dataRows = listOf(
            PermRowSpec("联系人", "读取/写入通讯录（AI 可获取联系人名称等）。", contact) { contactLauncher.launch(Manifest.permission.READ_CONTACTS) },
            PermRowSpec("日历", "读取/写入日程表（AI 可获取日程安排）。", calendar) { calendarLauncher.launch(Manifest.permission.READ_CALENDAR) },
            PermRowSpec("短信 / 彩信", "发送、读取、接收短信与彩信（AI 可读取、代发）。", sms) { smsLauncher.launch(Manifest.permission.READ_SMS) },
            PermRowSpec("摄像头", "拍摄照片或视频（AI 可调用取景/拍照）。", camera) { cameraLauncher.launch(Manifest.permission.CAMERA) },
            PermRowSpec("通话记录 / 电话", "读取通话记录（AI 可获取近期通话）。", call) { callLauncher.launch(Manifest.permission.READ_CALL_LOG) },
            PermRowSpec(
                "存储 / 媒体",
                if (Build.VERSION.SDK_INT >= 33) "读取照片/视频/音频（分桶媒体权限）。" else "读取/写入外部存储。",
                media
            ) {
                mediaLauncher.launch(if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_IMAGES else Manifest.permission.READ_EXTERNAL_STORAGE)
            }
        )
        dataRows.forEach { PermRow(it) }
        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()
        ) {
            Text(
                "说明：这些属于危险级权限，授权时系统会逐项弹框。若不想让 AI 读取某类数据，不授予该项目即可，" +
                    "已有功能不受影响。隐私优先，是否开放全由你按项决定。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(16.dp)
            )
        }
    }
}

@Composable
internal fun PermRow(spec: PermRowSpec) {
    val scheme = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = scheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(spec.label, style = MaterialTheme.typography.titleMedium)
                Text(spec.desc, style = MaterialTheme.typography.bodySmall, color = scheme.onSurfaceVariant)
            }
            Spacer(Modifier.width(8.dp))
            when (spec.granted) {
                true -> Text("已开启", style = MaterialTheme.typography.labelLarge, color = scheme.primary)
                false -> TextButton(onClick = spec.onOpen) { Text("去授权") }
                null -> {
                    Text("需系统确认", style = MaterialTheme.typography.labelSmall, color = scheme.onSurfaceVariant)
                    TextButton(onClick = spec.onOpen) { Text("去设置") }
                }
            }
        }
    }
}
@Composable
internal fun StorageDetail(onBack: () -> Unit) {
    BackHandler { onBack() }
    val context = LocalContext.current
    var imageCount by remember { mutableStateOf(ImageStore.imageCount(context)) }
    var confirmClear by remember { mutableStateOf(false) }
    var clearedMsg by remember { mutableStateOf<String?>(null) }
    // 图片清单：每张图带它库里存的概括（直通 <cap> / 视觉首看描述）。loadTick++ 触发重读。
    var loadTick by remember { mutableIntStateOf(0) }
    var rows by remember { mutableStateOf<List<StorageImageRow>?>(null) }
    val db = remember { Y30Database.get(context) }
    LaunchedEffect(loadTick) {
        rows = withContext(Dispatchers.IO) {
            runCatching {
                val msgs = db.messageDao().getAll()
                val titles = msgs.map { it.conversationId }.distinct().associateWith { cid ->
                    runCatching { db.conversationDao().getById(cid)?.title }.getOrNull().orEmpty()
                }
                // 后发的消息在后，倒序遍历让最新的图排在最上面
                msgs.asReversed().flatMap { m ->
                    val t = titles[m.conversationId].orEmpty()
                    m.refs().filter { it.no > 0 }
                        .map { StorageImageRow(it.no, it.path, it.caption, t) }
                }
            }.getOrDefault(emptyList())
        }
    }

    Column(detailContainer(Modifier)) {
        DetailHeader("存储", onBack)
        Spacer(Modifier.height(12.dp))
        Surface(shape = RoundedCornerShape(28.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh,
            modifier = Modifier.fillMaxWidth()) {
            Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text("本地图片：$imageCount 张（完整图与缩略图各计一张）",
                    style = MaterialTheme.typography.bodyLarge)
                Text("图片最多保留 200 张，超出时自动删除最旧的图片。",
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                TextButton(onClick = { confirmClear = true }) {
                    Text("清空图片缓存", color = MaterialTheme.colorScheme.error)
                }
            }
        }
        Spacer(Modifier.height(16.dp))
        Text("图片与图注", style = MaterialTheme.typography.titleSmall)
        Spacer(Modifier.height(8.dp))
        when {
            rows == null -> Text("读取中…", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            rows!!.isEmpty() -> Text("还没有已编号的图片。", style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
            else -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                rows!!.forEach { StorageImageRowView(it) }
            }
        }
        Spacer(Modifier.height(16.dp))
    }

    clearedMsg?.let {
        AlertDialog(
            onDismissRequest = { clearedMsg = null },
            title = { Text("已清空") },
            text = { Text(it) },
            confirmButton = { TextButton(onClick = { clearedMsg = null }) { Text("知道了") } }
        )
    }

    if (confirmClear) {
        AlertDialog(
            onDismissRequest = { confirmClear = false },
            title = { Text("清空图片缓存？") },
            text = { Text("将删除全部本地保存的聊天图片，且不可恢复。") },
            confirmButton = {
                TextButton(onClick = {
                    ImageStore.clearImages(context)
                    imageCount = ImageStore.imageCount(context)
                    loadTick++
                    confirmClear = false
                    clearedMsg = "已清理聊天图片缓存。"
                }) { Text("清空") }
            },
            dismissButton = { TextButton(onClick = { confirmClear = false }) { Text("取消") } }
        )
    }
}

/** 存储页清单里的一张图：编号、路径、库里存的概括、所在对话标题。 */
private data class StorageImageRow(val no: Int, val path: String, val caption: String, val convTitle: String)

@Composable
private fun StorageImageRowView(row: StorageImageRow) {
    val scheme = MaterialTheme.colorScheme
    val cxt = LocalContext.current
    val bmp by produceState<android.graphics.Bitmap?>(null, row.path) {
        value = runCatching { ImageStore.loadThumb(cxt, row.path) }.getOrNull()
    }
    Surface(shape = RoundedCornerShape(16.dp), color = scheme.surfaceContainerHigh,
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(12.dp), verticalAlignment = Alignment.CenterVertically) {
            if (bmp != null) {
                Image(
                    bitmap = bmp!!.asImageBitmap(),
                    contentDescription = "图片缩略图",
                    modifier = Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)),
                    contentScale = ContentScale.Crop
                )
            } else {
                // 缩略图缺失（被上限淘汰/清空）：占位灰块，行仍在——图注记录还在库里
                Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(scheme.surfaceContainerHighest))
            }
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    "#${row.no}" + if (row.convTitle.isNotBlank()) " · ${row.convTitle}" else "",
                    style = MaterialTheme.typography.labelMedium,
                    color = scheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(Modifier.height(4.dp))
                if (row.caption.isNotBlank()) {
                    Text(row.caption, style = MaterialTheme.typography.bodySmall)
                } else {
                    Text("（无图注）", style = MaterialTheme.typography.bodySmall,
                        color = scheme.onSurfaceVariant.copy(alpha = 0.6f))
                }
            }
        }
    }
}
