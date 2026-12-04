package com.androidmcp.bridge

import android.app.KeyguardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

/**
 * 极简 HTTP/1.1 服务。故意不引第三方依赖：桥要的是一小块可审计的攻击面，
 * 不该把整个框架拖进 APK。
 */
class HttpBridge(context: Context, private val port: Int) {
    private val context: Context = context.applicationContext
    private val workers: ExecutorService = Executors.newFixedThreadPool(4)
    private val deviceLock = Any()

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false

    @Volatile
    var token: String = Prefs.token(this.context)
        private set

    fun rotateToken(): String {
        Prefs.rememberRevoked(context, Prefs.tokenHash(token))
        token = Prefs.rotateToken(context)
        return token
    }

    @Throws(IOException::class)
    fun start() {
        val server = ServerSocket()
        server.reuseAddress = true
        server.bind(InetSocketAddress(port), 16)
        serverSocket = server
        running = true
        Thread({ acceptLoop() }, "bridge-http").apply {
            isDaemon = true
            start()
        }
        Log.i(TAG, "HTTP bridge listening on $port")
    }

    fun stop() {
        running = false
        try {
            serverSocket?.close()
        } catch (ignored: IOException) {
        }
        workers.shutdownNow()
    }

    private fun acceptLoop() {
        while (running) {
            try {
                val client = serverSocket?.accept() ?: break
                workers.execute { handle(client) }
            } catch (error: IOException) {
                if (running) Log.w(TAG, "accept failed: ${error.message}")
            }
        }
    }

    private fun handle(client: Socket) {
        client.use { socket ->
            socket.soTimeout = 20_000
            if (!trustedPeer(socket.inetAddress)) {
                Log.w(TAG, "rejected non-LAN peer ${socket.inetAddress}")
                return
            }
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val request = try {
                readRequest(input) ?: return
            } catch (error: IOException) {
                // 超长头、超长 body 等坏请求：记一笔就断开，不把异常抛进线程池。
                Log.w(TAG, "bad request from ${socket.inetAddress}: ${error.message}")
                return
            }
            val public = isPublic(request)
            if (!public && authorised(request, socket.inetAddress) == null) {
                val presented = request.headers["authorization"]
                    ?.removePrefix("Bearer ")
                    ?.trim()
                    .orEmpty()
                val revoked = presented.isNotEmpty() &&
                    Prefs.isRevoked(context, Prefs.tokenHash(presented))
                sendJson(
                    output,
                    401,
                    error("unauthorised: pair this computer from the phone, or send the token shown on it")
                        .put("code", if (revoked) "paired_revoked" else "unauthorised"),
                )
                return
            }
            route(request, output, socket.inetAddress)
        }
    }

    private fun trustedPeer(address: InetAddress?): Boolean =
        address != null && (address.isLoopbackAddress || address.isSiteLocalAddress)

    /** 不需要凭证的端点：发现、配对申请与配对查询，全部只吐非敏感状态。 */
    private fun isPublic(request: Request): Boolean {
        val path = request.target.split("?", limit = 2)[0].ifEmpty { "/" }
        val get = request.method.equals("GET", ignoreCase = true)
        val post = request.method.equals("POST", ignoreCase = true)
        return (get && path == "/v1/hello") ||
            (post && path == "/v1/pair/request") ||
            (get && path == "/v1/pair/status")
    }

    /**
     * @return 命中的凭证标识：空串表示手机上的全局令牌，非空为白名单条目 id，
     *         null 表示没有有效凭证。
     */
    private fun authorised(request: Request, peer: InetAddress): String? {
        val header = request.headers["authorization"] ?: return null
        val expected = "Bearer $token"
        val raw = header.toByteArray(StandardCharsets.UTF_8)
        if (MessageDigest.isEqual(raw, expected.toByteArray(StandardCharsets.UTF_8))) {
            return ""
        }
        val presented = header.removePrefix("Bearer ").trim()
        if (presented.isEmpty()) return null
        val hash = Prefs.tokenHash(presented)
        for (entry in Prefs.paired(context)) {
            if (Prefs.hashEquals(hash, entry.tokenHash)) {
                Prefs.touchPaired(context, entry.entryId, peer.hostAddress ?: "")
                return entry.entryId
            }
        }
        return null
    }

