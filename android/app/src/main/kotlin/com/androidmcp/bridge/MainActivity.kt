package com.androidmcp.bridge

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.androidmcp.bridge.ui.MainActions
import com.androidmcp.bridge.ui.MainScreen
import com.androidmcp.bridge.ui.MainUi
import com.androidmcp.bridge.ui.PairedDeviceRow
import com.androidmcp.bridge.ui.PermissionLine
import com.androidmcp.bridge.ui.theme.BridgeTheme
import kotlinx.coroutines.delay
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private var uiState by mutableStateOf(
        MainUi(
            gateOpen = false,
            serviceRunning = false,
            address = "",
            port = 8765,
            a11yConnected = false,
            a11yReconnecting = false,
            token = "",
            muted = false,
            keepAwake = false,
            smsEnabled = false,
            permissions = emptyList(),
            selfTest = null,
            deviceLine = "",
            screenLine = "",
            screenState = "",
            appVersion = "",
            paired = emptyList(),
        ),
    )
    private var selfTestReport by mutableStateOf<String?>(null)

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    private val smsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (!granted) {
                Prefs.setSmsEnabled(this, false)
                toast("未授予短信权限，已关闭短信读取")
            }
            refresh()
        }

    /** 权限页里点「申请」走的统一运行时授权入口（短信、通知、应用列表共用）。 */
    private val runtimeLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        BridgeService.start(this)
        askForNotifications()
        refresh()
        setContent {
            BridgeTheme {
                LaunchedEffect(Unit) {
                    while (true) {
                        refresh()
                        delay(2000)
                    }
                }
                MainScreen(uiState, actions())
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refresh()
    }

    @Composable
    private fun actions(): MainActions = MainActions(
        openAccessibility = {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        },
        requestPermission = { permission -> requestPermission(permission) },
        copyToken = { copyToken() },
        rotateToken = {
            BridgeService.serverInstance?.rotateToken() ?: Prefs.rotateToken(this)
            refresh()
            toast("令牌已轮换，记得更新 PC 侧 ANDROID_BRIDGE_TOKEN")
        },
        startBridge = {
            BridgeService.start(this)
            refresh()
            toast("桥服务已启动")
        },
        stopBridge = {
            BridgeService.stop(this)
            refresh()
        },
        selfTest = { runSelfTest() },
        toggleMute = {
            try {
                AudioControl.apply(this, !AudioControl.muted(this))
            } catch (error: Exception) {
                toast("静音失败：${error.message}")
            }
            refresh()
        },
        toggleKeepAwake = {
            val next = !Prefs.keepAwake(this)
            BridgeService.setKeepAwake(this, next)
            refresh()
            toast(if (next) "已开启常亮" else "已关闭常亮")
        },
        toggleSms = { enabled ->
            if (!enabled) {
                Prefs.setSmsEnabled(this, false)
                refresh()
                toast("已关闭短信读取")
            } else if (Permissions.granted(this, Permissions.SMS)) {
                Prefs.setSmsEnabled(this, true)
                refresh()
                toast("已开启短信读取")
            } else {
                // 先记下意图，再走系统授权；被拒时回调里回滚，开关不会假装已开。
                Prefs.setSmsEnabled(this, true)
                smsLauncher.launch(android.Manifest.permission.READ_SMS)
                refresh()
            }
        },
        revokePaired = { entryId ->
            val removed = Prefs.removePaired(this, entryId)
            refresh()
            toast(if (removed) "已撤销，那台电脑需要重新配对" else "这条记录已经不在了")
        },
        revokeAllPaired = {
            val count = Prefs.paired(this).size
            Prefs.clearPaired(this)
            refresh()
            toast("已清空 $count 台已配对的电脑")
        },
    )

    private fun versionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (ignored: Exception) {
        ""
    }

    private fun refresh() {
        val service = BridgeAccessibilityService.get()
        val size = service?.screenSize()
        val power = getSystemService(Context.POWER_SERVICE) as? android.os.PowerManager
        val keyguard = getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
        val width = size?.get(0) ?: 0
        val height = size?.get(1) ?: 0
        uiState = MainUi(
            gateOpen = Permissions.gate(this) == Permissions.GATE_OPEN,
            serviceRunning = BridgeService.running,
            address = Discovery.localAddress() ?: "无局域网地址",
            port = Prefs.port(this),
            a11yConnected = service != null,
            a11yReconnecting = Permissions.accessibilityEnabled(this) && service == null,
            token = Prefs.token(this),
            muted = AudioControl.muted(this),
            keepAwake = Prefs.keepAwake(this),
            smsEnabled = Prefs.smsEnabled(this),
            permissions = Permissions.all().map {
                PermissionLine(
                    id = it,
                    label = Permissions.label(it),
                    granted = Permissions.granted(this, it),
                    scope = Permissions.scope(it),
                )
            },
            selfTest = selfTestReport,
            deviceLine = "${Build.MODEL ?: "未知机型"} · Android ${Build.VERSION.RELEASE}",
            appVersion = versionName(),
            screenLine = if (width > 0) {
                "${width}×${height} · ${if (width > height) "横屏" else "竖屏"}"
            } else {
                "尚未读取（需要无障碍服务）"
            },
            screenState = buildString {
                append(if (power?.isInteractive == true) "亮屏" else "息屏")
                if (keyguard?.isKeyguardLocked == true) append(" · 已锁")
            },
            paired = Prefs.paired(this).map { entry ->
                PairedDeviceRow(
                    entryId = entry.entryId,
                    title = entry.clientName.ifBlank { entry.clientId },
                    detail = listOf(
                        entry.clientId,
                        entry.ipLast.ifBlank { entry.ipFirst },
                        formatStamp(entry.lastSeen),
                    ).filter { it.isNotBlank() }.joinToString(" · "),
                )
            },
        )
    }

    /** 列表里只放「几号几点」，年份对撤销决策没用。 */
    private fun formatStamp(millis: Long): String = try {
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(millis))
    } catch (ignored: Exception) {
        ""
    }

    /**
     * 权限页右侧的动作：本机权限里能弹系统框的优先弹框，不能的跳系统设置页。
     * PC 侧能力不在这里处理——它们只能由 /v1/permission/request 触发。
     */
    private fun requestPermission(permission: String) {
        when (permission) {
            Permissions.ACCESSIBILITY -> startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            Permissions.SMS -> runtimeLauncher.launch(android.Manifest.permission.READ_SMS)
            Permissions.POST_NOTIFICATIONS -> {
                if (Build.VERSION.SDK_INT >= 33) {
                    runtimeLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                } else {
                    toast("当前系统版本安装即生效")
                }
            }
            Permissions.APP_LIST -> {
                val extra = Permissions.appListPermission(this)
                if (extra == null) {
                    toast("这台机器不需要额外授权")
                } else {
                    runtimeLauncher.launch(extra)
                }
            }
            Permissions.FILE_ACCESS -> {
                if (Build.VERSION.SDK_INT >= 30) {
                    openSettings(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION)
                } else {
                    runtimeLauncher.launch(android.Manifest.permission.READ_EXTERNAL_STORAGE)
                }
            }
            Permissions.USAGE_STATS -> startActivity(Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS))
            Permissions.INSTALL_PACKAGES -> openSettings(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
            Permissions.DND -> startActivity(Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS))
            Permissions.BATTERY -> openSettings(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
            Permissions.NOTIFICATION_LISTENER ->
                startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
            Permissions.OVERLAY -> openSettings(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
            else -> toast("这个权限随无障碍服务或安装自动生效")
        }
    }

    private fun openSettings(action: String) {
        try {
            startActivity(Intent(action, Uri.parse("package:$packageName")))
        } catch (error: Exception) {
            toast("系统里没有这个设置入口")
        }
    }

    private fun copyToken() {        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
        clipboard.setPrimaryClip(ClipData.newPlainText("AndroidMcpBridge token", Prefs.token(this)))
        toast("令牌已复制")
    }

    private fun runSelfTest() {
        selfTestReport = "正在自检…"
        Thread {
            val report = StringBuilder()
            val service = BridgeAccessibilityService.get()
            if (service == null) {
                report.append("无障碍：未连接\n")
            } else {
                try {
                    val dump: JSONObject = service.dump()
                    report.append("界面树：${dump.optInt("nodeCount")} 个节点，包名 ${dump.optString("package")}\n")
                } catch (error: Exception) {
                    report.append("界面树读取失败：${error.message}\n")
                }
                try {
                    val png = service.screenshot()
                    report.append("截图：${png.size} 字节\n")
                } catch (error: Exception) {
                    report.append("截图失败：${error.message}\n")
                }
            }
            report.append("通知读取：${if (NotificationRelayService.isConnected()) "可用" else "未授予"}\n")
            val text = report.toString()
            runOnUiThread {
                selfTestReport = text
                refresh()
            }
        }.start()
    }

    private fun askForNotifications() {
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
