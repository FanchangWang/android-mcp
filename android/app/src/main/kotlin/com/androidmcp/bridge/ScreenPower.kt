package com.androidmcp.bridge

import android.content.Context
import android.os.PowerManager

/**
 * 唤醒屏幕，不依赖无障碍。
 *
 * 无障碍服务在屏幕熄灭、被 force-stop 之后可能断开，这时如果唤醒也走无障碍，
 * 手机就变成「既点不亮、也连不上 adb」的死局（实测出现过）。唤醒只是点亮屏幕，
 * 用一次短时唤醒锁就够，普通前台服务有 WAKE_LOCK 权限即可。
 */
object ScreenPower {
    private const val TAG_NAME = "androidmcp:wake"
    private const val TIMEOUT_MS = 10_000L

    @Suppress("DEPRECATION")
    fun wake(context: Context): Boolean {
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        if (power.isInteractive) return true
        power.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            TAG_NAME,
        ).apply { setReferenceCounted(false) }.acquire(TIMEOUT_MS)
        return true
    }
}