    private fun route(request: Request, output: OutputStream, peer: InetAddress) {
        val target = request.target.ifEmpty { "/" }
        val path = target.split("?", limit = 2)[0]
        val query = parseQuery(target)
        val get = request.method.equals("GET", ignoreCase = true)
        val post = request.method.equals("POST", ignoreCase = true)

        when {
            get && path == "/v1/hello" -> respond(output) { hello() }
            get && path == "/v1/health" -> respond(output) { health() }
            get && path == "/v1/ui" -> respond(output) { ui() }
            get && path == "/v1/screenshot.png" -> screenshot(output)
            get && path == "/v1/notifications" -> {
                val limit = parseInt(query["limit"], 20)
                respond(output) { JSONObject().put("ok", true).put("items", NotificationRelayService.snapshot(limit)) }
            }
            post && path == "/v1/tap" -> respond(output) { tap(request) }
            post && path == "/v1/node/action" -> respond(output) { nodeAction(request) }
            get && path == "/v1/sms" -> respond(output) { sms(query) }
            post && path == "/v1/longpress" -> respond(output) { longPress(request) }
            post && path == "/v1/swipe" -> respond(output) { swipe(request) }
            post && path == "/v1/gesture" -> respond(output) { gesture(request) }
            post && path == "/v1/text" -> respond(output) { text(request) }
            post && path == "/v1/key" -> respond(output) { key(request) }
            post && path == "/v1/launch" -> respond(output) { launch(request) }
            get && path == "/v1/apps" -> respond(output) { apps(query) }
            post && path == "/v1/appstop" -> respond(output) { appStop(request) }
            post && path == "/v1/wake" -> respond(output) { wake() }
            post && path == "/v1/keepawake" -> respond(output) { keepAwake(request) }
            post && path == "/v1/settings/adb" -> respond(output) { settings(request) }
            get && path == "/v1/permissions" -> respond(output) { permissions() }
            post && path == "/v1/permission/request" -> respond(output) { permissionRequest(request) }
            post && path == "/v1/permission/status" -> respond(output) { permissionStatus(request) }
            post && path == "/v1/audio" -> respond(output) { audio(request) }
            post && path == "/v1/pair/request" -> respond(output) { pairRequest(request, peer) }
            get && path == "/v1/pair/status" -> respond(output) { pairStatus(query, peer) }
            get && path == "/v1/pair/devices" -> respond(output) { pairDevices() }
            post && path == "/v1/pair/revoke" -> respond(output) { pairRevoke(request) }
            else -> sendJson(output, 404, error("unknown endpoint $path"))
        }
    }

