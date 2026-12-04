package com.androidmcp.bridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import java.io.IOException

/** App 退到后台时维持 HTTP 服务与设备发现。 */
class BridgeService : Service() {
    private var server: HttpBridge? = null
    private var discovery: Discovery? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var screenLock: PowerManager.WakeLock? = null

    /**
     * 常亮只做两件事，都不写系统设置：
     * 1) 短暂 SCREEN_BRIGHT 唤醒锁把屏幕点亮（厂商会释放长持锁，不能靠它守屏）；
     * 2) 无障碍悬浮窗带 FLAG_KEEP_SCREEN_ON 持续守屏。
     *
     * 进程被杀 → 悬浮窗随服务一起消失 → 屏幕恢复按系统「息屏时间」自动锁屏。
     */
    @Suppress("DEPRECATION")
    private fun applyKeepAwake() {
        val power = getSystemService(POWER_SERVICE) as? PowerManager ?: return
        val enabled = Prefs.keepAwake(this)
        val service = BridgeAccessibilityService.get()
        Log.i(TAG, "applyKeepAwake enabled=$enabled service=${service != null}")
        if (enabled) {
            if (screenLock == null) {
                screenLock = power.newWakeLock(
                    PowerManager.SCREEN_BRIGHT_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                    "androidmcp:screen",
                ).apply { setReferenceCounted(false) }
            }
            if (screenLock?.isHeld == false) {
                // 短暂持有只为点亮屏幕，常亮交给下面的悬浮窗。
                screenLock?.acquire(10_000L)
            }
            service?.setKeepScreenOn(true)
        } else {
            if (screenLock?.isHeld == true) screenLock?.release()
            service?.setKeepScreenOn(false)
        }
    }

    override fun onCreate() {
        super.onCreate()
        running = true
        instance = this
        createChannel()
        startForeground(NOTIFICATION_ID, notification())

        val power = getSystemService(POWER_SERVICE) as? PowerManager
        if (power != null) {
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "androidmcp:service").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
        // 旧版本改过系统「息屏时间 / 充电常亮」，这里还原一次；此后不再碰这两项。
        SettingsToggles.restoreLegacyWrites(this)
        applyKeepAwake()

        val port = Prefs.port(this)
        val http = HttpBridge(this, port)
        server = http
        try {
            http.start()
            serverInstance = http
        } catch (error: IOException) {
            Log.e(TAG, "cannot bind port $port", error)
        }
        discovery = Discovery(this, port).also { it.start() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        running = false
        instance = null
        discovery?.stop()
        server?.stop()
        serverInstance = null
        // 停桥即撤掉常亮窗口，别等进程被回收。
        BridgeAccessibilityService.get()?.setKeepScreenOn(false)
        if (wakeLock?.isHeld == true) wakeLock?.release()
        if (screenLock?.isHeld == true) screenLock?.release()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            getString(R.string.channel_name),
            NotificationManager.IMPORTANCE_LOW,
        ).apply { description = getString(R.string.channel_description) }
        (getSystemService(NOTIFICATION_SERVICE) as? NotificationManager)
            ?.createNotificationChannel(channel)
    }

    private fun notification(): Notification {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.notification_title))
            .setContentText(getString(R.string.notification_text, Prefs.port(this)))
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val TAG = "AndroidMcpBridge"
        private const val CHANNEL_ID = "bridge"
        private const val NOTIFICATION_ID = 41

        @Volatile
        var running: Boolean = false

        @Volatile
        var serverInstance: HttpBridge? = null

        @Volatile
        var instance: BridgeService? = null
            private set

        /** 从界面或 HTTP 端点切换「保持亮屏」。 */
        @JvmStatic
        fun setKeepAwake(context: Context, enabled: Boolean) {
            Prefs.setKeepAwake(context, enabled)
            instance?.applyKeepAwake()
        }

        @JvmStatic
        fun start(context: Context) {
            context.startForegroundService(Intent(context, BridgeService::class.java))
        }

        @JvmStatic
        fun stop(context: Context) {
            context.stopService(Intent(context, BridgeService::class.java))
        }
    }
}
