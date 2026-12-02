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
            val request = readRequest(input) ?: return
            if (!authorised(request)) {
                sendJson(output, 401, error("unauthorised: send the token shown on the phone"))
                return
            }
            route(request, output)
        }
    }

    private fun trustedPeer(address: InetAddress?): Boolean =
        address != null && (address.isLoopbackAddress || address.isSiteLocalAddress)

    private fun authorised(request: Request): Boolean {
        val header = request.headers["authorization"] ?: return false
        val expected = "Bearer $token"
        return MessageDigest.isEqual(
            header.toByteArray(StandardCharsets.UTF_8),
            expected.toByteArray(StandardCharsets.UTF_8),
        )
    }

    private fun route(request: Request, output: OutputStream) {
        val target = request.target.ifEmpty { "/" }
        val path = target.split("?", limit = 2)[0]
        val query = parseQuery(target)
        val get = request.method.equals("GET", ignoreCase = true)
        val post = request.method.equals("POST", ignoreCase = true)

        when {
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
            .put("version", "1.2")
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

        // 纯包名启动：走候选解析（快捷方式类 App 没有 launcher activity 也能起来）。
        if (component.isEmpty() && action.isEmpty() && data.isEmpty()) {
            return Apps.launch(context, pkg)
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
        val service = requireService()
        if (!service.wake()) throw IllegalStateException("cannot acquire a wake lock")
        return JSONObject().put("ok", true)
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