    // ------------------------------------------------------------ handlers
    private fun health(): JSONObject {
        val service = BridgeAccessibilityService.get()
        var width = 0
        var height = 0
        var rotation = 0
        if (service != null) {
            val size = service.screenSize()
            width = size[0]
            height = size[1]
            rotation = service.rotationDegrees()
        } else {
            val manager = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
            if (manager != null) {
                val metrics = DisplayMetrics()
                manager.defaultDisplay.getRealMetrics(metrics)
                width = metrics.widthPixels
                height = metrics.heightPixels
            }
        }
        val power = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
        val keyguard = context.getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        val screen = JSONObject()
            .put("width", width)
            .put("height", height)
            .put("rotation", rotation)
            .put("on", power?.isInteractive == true)
            .put("locked", keyguard?.isKeyguardLocked == true)
        val granted = JSONObject()
        for (permission in Permissions.all()) {
            granted.put(permission, Permissions.granted(context, permission))
        }
        val activityClass = service?.currentActivityClass() ?: ""
        return JSONObject()
            .put("ok", true)
            .put("id", Prefs.id(context))
            .put("alias", Prefs.alias(context))
            .put("version", versionName())
            .put("sdk", Build.VERSION.SDK_INT)
            .put("android", Build.VERSION.RELEASE)
            .put("model", Build.MODEL ?: "")
            .put("a11y", service != null)
            .put("takeScreenshot", service?.canTakeScreenshot() == true)
            .put("apps", true)
            .put("notifications", NotificationRelayService.isConnected())
            .put("keepAwake", Prefs.keepAwake(context))
            .put("screen", screen)
            // currentPackage 只是最后一个无障碍事件的包名，HyperOS 上设置页刚起来时
            // 可能仍是 systemui；优先用活动窗口的包名。
            .put("package", service?.foregroundPackage() ?: "")
            .put("activity", if (activityClass.endsWith("Activity")) activityClass else "")
            .put("adbEnabled", adbEnabled())
            .put("adbWifiEnabled", adbWifiEnabled())
            .put("gate", Permissions.gate(context))
            .put("muted", AudioControl.muted(context))
            .put("tapDurationMs", 100)
            .put("smsEnabled", Prefs.smsEnabled(context))
            .put("ocr", false)
            .put("granted", granted)
    }

    private fun ui(): JSONObject {
        val service = requireService()
        val payload = synchronized(deviceLock) { service.dump() }
        return payload.put("ok", true)
    }

    private fun screenshot(output: OutputStream) {
        val service = BridgeAccessibilityService.get()
        if (service == null) {
            sendJson(output, 200, error("accessibility service is not connected"))
            return
        }
        try {
            val png = synchronized(deviceLock) { service.screenshot() }
            val size = pngSize(png)
            sendPng(output, png, size[0], size[1])
        } catch (error: Exception) {
            sendJson(output, 200, error(error.message ?: "screenshot failed"))
        }
    }

    private fun tap(request: Request): JSONObject {
        val body = jsonBody(request)
        val service = requireService()
        // 100ms 是「点」的安全区：更短在部分 ROM 上不响应，更长会被判成长按/滑动起手。
        val duration = body.optLong("duration", 100).coerceIn(60L, 300L)
        val ok = synchronized(deviceLock) { service.tap(body.getInt("x"), body.getInt("y"), duration) }
        if (!ok) throw IllegalStateException("tap was cancelled by the system")
        return JSONObject().put("ok", true).put("duration", duration)
    }

    private fun nodeAction(request: Request): JSONObject {
        val body = jsonBody(request)
        val service = requireService()
        val text = body.optString("text", "").ifEmpty { null }
        return synchronized(deviceLock) {
            service.nodeAction(
                dumpId = body.optString("dumpId", ""),
                ref = body.getString("ref"),
                action = body.getString("action"),
                text = text,
            )
        }
    }

    private fun sms(query: Map<String, String>): JSONObject {
        if (!Prefs.smsEnabled(context)) {
            return JSONObject()
                .put("ok", false)
                .put("code", "sms_disabled")
                .put("error", "SMS reading is switched off on the phone; enable it in the bridge app first")
        }
        if (!Permissions.granted(context, Permissions.SMS)) {
            return JSONObject()
                .put("ok", false)
                .put("code", "permission_required")
                .put("error", "READ_SMS is not granted")
        }
        val sinceId = parseInt(query["since_id"], 0).toLong()
        val limit = parseInt(query["limit"], 20)
        val unreadOnly = isTruthy(query["unread_only"])
        return SmsReader.query(context, sinceId, limit, unreadOnly)
    }

    private fun longPress(request: Request): JSONObject {
        val body = jsonBody(request)
        val service = requireService()
        val duration = body.optLong("duration", 600)
        val ok = synchronized(deviceLock) {
            service.tap(body.getInt("x"), body.getInt("y"), maxOf(300, duration))
        }
        if (!ok) throw IllegalStateException("long press was cancelled by the system")
        return JSONObject().put("ok", true)
    }

