package com.androidmcp.bridge

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject

/**
 * 权限模型的唯一事实来源：PC 能申请哪些能力、是否必需、系统允许用什么方式获得。
 *
 * ```
 * category  required  没有它桥就没法用 -> 启动门
 *           optional  能增强体验，缺了可降级
 *           guide     需要用户去系统里拨的开关；从不阻塞
 * how       automatic      普通权限 / manifest，随 APK 安装生效
 *           system_dialog  运行时弹框（通知、电池、投屏）
 *           manual         要用户自己打开的设置页
 *           none           无需申请
 * ```
 */
object Permissions {
    const val ACCESSIBILITY = "accessibility"
    const val SCREENSHOT = "screenshot"
    const val POST_NOTIFICATIONS = "post_notifications"
    const val BATTERY = "battery_optimization"
    const val NOTIFICATION_LISTENER = "notification_listener"
    const val OVERLAY = "overlay"
    const val AUDIO_MUTE = "audio_mute"
    const val ADB_WIRELESS = "adb_wireless"
    const val DEVELOPER_OPTIONS = "developer_options"
    const val ADB_PAIRING = "adb_pairing"

    const val GATE_OPEN = "open"
    const val GATE_LOCKED = "locked"

    private val ALL = arrayOf(
        ACCESSIBILITY, SCREENSHOT, POST_NOTIFICATIONS, BATTERY,
        NOTIFICATION_LISTENER, OVERLAY, AUDIO_MUTE,
        ADB_WIRELESS, DEVELOPER_OPTIONS, ADB_PAIRING,
    )

    fun all(): Array<String> = ALL.clone()

    fun isKnown(permission: String?): Boolean = ALL.contains(permission)

    fun category(permission: String): String = when (permission) {
        ACCESSIBILITY -> "required"
        ADB_WIRELESS, DEVELOPER_OPTIONS, ADB_PAIRING -> "guide"
        else -> "optional"
    }

    fun how(permission: String): String = when (permission) {
        ACCESSIBILITY, NOTIFICATION_LISTENER, OVERLAY -> "manual"
        POST_NOTIFICATIONS, BATTERY -> "system_dialog"
        // 截屏跟着无障碍服务走，不需要单独申请。
        SCREENSHOT -> "none"
        AUDIO_MUTE -> "automatic"
        ADB_WIRELESS, DEVELOPER_OPTIONS, ADB_PAIRING -> "manual"
        else -> "none"
    }

    fun label(permission: String): String = when (permission) {
        ACCESSIBILITY -> "无障碍服务"
        SCREENSHOT -> "截屏"
        POST_NOTIFICATIONS -> "显示通知"
        BATTERY -> "忽略电池优化"
        NOTIFICATION_LISTENER -> "通知使用权"
        OVERLAY -> "悬浮窗"
        AUDIO_MUTE -> "媒体静音"
        ADB_WIRELESS -> "无线调试开关"
        DEVELOPER_OPTIONS -> "开发者选项"
        ADB_PAIRING -> "无线调试配对码"
        else -> permission
    }

    /** 显示在勾选框旁边，让用户知道交出去的是什么。 */
    fun risk(permission: String): String = when (permission) {
        ACCESSIBILITY -> "可读取界面内容并代替你点击、滑动"
        SCREENSHOT -> "可查看你屏幕上的全部内容"
        NOTIFICATION_LISTENER -> "可读取所有应用的通知内容"
        OVERLAY -> "可在其他应用之上显示窗口"
        ADB_WIRELESS -> "开启后同一局域网的电脑可调试本机"
        ADB_PAIRING -> "会把配对码交给请求方"
        else -> ""
    }

    /**
     * 无障碍服务是否已在系统设置里被勾选（不代表进程已经连上）。
     * 升级/重装后服务要重新绑定，这段时间 [granted] 会是 false，
     * 界面据此区分「没授权」和「正在重连」。
     */
    fun accessibilityEnabled(context: Context?): Boolean {
        if (context == null) return false
        val expected = context.packageName + "/" + BridgeAccessibilityService::class.java.name
        val enabled = Settings.Secure.getString(
            context.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        )
        if (enabled.isNullOrEmpty()) return false
        return enabled.split(":").any { expected.equals(it.trim(), ignoreCase = true) }
    }

    fun granted(context: Context?, permission: String): Boolean {
        if (context == null) return false
        return when (permission) {
            ACCESSIBILITY -> BridgeAccessibilityService.get() != null
            SCREENSHOT -> BridgeAccessibilityService.get()?.canTakeScreenshot() == true
            POST_NOTIFICATIONS -> notificationsEnabled(context)
            BATTERY -> {
                val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                power?.isIgnoringBatteryOptimizations(context.packageName) == true
            }
            NOTIFICATION_LISTENER -> listenerEnabled(context) || NotificationRelayService.isConnected()
            OVERLAY -> Settings.canDrawOverlays(context)
            AUDIO_MUTE ->
                context.checkSelfPermission(Manifest.permission.MODIFY_AUDIO_SETTINGS) ==
                    PackageManager.PERMISSION_GRANTED
            // 无线调试只有全局 adb 开关也开着才对 PC 有用：
            // adb_enabled 关掉后 adb_wifi_enabled 仍是 1，但 adbd 已经没了。
            ADB_WIRELESS ->
                settingInt(context, "adb_enabled") == 1 && settingInt(context, "adb_wifi_enabled") == 1
            DEVELOPER_OPTIONS -> settingInt(context, "development_settings_enabled") == 1
            else -> false
        }
    }

    private fun notificationsEnabled(context: Context): Boolean {
        if (Build.VERSION.SDK_INT < 24) return true
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        return manager?.areNotificationsEnabled() == true
    }

    private fun listenerEnabled(context: Context): Boolean = try {
        val flat = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners",
        )
        flat != null && flat.contains(context.packageName)
    } catch (ignored: Exception) {
        false
    }

    private fun settingInt(context: Context, key: String): Int = try {
        Settings.Global.getInt(context.contentResolver, key, 0)
    } catch (ignored: Exception) {
        -1
    }

    fun describe(context: Context?, permission: String): JSONObject = JSONObject()
        .put("permission", permission)
        .put("label", label(permission))
        .put("category", category(permission))
        .put("how", how(permission))
        .put("granted", granted(context, permission))
        .put("risk", risk(permission))

    /** GET /v1/permissions 与 App 启动门用的完整快照。 */
    @Throws(Exception::class)
    fun snapshot(context: Context?): JSONObject {
        val items = JSONArray()
        for (permission in ALL) items.put(describe(context, permission))
        return JSONObject()
            .put("ok", true)
            .put("gate", gate(context))
            .put("items", items)
    }

    /** 唯一硬门槛：没有无障碍服务就没有驱动。 */
    fun gate(context: Context?): String =
        if (granted(context, ACCESSIBILITY)) GATE_OPEN else GATE_LOCKED
}
