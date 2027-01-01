package com.y30.app.ui.settings

import android.Manifest
import android.app.AppOpsManager
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Environment
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.y30.app.service.Y30AccessibilityService

/**
 * 高权限桥接的授权状态查询。仅用于在「设置 → 辅助·权限」页如实展示，
 * 不做授权动作——三类能力都需用户在系统内手动授予，应用无权自行开启。
 */
object Perms {

    fun accessibilityEnabled(context: Context): Boolean {
        val master = Settings.Secure.getInt(
            context.contentResolver,
            Settings.Secure.ACCESSIBILITY_ENABLED, 0
        ) == 1
        if (!master) return false
        val services = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false
        val ours = context.packageName + "/" + Y30AccessibilityService::class.java.name
        return services.split(':').any { it.equals(ours, ignoreCase = true) }
    }

    fun overlayGranted(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun allFilesGranted(context: Context): Boolean = Environment.isExternalStorageManager()

    /** 麦克风（运行时权限，Android 6+）。 */
    fun hasRecordAudio(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    /** 通知是否已开启。Android 13+ 需运行时申请 POST_NOTIFICATIONS；低版本由系统默认授予。 */
    fun notificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    /** 是否已加入电池优化白名单（心跳续命前提）。 */
    fun ignoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)

    /** 是否检测到 root（su 可用）。只测一次并缓存，避免每次弹窗/开销。 */
    private var rootChecked = false
    private var rootHas = false
    @Synchronized
    fun rootAvailable(): Boolean {
        if (!rootChecked) {
            rootChecked = true
            rootHas = runCatching {
                Runtime.getRuntime().exec(
                    arrayOf("/system/bin/sh", "-c", "command -v su >/dev/null 2>&1")
                ).waitFor() == 0
            }.getOrDefault(false)
        }
        return rootHas
    }

    /** 通用运行时权限是否已授予。 */
    fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

    /** 使用情况访问权限（可统计/读取应用使用记录）。Android 9+ 需在系统页手动开启。 */
    fun usageAccessGranted(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 29) return true
        return runCatching {
            val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as AppOpsManager
            @Suppress("DEPRECATION")
            val mode = appOps.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS, Process.myUid(), context.packageName
            )
            mode == AppOpsManager.MODE_ALLOWED
        }.getOrDefault(false)
    }

    /** 修改系统设置（WRITE_SETTINGS，需在系统页手动开启）。 */
    fun writeSettingsGranted(context: Context): Boolean = runCatching {
        Settings.System.canWrite(context)
    }.getOrDefault(false)

    /**
     * 通知使用权（"谁来找我了"的消息监听前提）。
     * 用 NotificationManager.isNotificationListenerAccessGranted 查询——系统唯一可靠的判断方式。
     */
    fun notifListenerGranted(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.isNotificationListenerAccessGranted(
            android.content.ComponentName(context, com.y30.app.service.Y30NotifListener::class.java)
        )
    }.getOrDefault(false)

    /**
     * 待申请的"普通权限"（数据类，AI 可读取）清单，剔除已授予者。
     * 存储类按 API 分流：Android 13+ 用媒体分桶，低版本用 READ/WRITE_EXTERNAL_STORAGE。
     */
    fun requestableDangerous(context: Context): List<String> {
        val list = linkedSetOf(
            Manifest.permission.READ_CONTACTS,
            Manifest.permission.READ_CALENDAR,
            Manifest.permission.READ_SMS,
            Manifest.permission.SEND_SMS,
            Manifest.permission.RECEIVE_SMS,
            Manifest.permission.RECEIVE_MMS,
            Manifest.permission.CAMERA,
            Manifest.permission.READ_CALL_LOG,
            Manifest.permission.READ_PHONE_STATE
        )
        if (Build.VERSION.SDK_INT >= 33) {
            list += Manifest.permission.READ_MEDIA_IMAGES
            list += Manifest.permission.READ_MEDIA_VIDEO
            list += Manifest.permission.READ_MEDIA_AUDIO
            list += Manifest.permission.NEARBY_WIFI_DEVICES
        } else {
            list += Manifest.permission.READ_EXTERNAL_STORAGE
            list += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        return list.filter { !hasPermission(context, it) }
    }

    /** 尚未授予的"普通权限"数量（用于一键申请展示）。 */
    fun dangerousMissing(context: Context): Int = requestableDangerous(context).size

    /** 权限常量 → 中文短标签（权限页逐项展示用）。 */
    fun labelOf(permission: String): String = when (permission) {
        Manifest.permission.READ_CONTACTS, Manifest.permission.WRITE_CONTACTS -> "通讯录"
        Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR -> "日历"
        Manifest.permission.READ_SMS, Manifest.permission.SEND_SMS,
        Manifest.permission.RECEIVE_SMS, Manifest.permission.RECEIVE_MMS -> "短信/彩信"
        Manifest.permission.CAMERA -> "摄像头"
        Manifest.permission.READ_CALL_LOG, Manifest.permission.READ_PHONE_STATE -> "通话/电话"
        Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO,
        Manifest.permission.READ_EXTERNAL_STORAGE, Manifest.permission.WRITE_EXTERNAL_STORAGE -> "存储/媒体"
        Manifest.permission.NEARBY_WIFI_DEVICES -> "附近设备/WiFi"
        else -> permission
    }
}