    private fun swipe(request: Request): JSONObject {
        val body = jsonBody(request)
        val service = requireService()
        val ok = synchronized(deviceLock) {
            service.swipe(
                body.getInt("x1"), body.getInt("y1"),
                body.getInt("x2"), body.getInt("y2"),
                body.optLong("duration", 300),
            )
        }
        if (!ok) throw IllegalStateException("swipe was cancelled by the system")
        return JSONObject().put("ok", true)
    }

    private fun gesture(request: Request): JSONObject {
        val body = jsonBody(request)
        val service = requireService()
        val strokes = body.getJSONArray("strokes")
        val ok = synchronized(deviceLock) { service.gesture(strokes) }
        if (!ok) throw IllegalStateException("gesture was cancelled by the system")
        return JSONObject().put("ok", true).put("strokes", strokes.length())
    }

    private fun text(request: Request): JSONObject {
        val body = jsonBody(request)
        val service = requireService()
        val value = body.optString("text", "")
        val ok = synchronized(deviceLock) { service.setText(value) }
        if (!ok) throw IllegalStateException("no editable field is focused")
        return JSONObject().put("ok", true).put("length", value.length)
    }

    private fun key(request: Request): JSONObject {
        val body = jsonBody(request)
        val service = requireService()
        val name = body.optString("key", "")
        val ok = synchronized(deviceLock) { service.key(name) }
        if (!ok) {
            throw IllegalStateException("accessibility can only send back/home/recents/notifications")
        }
        return JSONObject().put("ok", true)
    }

