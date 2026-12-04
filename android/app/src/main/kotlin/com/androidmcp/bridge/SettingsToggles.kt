package com.androidmcp.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.provider.Settings
import org.json.JSONObject

/** 可选的特权开关：只有 pm grant WRITE_SECURE_SETTINGS 之后才生效。 */
object SettingsToggles {
    private const val PREFS = "bridge"
    private const val KEY_TIMEOUT = "origScreenTimeout"
    private const val KEY_STAY_ON = "origStayOn"

    fun canWriteSecureSettings(context: Context): Boolean =
        context.checkSelfPermission(Manifest.permission.WRITE_SECURE_SETTINGS) ==
            PackageManager.PERMISSION_GRANTED

    /**
     * 旧版本（≤1.2.1）会改系统的「息屏时间」和「充电时不锁屏」，并把原值存在这里。
     * 现在常亮只靠无障碍悬浮窗，不再动系统设置，所以启动时把旧版本留下的改动还原一次。
     * 只在存在旧键时写，正常机器上是一次空操作。
     */
    fun restoreLegacyWrites(context: Context) {
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!sp.contains(KEY_TIMEOUT) && !sp.contains(KEY_STAY_ON)) return
        if (!canWriteSecureSettings(context)) return
        try {
            if (sp.contains(KEY_TIMEOUT)) {
                Settings.System.putInt(
                    context.contentResolver,
                    Settings.System.SCREEN_OFF_TIMEOUT,
                    sp.getInt(KEY_TIMEOUT, 60_000),
                )
                sp.edit().remove(KEY_TIMEOUT).apply()
            }
            if (sp.contains(KEY_STAY_ON)) {
                Settings.Global.putInt(
                    context.contentResolver,
                    Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                    sp.getInt(KEY_STAY_ON, 0),
                )
                sp.edit().remove(KEY_STAY_ON).apply()
            }
        } catch (ignored: Exception) {
            // 尽力而为：授权被收回时留着旧键，下次启动再试。
        }
    }

    /**
     * USB 调试与无线调试是两个开关：`ADB_ENABLED` 只管 USB，无限调试要看 `adb_wifi_enabled`。
     * 只写前者时 `adb connect` 一定失败，所以两个一起写。
     * 这里是唯一允许写 settings 的工具：它就是这两个开关本身，不属于「替用户改系统设置」。
     */
    fun setAdbEnabled(context: Context, enabled: Boolean): JSONObject {
        val result = JSONObject()
        if (!canWriteSecureSettings(context)) {
            return result.put("ok", false).put("error", "WRITE_SECURE_SETTINGS not granted")
        }
        val value = if (enabled) 1 else 0
        try {
            Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, value)
            Settings.Global.putInt(context.contentResolver, KEY_ADB_WIFI_ENABLED, value)
        } catch (error: SecurityException) {
            return result.put("ok", false).put("error", "SecurityException: ${error.message}")
        }
        val adb = Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, -1)
        val wifi = Settings.Global.getInt(context.contentResolver, KEY_ADB_WIFI_ENABLED, -1)
        return result
            .put("ok", adb == value)
            .put("value", adb)
            .put("wifi", wifi)
            .put("requested", enabled)
    }

    private const val KEY_ADB_WIFI_ENABLED = "adb_wifi_enabled"
}
