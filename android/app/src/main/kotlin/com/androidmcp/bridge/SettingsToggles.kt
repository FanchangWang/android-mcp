package com.androidmcp.bridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.BatteryManager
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
     * 拉长息屏时间并让充电时保持亮屏。这两次写入都可能因为没有一次性 pm grant
     * 而失败，所以都是尽力而为；没有授权时 BridgeService 的唤醒锁和悬浮窗仍然兜底。
     */
    fun keepScreenOn(context: Context) {
        if (!canWriteSecureSettings(context)) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        try {
            if (!sp.contains(KEY_TIMEOUT)) {
                val current = Settings.System.getInt(
                    context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 60_000,
                )
                sp.edit().putInt(KEY_TIMEOUT, current).apply()
            }
            Settings.System.putInt(
                context.contentResolver, Settings.System.SCREEN_OFF_TIMEOUT, 1_800_000,
            )
            if (!sp.contains(KEY_STAY_ON)) {
                val current = Settings.Global.getInt(
                    context.contentResolver, Settings.Global.STAY_ON_WHILE_PLUGGED_IN, 0,
                )
                sp.edit().putInt(KEY_STAY_ON, current).apply()
            }
            Settings.Global.putInt(
                context.contentResolver,
                Settings.Global.STAY_ON_WHILE_PLUGGED_IN,
                BatteryManager.BATTERY_PLUGGED_AC or
                    BatteryManager.BATTERY_PLUGGED_USB or
                    BatteryManager.BATTERY_PLUGGED_WIRELESS,
            )
        } catch (ignored: Exception) {
            // 没有 grant 时写 Settings 会抛 SecurityException；唤醒锁仍然有效。
        }
    }

    fun restoreScreen(context: Context) {
        if (!canWriteSecureSettings(context)) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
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
            // 尽力而为：手机可能已经把授权收回。
        }
    }

    fun setAdbEnabled(context: Context, enabled: Boolean): JSONObject {
        val result = JSONObject()
        if (!canWriteSecureSettings(context)) {
            return result.put("ok", false).put("error", "WRITE_SECURE_SETTINGS not granted")
        }
        val value = if (enabled) 1 else 0
        try {
            Settings.Global.putInt(context.contentResolver, Settings.Global.ADB_ENABLED, value)
        } catch (error: SecurityException) {
            return result.put("ok", false).put("error", "SecurityException: ${error.message}")
        }
        val current = Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, -1)
        return result
            .put("ok", current == value)
            .put("value", current)
            .put("requested", enabled)
    }
}
