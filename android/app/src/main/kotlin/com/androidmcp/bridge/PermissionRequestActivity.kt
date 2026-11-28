package com.androidmcp.bridge

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.androidmcp.bridge.ui.PromptItem
import com.androidmcp.bridge.ui.PromptScreen
import com.androidmcp.bridge.ui.PromptUi
import com.androidmcp.bridge.ui.theme.BridgeTheme
import org.json.JSONArray
import org.json.JSONObject

/**
 * One prompt for a whole batch of PC permission requests. A single item gets a
 * plain 同意 / 拒绝 pair; a batch keeps checkboxes. While a settings screen is
 * open the prompt polls the target permission and the foreground package, so
 * coming back without granting closes the item immediately instead of waiting
 * out a timeout.
 */
class PermissionRequestActivity : ComponentActivity() {

    companion object {
        private const val EXTRA_ID = "request_id"
        private const val TICK_MS = 700L
        private const val MAX_POLLS = 120
        private const val PAIR_TICK_MS = 900L
        private const val PAIR_TIMEOUT_MS = 90_000L
        private const val MAX_PAIR_SCROLLS = 10
        private const val PAIR_RESET_SWIPES = 4
        private const val ROW_MAX_HEIGHT = 520
        private const val ROW_MIN_HEIGHT = 120
        private const val ROW_MAX_WIDTH = 1080
        private val CODE_RE = Regex("""\d{6}""")
        private val ADDRESS_RE = Regex("""\d{1,3}(?:\.\d{1,3}){3}:\d{2,5}""")

        @JvmStatic
        fun show(context: Context, requestId: String) {
            Handler(Looper.getMainLooper()).post {
                val intent = Intent(context, PermissionRequestActivity::class.java)
                    .putExtra(EXTRA_ID, requestId)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                try {
                    context.startActivity(intent)
                } catch (error: Exception) {
                    failedLaunch(requestId)
                }
            }
        }

        private fun failedLaunch(requestId: String) {
            try {
                val results = JSONArray().put(
                    JSONObject()
                        .put("permission", "*")
                        .put("state", "failed_launch")
                        .put("note", "后台无法弹出审批框：请授予悬浮窗，或让 App 保持在前台"),
                )
                PermissionRequests.finish(requestId, results, "failed_launch")
            } catch (ignored: Exception) {
            }
        }
    }

    private var ui by mutableStateOf(PromptUi(client = "", items = emptyList()))
    private var requestId: String = ""
    private val items = mutableListOf<PromptItem>()
    private val results = mutableListOf<JSONObject>()
    private val queue = mutableListOf<String>()
    private var cursor = 0
    private var finished = false
    private var waitingManual: String? = null
    private var manualPolls = 0
    private var seenSettings = false
    private var settingsPackage: String? = null
    private var backTicks = 0