    private fun launch(request: Request): JSONObject {
        val body = jsonBody(request)
        val pkg = body.getString("package")
        val component = body.optString("component", "").trim()
        val action = body.optString("action", "").trim()
        val data = body.optString("data", "").trim()
        // 清栈启动：任务里压在目标 Activity 之上的页面（H5、详情页）会被弹掉，
        // 落地页面因此是确定的入口页，而不是"上次停在哪就是哪"。
        val clearTop = body.optBoolean("clear_top", false)

        // 纯包名启动：走候选解析（快捷方式类 App 没有 launcher activity 也能起来）。
        if (component.isEmpty() && action.isEmpty() && data.isEmpty()) {
            return Apps.launch(context, pkg, clearTop = clearTop)
        }

        val intent = Intent()
        if (action.isNotEmpty()) intent.action = action
        if (data.isNotEmpty()) intent.data = Uri.parse(data)
        if (component.isNotEmpty()) {
            if (component.contains("/")) {
                val parts = component.split("/", limit = 2)
                var cls = parts[1]
                if (cls.startsWith(".")) cls = parts[0] + cls
                intent.setClassName(parts[0], cls)
            } else {
                intent.setClassName(pkg, component)
            }
        } else {
            intent.setPackage(pkg)
        }
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        if (clearTop) intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP)
        try {
            context.startActivity(intent)
        } catch (error: Exception) {
            throw IllegalStateException(
                "cannot start $component: ${error.message}; list launchable components with GET /v1/apps",
            )
        }
        return JSONObject()
            .put("ok", true)
            .put("package", pkg)
            .put("component", component)
            .put("action", action)
            .put("data", data)
            .put("clear_top", clearTop)
    }

    /** GET /v1/apps?all=1&include_system=1&q=抖音&limit=50 */
    private fun apps(query: Map<String, String>): JSONObject {
        val all = isTruthy(query["all"])
        val includeSystem = isTruthy(query["include_system"])
        val search = query["q"] ?: query["query"] ?: ""
        val limit = parseInt(query["limit"], 0)
        return Apps.snapshot(context, all, includeSystem, search, limit)
    }

    /**
     * 不依赖 ADB 的「停止」：只杀后台进程。前台进程 Android 不允许普通应用杀，
     * 调用方要先 key=home 回桌面，再发这个请求。
     */
    private fun appStop(request: Request): JSONObject {
        val pkg = jsonBody(request).getString("package")
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as? android.app.ActivityManager
            ?: throw IllegalStateException("activity manager unavailable")
        manager.killBackgroundProcesses(pkg)
        return JSONObject()
            .put("ok", true)
            .put("package", pkg)
            .put("scope", "background")
            .put("note", "只杀后台进程；前台要先回桌面再调用")
    }

    private fun wake(): JSONObject {
        // 无障碍断开（息屏、被 force-stop 后常见）时用唤醒锁兜底，否则手机再也点不亮。
        val service = BridgeAccessibilityService.get()
        if (service != null && service.wake()) return JSONObject().put("ok", true).put("channel", "a11y")
        if (!ScreenPower.wake(context)) throw IllegalStateException("cannot acquire a wake lock")
        return JSONObject().put("ok", true).put("channel", "wakelock")
    }

    private fun keepAwake(request: Request): JSONObject {
        val enabled = jsonBody(request).optBoolean("enabled", true)
        BridgeService.setKeepAwake(context, enabled)
        return JSONObject().put("ok", true).put("keepAwake", enabled)
    }

    private fun settings(request: Request): JSONObject =
        SettingsToggles.setAdbEnabled(context, jsonBody(request).getBoolean("enabled"))

    private fun permissions(): JSONObject = Permissions.snapshot(context)

    private fun permissionRequest(request: Request): JSONObject {
        val body = jsonBody(request)
        var clientId = body.optString("client_id", "").trim()
        if (clientId.isEmpty()) clientId = body.optString("clientId", "").trim()
        val items = normaliseItems(body)
        val rejection = PermissionRequests.rateCheck(clientId, items)
        if (rejection != null) {
            return JSONObject().put("ok", false).put("code", "rate_limited").put("error", rejection)
        }
        val requestId = PermissionRequests.create(context, clientId, items)

        // 没有可问的项：直接答复，别闪一个全是禁用勾选框的界面。
        val alreadyGranted = JSONArray()
        var nothingToAsk = true
        for (i in 0 until items.length()) {
            val name = items.getJSONObject(i).optString("permission", "")
            if (!Permissions.granted(context, name)) {
                nothingToAsk = false
                break
            }
            alreadyGranted.put(JSONObject().put("permission", name).put("state", "granted"))
        }
        if (nothingToAsk) {
            PermissionRequests.finish(requestId, alreadyGranted, "finished")
            return JSONObject()
                .put("ok", true)
                .put("request_id", requestId)
                .put("state", "finished")
                .put("results", alreadyGranted)
                .put(
                    "summary",
                    JSONObject().put("granted", alreadyGranted.length()).put("denied", 0).put("pending", 0),
                )
                .put("gate", Permissions.gate(context))
                .put("note", "all requested permissions were already granted")
        }

        PermissionRequestActivity.show(context, requestId)
        return JSONObject()
            .put("ok", true)
            .put("request_id", requestId)
            .put("state", "pending_user")
            .put("items", items)
            .put("gate", Permissions.gate(context))
            .put("poll", "/v1/permission/status")
            .put("hint", "回答结果需要 App 在前台或已授予悬浮窗；可用 GET /v1/permission/status 轮询")
    }

    /** 同时接受 {"items":[{permission,reason}]} 和单条 {"permission","reason"}。 */
    private fun normaliseItems(body: JSONObject): JSONArray {
        val normalised = JSONArray()
        val items = body.optJSONArray("items")
        if (items == null) {
            val single = body.optString("permission", "").trim()
            if (single.isEmpty()) throw IllegalArgumentException("items[] or permission is required")
            if (!Permissions.isKnown(single)) throw IllegalArgumentException("unknown permission $single")
            normalised.put(
                JSONObject()
                    .put("permission", single)
                    .put("reason", body.optString("reason", "").trim()),
            )
        } else {
            for (i in 0 until items.length()) {
                val item = items.optJSONObject(i) ?: continue
                val name = item.optString("permission", "").trim()
                if (name.isEmpty()) continue
                if (!Permissions.isKnown(name)) throw IllegalArgumentException("unknown permission $name")
                normalised.put(
                    JSONObject()
                        .put("permission", name)
                        .put("reason", item.optString("reason", "").trim()),
                )
            }
        }
        if (normalised.length() == 0) throw IllegalArgumentException("no valid permission in request")
        if (normalised.length() > 8) throw IllegalArgumentException("at most 8 permissions per request")
        return normalised
    }

    private fun permissionStatus(request: Request): JSONObject {
        val body = jsonBody(request)
        var id = body.optString("request_id", "").trim()
        if (id.isEmpty()) id = body.optString("requestId", "").trim()
        if (id.isEmpty()) throw IllegalArgumentException("request_id is required")
        return PermissionRequests.poll(id)
    }

    private fun audio(request: Request): JSONObject {
        val body = jsonBody(request)
        val action = body.optString("action", "").trim()
        val mute = when (action) {
            "mute", "on" -> true
            "unmute", "off" -> false
            else -> body.optBoolean("mute", true)
        }
        return AudioControl.apply(context, mute)
    }

    // ------------------------------------------------------------ pairing
    /** 发现阶段用：不含屏幕内容与令牌，只回答「这台是谁、支持配对吗」。 */
    private fun hello(): JSONObject = JSONObject()
        .put("ok", true)
        .put("id", Prefs.id(context))
        .put("alias", Prefs.alias(context))
        .put("version", versionName())
        .put("sdk", Build.VERSION.SDK_INT)
        .put("pairing", true)
        .put("paired", Prefs.paired(context).size)
        .put("port", Prefs.port(context))

    /** 真实安装版本，读包信息而不是写死常量，便于 PC 端判断要不要升级。 */
    private fun versionName(): String = try {
        context.packageManager.getPackageInfo(context.packageName, 0).versionName?.toString().orEmpty()
    } catch (ignored: Exception) {
        ""
    }

    private fun pairRequest(request: Request, peer: InetAddress): JSONObject {
        val body = jsonBody(request)
        var clientId = body.optString("client_id", "").trim()
        if (clientId.isEmpty()) clientId = body.optString("clientId", "").trim()
        if (clientId.isEmpty()) clientId = "android-mcp"
        var clientName = body.optString("client_name", "").trim()
        if (clientName.isEmpty()) clientName = body.optString("clientName", "").trim()
        if (clientName.isEmpty()) clientName = clientId
        val ip = peer.hostAddress ?: ""

        // 同一 client_id 已在白名单：不再弹窗，也不重发令牌——令牌只交一次。
        val existing = Prefs.paired(context).firstOrNull { it.clientId == clientId }
        if (existing != null) {
            return JSONObject()
                .put("ok", true)
                .put("state", "approved")
                .put("already_paired", true)
                .put("entry_id", existing.entryId)
                .put("note", "this client_id is already paired; revoke it on the phone before re-pairing")
        }

        val created = PairRequests.create(clientId, clientName, ip)
        val id = created.id ?: return JSONObject()
            .put("ok", false)
            .put("code", "rate_limited")
            .put("error", created.reason)
        if (!created.reused) {
            // 先登记再弹：页面在 onCreate 里读记录，登记必须已经发生。
            PairRequestActivity.show(context, id)
            PairRequestActivity.notifyPending(context, id, clientName, ip)
        }
        val record = PairRequests.record(id)
        val state = record?.optString("state") ?: "pending_user"
        return JSONObject()
            .put("ok", true)
            .put("request_id", id)
            .put("state", state)
            .put("reused", created.reused)
            .put("client_id", clientId)
            .put("client_name", clientName)
            .put("ip", ip)
            .put(
                "remaining_ms",
                if (record != null) maxOf(0L, record.optLong("deadline") - System.currentTimeMillis()) else 0L,
            )
            .put("poll", "/v1/pair/status")
            .put("hint", "confirm on the phone within 30s")
    }

    /**
     * `request_id` 就是这对凭证的全部凭据，只认创建它的那台电脑：
     * 同网段的第三者即使猜中 id，也不能把令牌截走。
     */
    private fun pairStatus(query: Map<String, String>, peer: InetAddress): JSONObject {
        val id = (query["request_id"] ?: query["requestId"] ?: "").trim()
        if (id.isEmpty()) throw IllegalArgumentException("request_id is required")
        val record = PairRequests.record(id)
            ?: return JSONObject()
                .put("ok", false)
                .put("code", "not_found")
                .put("error", "unknown request_id $id")
        val creator = record.optString("ip")
        if (creator.isNotEmpty() && creator != (peer.hostAddress ?: "")) {
            return JSONObject()
                .put("ok", false)
                .put("code", "wrong_peer")
                .put("error", "this request was created by another computer")
        }
        return PairRequests.poll(id)
    }

    private fun pairDevices(): JSONObject {
        val devices = JSONArray()
        for (entry in Prefs.paired(context)) {
            devices.put(
                JSONObject()
                    .put("entry_id", entry.entryId)
                    .put("client_id", entry.clientId)
                    .put("client_name", entry.clientName)
                    .put("ip_first", entry.ipFirst)
                    .put("ip_last", entry.ipLast)
                    .put("created", entry.created)
                    .put("last_seen", entry.lastSeen),
            )
        }
        return JSONObject().put("ok", true).put("count", devices.length()).put("devices", devices)
    }

    private fun pairRevoke(request: Request): JSONObject {
        val body = jsonBody(request)
        val all = body.optBoolean("all", false)
        if (all) {
            val count = Prefs.paired(context).size
            Prefs.clearPaired(context)
            return JSONObject().put("ok", true).put("removed", count).put("all", true)
        }
        val entryId = body.optString("entry_id", "").trim()
        if (entryId.isEmpty()) throw IllegalArgumentException("entry_id or all=true is required")
        val removed = Prefs.removePaired(context, entryId)
        return JSONObject().put("ok", true).put("removed", if (removed) 1 else 0).put("entry_id", entryId)
    }

    // ------------------------------------------------------------ plumbing
    private fun requireService(): BridgeAccessibilityService {
        return BridgeAccessibilityService.get()
            ?: throw IllegalStateException(
                "accessibility service is not connected; enable AndroidMcpBridge in Settings > Accessibility",
            )
    }

    private fun adbEnabled(): Boolean = try {
        Settings.Global.getInt(context.contentResolver, Settings.Global.ADB_ENABLED, 0) == 1
    } catch (ignored: Exception) {
        false
    }

    private fun adbWifiEnabled(): Boolean = try {
        Settings.Global.getInt(context.contentResolver, "adb_wifi_enabled", 0) == 1
    } catch (ignored: Exception) {
        false
    }

    private fun respond(output: OutputStream, supplier: () -> JSONObject) {
        val payload = try {
            supplier()
        } catch (error: Exception) {
            error(error.message ?: error.javaClass.simpleName)
        }
        sendJson(output, 200, payload)
    }

    private fun sendJson(output: OutputStream, status: Int, payload: JSONObject) {
        val data = payload.toString().toByteArray(StandardCharsets.UTF_8)
        val head = buildString {
            append("HTTP/1.1 ").append(status)
            append(if (status == 200) " OK" else " Error").append("\r\n")
            append("Content-Type: application/json; charset=utf-8\r\n")
            append("Content-Length: ").append(data.size).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(data)
        output.flush()
    }

    private fun sendPng(output: OutputStream, png: ByteArray, width: Int, height: Int) {
        val head = buildString {
            append("HTTP/1.1 200 OK\r\n")
            append("Content-Type: image/png\r\n")
            append("Content-Length: ").append(png.size).append("\r\n")
            append("X-Secure: false\r\n")
            append("X-Width: ").append(width).append("\r\n")
            append("X-Height: ").append(height).append("\r\n")
            append("Connection: close\r\n\r\n")
        }
        output.write(head.toByteArray(StandardCharsets.ISO_8859_1))
        output.write(png)
        output.flush()
    }

    private class Request(
        var method: String = "GET",
        var target: String = "/",
        val headers: MutableMap<String, String> = HashMap(),
        var body: String = "",
    )

    companion object {
        private const val TAG = "AndroidMcpBridge"

        /** 请求体上限：所有 POST 都是小 JSON，4 MB 只是防一条巨包把 worker 撑爆。 */
        private const val MAX_BODY_BYTES = 4 * 1024 * 1024

        private fun error(message: String?): JSONObject = JSONObject()
            .put("ok", false)
            .put("error", message ?: "unknown error")

        private fun jsonBody(request: Request): JSONObject {
            if (request.body.isBlank()) throw JSONException("empty body")
            return JSONObject(request.body)
        }

        private fun parseInt(value: String?, fallback: Int): Int = try {
            Integer.parseInt(value!!)
        } catch (ignored: Exception) {
            fallback
        }

        private fun isTruthy(value: String?): Boolean =
            value != null && (value == "1" || value.equals("true", ignoreCase = true) || value.equals("yes", ignoreCase = true))

        private fun parseQuery(target: String): Map<String, String> {
            val result = HashMap<String, String>()
            val question = target.indexOf('?')
            if (question < 0) return result
            for (pair in target.substring(question + 1).split("&")) {
                val equals = pair.indexOf('=')
                if (equals > 0) {
                    result[decode(pair.substring(0, equals))] = decode(pair.substring(equals + 1))
                }
            }
            return result
        }

        /** 客户端按 URL 规则转义过（中文、空格都可能是 %XX），这里还原再比较。 */
        private fun decode(component: String): String = try {
            URLDecoder.decode(component, StandardCharsets.UTF_8.name())
        } catch (ignored: Exception) {
            component
        }

        private fun pngSize(data: ByteArray): IntArray {
            if (data.size < 24) return intArrayOf(0, 0)
            val width = ((data[16].toInt() and 0xff) shl 24) or ((data[17].toInt() and 0xff) shl 16) or
                ((data[18].toInt() and 0xff) shl 8) or (data[19].toInt() and 0xff)
            val height = ((data[20].toInt() and 0xff) shl 24) or ((data[21].toInt() and 0xff) shl 16) or
                ((data[22].toInt() and 0xff) shl 8) or (data[23].toInt() and 0xff)
            return intArrayOf(width, height)
        }

        @Throws(IOException::class)
        private fun readRequest(input: InputStream): Request? {
            var line = readLine(input) ?: return null
            if (line.trim().isEmpty()) return null
            val parts = line.trim().split(" ")
            val request = Request(
                method = if (parts.isNotEmpty()) parts[0] else "GET",
                target = if (parts.size > 1) parts[1] else "/",
            )
            while (true) {
                line = readLine(input) ?: break
                if (line.isEmpty()) break
                val colon = line.indexOf(':')
                if (colon > 0) {
                    request.headers[line.substring(0, colon).trim().lowercase(Locale.US)] =
                        line.substring(colon + 1).trim()
                }
            }
            val length = parseInt(request.headers["content-length"], 0)
            if (length > MAX_BODY_BYTES) throw IOException("request body too large: $length bytes")
            if (length > 0) {
                val body = ByteArray(length)
                var offset = 0
                while (offset < length) {
                    val read = input.read(body, offset, length - offset)
                    if (read < 0) break
                    offset += read
                }
                request.body = String(body, 0, offset, StandardCharsets.UTF_8)
            }
            return request
        }

        @Throws(IOException::class)
        private fun readLine(input: InputStream): String? {
            val buffer = ByteArrayOutputStream()
            var value = input.read()
            while (value != -1) {
                if (value == '\n'.code) break
                if (value != '\r'.code) buffer.write(value)
                if (buffer.size() > 8192) throw IOException("header line too long")
                value = input.read()
            }
            if (value == -1 && buffer.size() == 0) return null
            return buffer.toString(StandardCharsets.ISO_8859_1.name())
        }
    }
}
