package com.yoruprism.app.ui.settings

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
import com.yoruprism.app.service.YoruPrismAccessibilityService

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
        val ours = context.packageName + "/" + YoruPrismAccessibilityService::class.java.name
        return services.split(':').any { it.equals(ours, ignoreCase = true) }
    }

    fun overlayGranted(context: Context): Boolean = Settings.canDrawOverlays(context)

    fun allFilesGranted(context: Context): Boolean = Environment.isExternalStorageManager()

    fun hasRecordAudio(context: Context): Boolean =
        ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    fun notificationsEnabled(context: Context): Boolean =
        context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    fun ignoringBatteryOptimizations(context: Context): Boolean =
        context.getSystemService(PowerManager::class.java)
            .isIgnoringBatteryOptimizations(context.packageName)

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

    fun hasPermission(context: Context, permission: String): Boolean =
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED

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

    fun writeSettingsGranted(context: Context): Boolean = runCatching {
        Settings.System.canWrite(context)
    }.getOrDefault(false)

    fun notifListenerGranted(context: Context): Boolean = runCatching {
        val nm = context.getSystemService(NotificationManager::class.java)
        nm.isNotificationListenerAccessGranted(
            android.content.ComponentName(context, com.yoruprism.app.service.YoruPrismNotifListener::class.java)
        )
    }.getOrDefault(false)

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

    fun dangerousMissing(context: Context): Int = requestableDangerous(context).size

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
