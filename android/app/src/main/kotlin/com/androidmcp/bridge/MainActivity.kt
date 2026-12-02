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
            notificationAccess = false,
            secureSettings = false,
            screenshotAvailable = false,
            missingRequired = 0,
            token = "",
            muted = false,
            keepAwake = false,
            smsEnabled = false,
            permissions = emptyList(),
            selfTest = null,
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
        recheck = {
            refresh()
            toast(if (uiState.gateOpen) "已就绪" else "仍然缺少无障碍服务")
        },
        copyToken = { copyToken() },
        rotateToken = {
            BridgeService.serverInstance?.rotateToken() ?: Prefs.rotateToken(this)
            refresh()
            toast("令牌已轮换，记得更新 PC 侧 ANDROID_BRIDGE_TOKEN")
        },
        toggleMute = {
            try {
                AudioControl.apply(this, !AudioControl.muted(this))
            } catch (error: Exception) {
                toast("静音失败：${error.message}")
            }
            refresh()
        },
        openNotificationAccess = {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        },
        openOverlay = {
            startActivity(
                Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:$packageName"),
                ),
            )
        },
        openDeveloperOptions = {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        },
        openBattery = {
            try {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName"),
                    ),
                )
            } catch (error: Exception) {
                toast("无法打开电池优化设置")
            }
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
        selfTest = { runSelfTest() },
        stopBridge = {
            BridgeService.stop(this)
            refresh()
        },
    )

    private fun refresh() {
        uiState = MainUi(
            gateOpen = Permissions.gate(this) == Permissions.GATE_OPEN,
            serviceRunning = BridgeService.running,
            address = Discovery.localAddress() ?: "无局域网地址",
            port = Prefs.port(this),
            a11yConnected = BridgeAccessibilityService.get() != null,
            notificationAccess = Permissions.granted(this, Permissions.NOTIFICATION_LISTENER),
            secureSettings = SettingsToggles.canWriteSecureSettings(this),
            screenshotAvailable = Build.VERSION.SDK_INT >= 30 &&
                (BridgeAccessibilityService.get()?.canTakeScreenshot() == true),
            missingRequired = Permissions.all().count {
                Permissions.category(it) == "required" && !Permissions.granted(this, it)
            },
            token = Prefs.token(this),
            muted = AudioControl.muted(this),
            keepAwake = Prefs.keepAwake(this),
            smsEnabled = Prefs.smsEnabled(this),
            permissions = Permissions.all().map {
                PermissionLine(id = it, label = Permissions.label(it), granted = Permissions.granted(this, it))
            },
            selfTest = selfTestReport,
            a11yReconnecting = Permissions.accessibilityEnabled(this) &&
                BridgeAccessibilityService.get() == null,
        )
    }

    private fun copyToken() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return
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