    // adb 配对码：跳无线调试页 → 代点两下 → 读弹窗里的 6 位码与端口
    private var pairDeadline = 0L
    private var pairClickedWireless = false
    private var pairClickedCodeItem = false
    private var pairScrolls = 0
    private var pairResetSwipes = 0
    private var pairToggleTaps = 0
    private var lastToggleAt = 0L

    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() = pollWaiting()
    }
    private val pairTick = object : Runnable {
        override fun run() = pollPair()
    }
    private val wirelessTick = object : Runnable {
        override fun run() = pollWireless()
    }

    private val notificationLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (finished) return@registerForActivityResult
            addResult(
                Permissions.POST_NOTIFICATIONS,
                if (granted) "granted" else "denied_system",
                if (granted) "" else "系统弹框被拒绝",
            )
            cursor++
            advance()
        }

    /** 短信是运行时权限（READ_SMS），只能走系统弹框。 */
    private val smsLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (finished) return@registerForActivityResult
            addResult(
                Permissions.SMS,
                if (granted) "granted" else "denied_system",
                if (granted) "" else "系统弹框被拒绝",
            )
            cursor++
            advance()
        }

    /** 小米的「获取应用列表」也是运行时权限，系统弹框和 READ_SMS 同一套流程。 */
    private val appListLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
            if (finished) return@registerForActivityResult
            addResult(
                Permissions.APP_LIST,
                if (granted) "granted" else "denied_system",
                if (granted) "" else "系统弹框被拒绝；应用清单只会剩自己",
            )
            cursor++
            advance()
        }

    private val batteryLauncher =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            if (finished) return@registerForActivityResult
            val ok = Permissions.granted(this, Permissions.BATTERY)
            addResult(
                Permissions.BATTERY,
                if (ok) "granted" else "denied_system",
                if (ok) "厂商耗电页已选无限制" else "厂商耗电页未选无限制",
            )
            advance()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        requestId = intent?.getStringExtra(EXTRA_ID).orEmpty()
        val record = if (requestId.isEmpty()) null else PermissionRequests.record(requestId)
        if (record == null) {
            Toast.makeText(this, "请求不存在或已过期", Toast.LENGTH_SHORT).show()
            finished = true
            finish()
            return
        }
        val jsonItems = record.optJSONArray("items")
        for (i in 0 until (jsonItems?.length() ?: 0)) {
            val item = jsonItems?.optJSONObject(i) ?: continue
            val permission = item.optString("permission", "")
            if (permission.isEmpty()) continue
            items += PromptItem(
                id = permission,
                reason = item.optString("reason", ""),
                granted = Permissions.granted(this, permission),
            )
        }
        ui = PromptUi(client = record.optString("client", "unknown"), items = items)
        if (items.isNotEmpty() && items.all { it.granted }) {
            items.forEach { addResult(it.id, "granted", "already granted") }
            complete("finished")
            return
        }
        setContent {
            BridgeTheme {
                PromptScreen(
                    ui = ui,
                    onApprove = { selected -> approve(selected) },
                    onDenyAll = { denyAll() },
                    onCancelWaiting = { cancelWaiting() },
                )
            }
        }
    }

    private fun approve(selected: Set<String>) {
        queue.clear()
        items.forEach { if (it.id in selected && !it.granted) queue += it.id }
        if (queue.isEmpty()) {
            Toast.makeText(this, "没有勾选任何权限", Toast.LENGTH_SHORT).show()
            return
        }
        cursor = 0
        advance()
    }

    private fun denyAll() {
        items.forEach {
            addResult(
                it.id,
                if (it.granted) "granted" else "denied_user",
                if (it.granted) "already granted" else "用户拒绝",
            )
        }
        complete("denied_user")
    }

    private fun advance() {
        if (finished) return
        while (cursor < queue.size) {
            val permission = queue[cursor]
            if (Permissions.granted(this, permission)) {
                addResult(permission, "granted", "already granted")
                cursor++
                continue
            }
            when (permission) {
                Permissions.POST_NOTIFICATIONS -> {
                    if (Build.VERSION.SDK_INT >= 33) {
                        notificationLauncher.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                        return
                    }
                    addResult(permission, "granted", "Android 13 以下无需该权限")
                    cursor++
                }

                Permissions.BATTERY -> {
                    cursor++
                    try {
                        batteryLauncher.launch(
                            Intent(
                                Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                                Uri.parse("package:$packageName"),
                            ),
                        )
                    } catch (error: Exception) {
                        addResult(permission, "pending_manual", "无法打开电池优化页")
                        continue
                    }
                    return
                }

                Permissions.SCREENSHOT -> {
                    addResult(permission, "manual_gate", "随无障碍服务一起生效，请先在首页开启无障碍")
                    cursor++
                }

                Permissions.APP_LIST -> {
                    val miui = Permissions.appListPermission(this)
                    if (miui == null) {
                        addResult(permission, "granted", "安装即得（QUERY_ALL_PACKAGES）")
                        cursor++
                    } else {
                        appListLauncher.launch(miui)
                        return
                    }
                }

                Permissions.SMS -> {
                    smsLauncher.launch(android.Manifest.permission.READ_SMS)
                    return
                }

                Permissions.FILE_ACCESS, Permissions.USAGE_STATS,
                Permissions.INSTALL_PACKAGES, Permissions.DND,
                -> {
                    waitForManual(permission, intentFor(permission))
                    return
                }

                Permissions.AUDIO_MUTE -> {
                    addResult(permission, "granted", "安装即得")
                    cursor++
                }

                Permissions.ADB_PAIRING -> {
                    startPairFlow()
                    return
                }

                Permissions.ADB_WIRELESS -> {
                    startWirelessFlow()
                    return
                }

                Permissions.ACCESSIBILITY -> {
                    addResult(permission, "manual_gate", "无障碍是启动硬门槛，请在 App 首页开启")
                    cursor++
                }

                Permissions.NOTIFICATION_LISTENER, Permissions.OVERLAY,
                Permissions.DEVELOPER_OPTIONS,
                -> {
                    waitForManual(permission, intentFor(permission))
                    return
                }

                else -> {
                    addResult(permission, "unsupported", "")
                    cursor++
                }
            }
        }
        complete("finished")
    }

    private fun intentFor(permission: String): Intent = when (permission) {
        Permissions.NOTIFICATION_LISTENER ->
            Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)

        Permissions.OVERLAY ->
            Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName"))

        Permissions.FILE_ACCESS -> if (Build.VERSION.SDK_INT >= 30) {
            Intent(
                Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                Uri.parse("package:$packageName"),
            )
        } else {
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))
        }

        Permissions.USAGE_STATS -> Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)

        Permissions.INSTALL_PACKAGES ->
            Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))

        Permissions.DND -> Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)

        else -> Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
    }

    private fun waitForManual(permission: String, settingsIntent: Intent) {
        waitingManual = permission
        manualPolls = 0
        backTicks = 0
        seenSettings = false
        settingsPackage = null
        ui = ui.copy(waitingLabel = Permissions.label(permission))
        try {
            startActivity(settingsIntent)
        } catch (error: Exception) {
            addResult(permission, "pending_manual", "无法打开系统设置：${error.message}")
            waitingManual = null
            ui = ui.copy(waitingLabel = null)
            cursor++
            advance()
            return
        }
        handler.postDelayed(tick, TICK_MS)
    }

    private fun pollWaiting() {
        if (finished) return
        val permission = waitingManual ?: return
        if (Permissions.granted(this, permission)) {
            conclude(permission, "granted", "系统设置返回：已授予")
            return
        }
        val foreground = BridgeAccessibilityService.get()?.foregroundPackage().orEmpty()
        when {
            foreground.isNotEmpty() && foreground != packageName -> {
                // The settings page (or anything else) is on screen now.
                if (!seenSettings) {
                    seenSettings = true
                    settingsPackage = foreground
                }
                backTicks = 0
            }

            foreground == packageName && seenSettings -> {
                // Back in our own app: two consecutive ticks to ignore transition frames.
                backTicks++
                if (backTicks >= 2) {
                    concludeReturned(permission)
                    return
                }
            }

            settingsPackage != null && foreground.isNotEmpty() &&
                foreground != settingsPackage && foreground != packageName -> {
                backTicks++
                if (backTicks >= 2) {
                    concludeReturned(permission)
                    return
                }
            }
        }
        manualPolls++
        if (manualPolls > MAX_POLLS) {
            concludeReturned(permission, timeout = true)
            return
        }
        handler.postDelayed(tick, TICK_MS)
    }

    private fun concludeReturned(permission: String, timeout: Boolean = false) {
        val guide = permission == Permissions.ADB_WIRELESS || permission == Permissions.DEVELOPER_OPTIONS ||
            permission == Permissions.ADB_PAIRING
        val note = when {
            timeout && guide -> "开关仍关闭，用户可稍后自行开启"
            timeout -> "设置页停留超过 80 秒仍未授权"
            guide -> "返回时开关仍关闭"
            else -> "从系统设置返回，未完成授权"
        }
        conclude(permission, if (guide) "pending_manual" else "denied_user", note)
    }

    // ------------------------------------------------------------ adb 配对码
    /**
     * 跳开发者选项，代点「无线调试」和「使用配对码配对设备」，再从弹窗里读
     * 6 位配对码和配对端口，交给 PC 执行 adb pair。整条链路最多等 90 秒。
     */
    private fun startPairFlow() {
        waitingManual = Permissions.ADB_PAIRING
        pairDeadline = SystemClock.elapsedRealtime() + PAIR_TIMEOUT_MS
        pairClickedWireless = false
        pairClickedCodeItem = false
        pairScrolls = 0
        pairResetSwipes = 0
        ui = ui.copy(waitingLabel = "无线调试配对码")
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (error: Exception) {
            addResult(Permissions.ADB_PAIRING, "pending_manual", "无法打开开发者选项：${error.message}")
            waitingManual = null
            ui = ui.copy(waitingLabel = null)
            cursor++
            advance()
            return
        }
        handler.postDelayed(pairTick, PAIR_TICK_MS)
    }

    // ------------------------------------------------------------ 无线调试开关
    /** 判开发者选项里的开关是否已打开（adb_wifi_enabled / adb_enabled）。 */
    private fun wirelessOn(): Boolean =
        readGlobalInt("adb_wifi_enabled") == 1 && readGlobalInt("adb_enabled") == 1

    private fun readGlobalInt(key: String): Int = try {
        Settings.Global.getInt(contentResolver, key, 0)
    } catch (error: Exception) {
        0
    }

    /**
     * 「开发者选项」里的项一律代用户打开：导航到「无线调试」详情页，若开关是关的
     * 就代拨「无线调试」行，再回读系统设置确认。整条链路最多 90 秒。
     */
    private fun startWirelessFlow() {
        waitingManual = Permissions.ADB_WIRELESS
        pairDeadline = SystemClock.elapsedRealtime() + PAIR_TIMEOUT_MS
        pairClickedWireless = false
        pairClickedCodeItem = false
        pairScrolls = 0
        pairResetSwipes = 0
        pairToggleTaps = 0
        ui = ui.copy(waitingLabel = "无线调试开关")
        try {
            startActivity(Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS))
        } catch (error: Exception) {
            addResult(Permissions.ADB_WIRELESS, "pending_manual", "无法打开开发者选项：${error.message}")
            waitingManual = null
            ui = ui.copy(waitingLabel = null)
            cursor++
            advance()
            return
        }
        handler.postDelayed(wirelessTick, PAIR_TICK_MS)
    }

    private fun pollWireless() {
        if (finished || waitingManual != Permissions.ADB_WIRELESS) return
        if (readGlobalInt("adb_enabled") != 1) {
            conclude(
                Permissions.ADB_WIRELESS,
                "pending_manual",
                "本机「USB 调试」总开关是关的，无线调试代拨不会生效，请在开发者选项里打开 USB 调试",
            )
            return
        }
        if (wirelessOn()) {
            conclude(Permissions.ADB_WIRELESS, "granted", "已自动打开无线调试")
            return
        }
        if (SystemClock.elapsedRealtime() > pairDeadline) {
            conclude(
                Permissions.ADB_WIRELESS,
                "pending_manual",
                "没能在 90 秒内打开无线调试开关，请在开发者选项里手动开启",
            )
            return
        }
        val service = BridgeAccessibilityService.get()
        if (service == null) {
            conclude(Permissions.ADB_WIRELESS, "pending_manual", "无障碍未连接，无法代拨开关")
            return
        }
        val root = try {
            service.dump().optJSONObject("root")
        } catch (error: Exception) {
            null
        }
        if (root == null) {
            handler.postDelayed(wirelessTick, PAIR_TICK_MS)
            return
        }
        val texts = mutableListOf<String>()
        collectTexts(root, texts)
        val onWirelessPage =
            texts.any { it == "使用配对码配对设备" } ||
                texts.any { it == "使用二维码配对设备" } ||
                texts.any { it == "已配对的设备" }
        val size = service.screenSize()
        val width = size.getOrNull(0) ?: 1080
        val height = size.getOrNull(1) ?: 2400
        if (!onWirelessPage) {
            // 复用配对流程的导航：先复位到顶部，再逐屏找「无线调试」入口。
            if (pairResetSwipes < PAIR_RESET_SWIPES) {
                pairResetSwipes++
                service.swipe(width / 2, (height * 0.38).toInt(), width / 2, (height * 0.88).toInt(), 250L)
            } else if (tapRow(service, root, "无线调试") || tapRow(service, root, "连接到 WLAN 后启用调试模式")) {
                pairClickedWireless = true
                Log.i("WirelessFlow", "tapped 无线调试 entry")
            } else if (pairScrolls < MAX_PAIR_SCROLLS) {
                pairScrolls++
                service.swipe(width / 2, (height * 0.72).toInt(), width / 2, (height * 0.35).toInt(), 280L)
            }
        } else if (pairToggleTaps < 2 && SystemClock.elapsedRealtime() - lastToggleAt > 3_000L) {
            // 页内第一行就是「无线调试」开关；点它中心即可切换（页面标题已被高度阈值排除）。
            if (tapRow(service, root, "连接到 WLAN 后启用调试模式")) {
                pairToggleTaps++
                lastToggleAt = SystemClock.elapsedRealtime()
                Log.i("WirelessFlow", "toggled 无线调试 switch, attempt=$pairToggleTaps")
            }
        }
        handler.postDelayed(wirelessTick, PAIR_TICK_MS)
    }


    private fun pollPair() {
        if (finished || waitingManual != Permissions.ADB_PAIRING) return
        val service = BridgeAccessibilityService.get()
        if (service == null) {
            conclude(Permissions.ADB_PAIRING, "pending_manual", "无障碍未连接，读不到配对码")
            return
        }
        if (SystemClock.elapsedRealtime() > pairDeadline) {
            conclude(Permissions.ADB_PAIRING, "pending_manual", "没等到配对码弹窗，请在手机上点「使用配对码配对设备」")
            return
        }
        val payload = try {
            service.dump()
        } catch (error: Exception) {
            null
        }
        val root = payload?.optJSONObject("root")
        Log.i(
            "PairFlow",
            "tick root=${root != null} act=${payload?.optString("activity")} reset=$pairResetSwipes " +
                "scrolls=$pairScrolls clicked=$pairClickedWireless item=$pairClickedCodeItem",
        )
        if (root != null) {
            val texts = mutableListOf<String>()
            collectTexts(root, texts)
            // 已经在「无线调试」详情页（页面里带配对入口或已配对列表）就不用再找入口了。
            val onWirelessPage =
                texts.any { it == "使用配对码配对设备" } ||
                    texts.any { it == "使用二维码配对设备" } ||
                    texts.any { it == "已配对的设备" }
            if (onWirelessPage) pairClickedWireless = true
            val dialogUp = texts.any { it == "WLAN 配对码" }
            Log.i("PairFlow", "dialog=$dialogUp page=$onWirelessPage texts=${texts.take(12)}")
            if (dialogUp) {
                val code = texts.firstOrNull { it.matches(CODE_RE) }
                val address = texts.firstOrNull { it.matches(ADDRESS_RE) }
                if (code != null && address != null) {
                    val host = address.substringBeforeLast(':')
                    val port = address.substringAfterLast(':').toIntOrNull() ?: 0
                    handler.removeCallbacks(pairTick)
                    waitingManual = null
                    ui = ui.copy(waitingLabel = null)
                    results += JSONObject()
                        .put("permission", Permissions.ADB_PAIRING)
                        .put("state", "pair_code")
                        .put("note", "已读到配对码，交给 PC 执行 adb pair")
                        .put(
                            "pair",
                            JSONObject().put("host", host).put("port", port).put("code", code),
                        )
                    cursor++
                    advance()
                    return
                }
            } else if (!pairClickedWireless) {
                val size = service.screenSize()
                val width = size.getOrNull(0) ?: 1080
                val height = size.getOrNull(1) ?: 2400
                if (pairResetSwipes < PAIR_RESET_SWIPES) {
                    // 开发者选项会记住上次滚动位置，先把列表拉回顶部再往下找。
                    pairResetSwipes++
                    service.swipe(width / 2, (height * 0.38).toInt(), width / 2, (height * 0.88).toInt(), 250L)
                } else if (tapRow(service, root, "无线调试") || tapRow(service, root, "连接到 WLAN 后启用调试模式")) {
                    // 「无线调试」页的大标题也带这三个字，必须先排除顶部标题节点，见 tapRow 的实现。
                    pairClickedWireless = true
                    Log.i("PairFlow", "tapped 无线调试")
                } else if (pairScrolls < MAX_PAIR_SCROLLS) {
                    pairScrolls++
                    service.swipe(width / 2, (height * 0.72).toInt(), width / 2, (height * 0.35).toInt(), 280L)
                }
            } else if (!pairClickedCodeItem) {
                if (tapRow(service, root, "使用配对码配对设备") || tapRow(service, root, "使用六位数的配对码配对设备")) {
                    pairClickedCodeItem = true
                    Log.i("PairFlow", "tapped 使用配对码配对设备")
                }
            }
        }
        handler.postDelayed(pairTick, PAIR_TICK_MS)
    }

    private fun collectTexts(node: JSONObject, out: MutableList<String>) {
        val text = node.optString("text")
        if (text.isNotEmpty()) out += text
        val kids = node.optJSONArray("children") ?: return
        for (i in 0 until kids.length()) {
            kids.optJSONObject(i)?.let { collectTexts(it, out) }
        }
    }

    /** 找到包含该文字、且自己可点击的最小节点，点它的中心。 */
    private fun tapRow(service: BridgeAccessibilityService, root: JSONObject, label: String): Boolean {
        val target = findClickable(root, label) ?: findTextNode(root, label) ?: run {
            Log.i("PairFlow", "miss $label")
            return false
        }
        val bounds = target.optJSONArray("bounds") ?: return false
        if (bounds.length() != 4) return false
        val cx = (bounds.optInt(0) + bounds.optInt(2)) / 2
        val cy = (bounds.optInt(1) + bounds.optInt(3)) / 2
        Log.i("PairFlow", "hit $label @ $cx,$cy clickable=${target.optBoolean("clickable")} bounds=${(0..3).map { bounds.optInt(it) }}")
        return service.tap(cx, cy, 80L)
    }

    /** 兜底：找不到可点击容器时，直接点文字节点自己的位置。 */
    private fun findTextNode(node: JSONObject, label: String): JSONObject? {
        if (node.optString("text") == label) return node
        val kids = node.optJSONArray("children") ?: return null
        for (i in 0 until kids.length()) {
            val child = kids.optJSONObject(i) ?: continue
            findTextNode(child, label)?.let { return it }
        }
        return null
    }

    private fun findClickable(node: JSONObject, label: String): JSONObject? {
        var best: JSONObject? = null
        var bestArea = Long.MAX_VALUE
        val stack = ArrayDeque<JSONObject>()
        stack.add(node)
        while (stack.isNotEmpty()) {
            val current = stack.removeLast()
            val kids = current.optJSONArray("children")
            if (kids != null) {
                for (i in 0 until kids.length()) {
                    kids.optJSONObject(i)?.let { stack.add(it) }
                }
            }
            if (!current.optBoolean("clickable", false)) continue
            if (!subtreeHasText(current, label)) continue
            val bounds = current.optJSONArray("bounds") ?: continue
            if (bounds.length() != 4) continue
            val height = bounds.optInt(3) - bounds.optInt(1)
            val width = bounds.optInt(2) - bounds.optInt(0)
            // 整屏/整页容器也满足「可点击且含文字」，用面积把这类排除掉。
            if (height > ROW_MAX_HEIGHT || width > ROW_MAX_WIDTH) continue
            // 页面大标题也会带同样的文字（如「无线调试」），标题高度明显小于列表行。
            if (height < ROW_MIN_HEIGHT) continue
            val area = width.toLong() * height.toLong()
            if (area < bestArea) {
                bestArea = area
                best = current
            }
        }
        return best
    }

    private fun subtreeHasText(node: JSONObject, label: String): Boolean {
        if (node.optString("text") == label) return true
        val kids = node.optJSONArray("children") ?: return false
        for (i in 0 until kids.length()) {
            val child = kids.optJSONObject(i) ?: continue
            if (subtreeHasText(child, label)) return true
        }
        return false
    }

    private fun conclude(permission: String, state: String, note: String) {
        handler.removeCallbacks(tick)
        waitingManual = null
        ui = ui.copy(waitingLabel = null)
        addResult(permission, state, note)
        cursor++
        advance()
    }

    private fun cancelWaiting() {
        val permission = waitingManual ?: return
        concludeReturned(permission)
    }

    private fun addResult(permission: String, state: String, note: String) {
        try {
            results += JSONObject()
                .put("permission", permission)
                .put("state", state)
                .apply { if (note.isNotEmpty()) put("note", note) }
        } catch (ignored: Exception) {
        }
    }

    private fun complete(state: String) {
        if (finished) return
        finished = true
        val array = JSONArray()
        results.forEach { array.put(it) }
        try {
            PermissionRequests.finish(requestId, array, state)
        } catch (ignored: Exception) {
            // The PC sees not_found and can ask again.
        }
        finish()
    }

    override fun onDestroy() {
        handler.removeCallbacks(tick)
        if (!finished && requestId.isNotEmpty()) {
            items.forEach { item ->
                if (results.none { it.optString("permission") == item.id }) {
                    addResult(item.id, "aborted", "审批界面被关闭，未处理")
                }
            }
            val array = JSONArray()
            results.forEach { array.put(it) }
            try {
                PermissionRequests.finish(requestId, array, "aborted")
            } catch (ignored: Exception) {
            }
            finished = true
        }
        super.onDestroy()
    }
}


