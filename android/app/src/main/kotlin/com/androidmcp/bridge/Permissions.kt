package com.androidmcp.bridge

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
    const val APP_LIST = "app_list"
    const val FILE_ACCESS = "file_access"
    const val USAGE_STATS = "usage_stats"
    const val INSTALL_PACKAGES = "install_packages"
    const val DND = "do_not_disturb"
    const val SMS = "sms"
    const val POST_NOTIFICATIONS = "post_notifications"
    const val BATTERY = "battery_optimization"
    const val NOTIFICATION_LISTENER = "notification_listener"
    const val OVERLAY = "overlay"
    const val AUDIO_MUTE = "audio_mute"
    const val ADB_WIRELESS = "adb_wireless"
    const val DEVELOPER_OPTIONS = "developer_options"
    const val ADB_PAIRING = "adb_pairing"

    /** 小米「获取应用列表」运行时权限，仅 MIUI 13+/HyperOS 存在。 */
    private const val MIUI_APP_LIST_PERMISSION = "com.android.permission.GET_INSTALLED_APPS"
    private const val MIUI_PERMISSION_OWNER = "com.lbe.security.miui"

    const val GATE_OPEN = "open"
    const val GATE_LOCKED = "locked"

    private val ALL = arrayOf(
        ACCESSIBILITY, SCREENSHOT, APP_LIST, FILE_ACCESS, USAGE_STATS, INSTALL_PACKAGES, DND, SMS,
        POST_NOTIFICATIONS, BATTERY,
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

    /**
     * 授权的两个方向，决定界面把动作放在哪一侧。
     *
     * ```
     * local  手机上的 App 权限：用户自己就能授，未授予时给「申请 / 去设置」
     * pc     桥替电脑执行的能力（开 adb、交配对码）：只能由 PC 发
     *        /v1/permission/request 触发，手机端确认，界面不提供主动授予
     * ```
     */
    fun scope(permission: String): String = when (permission) {
        ADB_WIRELESS, ADB_PAIRING, DEVELOPER_OPTIONS -> SCOPE_PC
        else -> SCOPE_LOCAL
    }

    const val SCOPE_LOCAL = "local"
    const val SCOPE_PC = "pc"

    fun how(permission: String): String = when (permission) {
        ACCESSIBILITY, NOTIFICATION_LISTENER, OVERLAY -> "manual"
        FILE_ACCESS, USAGE_STATS, INSTALL_PACKAGES, DND -> "manual"
        SMS -> "system_dialog"
        POST_NOTIFICATIONS, BATTERY -> "system_dialog"
        // 截屏跟着无障碍服务走，不需要单独申请。
        SCREENSHOT -> "none"
        // QUERY_ALL_PACKAGES 在清单里声明，安装即得、不弹框；小米/HyperOS 另有一次
        // 「获取应用列表」系统弹框，用户总共只会看到这一次，见 [appListPermission]。
        APP_LIST -> "automatic"
        AUDIO_MUTE -> "automatic"
        ADB_WIRELESS, DEVELOPER_OPTIONS, ADB_PAIRING -> "manual"
        else -> "none"
    }

    fun label(permission: String): String = when (permission) {
        ACCESSIBILITY -> "无障碍服务"
        SCREENSHOT -> "截屏"
        APP_LIST -> "读取应用列表"
        FILE_ACCESS -> "文件存储访问"
        USAGE_STATS -> "使用情况访问"
        INSTALL_PACKAGES -> "安装应用"
        DND -> "勿扰模式"
        SMS -> "读取短信"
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

    /** 显示在能力行下方，讲清「开了这个，PC 能做什么」，不重复获取方式。 */
    fun risk(permission: String): String = when (permission) {
        ACCESSIBILITY -> "可读取界面内容并代替你点击、滑动"
        SCREENSHOT -> "可查看你屏幕上的全部内容"
        APP_LIST -> "可看到本机装了哪些应用"
        FILE_ACCESS -> "可读写共享存储里的文件（截图、安装包、导出数据）"
        USAGE_STATS -> "可查看各应用的使用时长与最近前台应用"
        INSTALL_PACKAGES -> "可从本机文件或链接安装 APK"
        DND -> "可开关勿扰模式，静音通知与来电响铃"
        SMS -> "可读取短信内容（含验证码）"
        POST_NOTIFICATIONS -> "桥的前台服务通知才可见，否则被系统隐掉、看不出它在跑"
        BATTERY -> "系统不会在后台杀掉桥，长任务不会中途断"
        NOTIFICATION_LISTENER -> "可读取所有应用的通知内容"
        OVERLAY -> "可在其他应用之上显示窗口（PC 发起的审批页靠它弹出来）"
        AUDIO_MUTE -> "可把媒体音量静到 0，PC 跑播放类任务时不出声"
        ADB_WIRELESS -> "开启后同一局域网的电脑可调试本机"
        ADB_PAIRING -> "会把配对码交给请求方"
        DEVELOPER_OPTIONS -> "开发者总开关；关掉后无线调试与配对都用不了"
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
            // QUERY_ALL_PACKAGES 是安装即得的普通权限；小米另叠了一层运行时权限。
            APP_LIST -> appListGranted(context)
            FILE_ACCESS -> if (Build.VERSION.SDK_INT >= 30) {
                Environment.isExternalStorageManager()
            } else {
                context.checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE) ==
                    PackageManager.PERMISSION_GRANTED
            }
            USAGE_STATS -> usageStatsEnabled(context)
            INSTALL_PACKAGES -> context.packageManager.canRequestPackageInstalls()
            DND -> notificationPolicyEnabled(context)
            SMS ->
                context.checkSelfPermission(Manifest.permission.READ_SMS) ==
                    PackageManager.PERMISSION_GRANTED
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

    /** 使用情况的授权在 AppOps 里，不在运行时权限清单里。 */
    private fun usageStatsEnabled(context: Context): Boolean {
        val appOps = context.getSystemService(Context.APP_OPS_SERVICE) as? AppOpsManager ?: return false
        return try {
            val mode = appOps.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                Process.myUid(),
                context.packageName,
            )
            mode == AppOpsManager.MODE_ALLOWED
        } catch (ignored: Exception) {
            false
        }
    }

    private fun notificationPolicyEnabled(context: Context): Boolean {
        val manager = context.getSystemService(Context.NOTIFICATION_SERVICE) as? NotificationManager
        return manager?.isNotificationPolicyAccessGranted == true
    }

    /**
     * 小米（MIUI 13+/HyperOS）给 [APP_LIST] 加的系统运行时权限：系统里叫「获取应用列表」，
     * 定义在 com.lbe.security.miui 里。没授权时 `getInstalledApplications` 只返回调用方自己，
     * 表现为 `/v1/apps` 永远 count=1。
     *
     * 清单里的 QUERY_ALL_PACKAGES 是包可见性声明，安装即生效、不弹框；所以用户在这台机器上
     * 只会看到「获取应用列表」这一次授权，不是两次。
     *
     * 返回 null 表示这台机器没有这层管控（非小米 / 老版本），此时 QUERY_ALL_PACKAGES 就是全部。
     */
    fun appListPermission(context: Context): String? = try {
        val info = context.packageManager.getPermissionInfo(MIUI_APP_LIST_PERMISSION, 0)
        if (info.packageName == MIUI_PERMISSION_OWNER) MIUI_APP_LIST_PERMISSION else null
    } catch (ignored: Exception) {
        null
    }

    private fun appListGranted(context: Context): Boolean {
        val permission = appListPermission(context) ?: return true
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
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
        .put("scope", scope(permission))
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
