package com.androidmcp.bridge

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.app.KeyguardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.HardwareBuffer
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.util.DisplayMetrics
import android.util.Log
import android.view.Display
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import android.view.accessibility.AccessibilityWindowInfo
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 唯一能在没有 ADB 的情况下读屏并注入手势的组件。
 * 所有入口都由 HTTP 工作线程调用；必须在主线程做的事会 post 过去并等待结果。
 */
class BridgeAccessibilityService : AccessibilityService() {

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var currentPackage = ""

    @Volatile
    private var currentClass = ""

    /** 最近一次 dump 的 id、ref→子索引路径与 ref→节点，供 /v1/node/action 直接取节点。 */
    @Volatile
    private var lastDumpId = ""

    @Volatile
    private var lastRefs: Map<String, String> = emptyMap()

    @Volatile
    private var lastNodes: Map<String, AccessibilityNodeInfo> = emptyMap()

    private var screenOnView: View? = null

    /**
     * 一个 1px、不可触摸的无障碍悬浮窗，带 FLAG_KEEP_SCREEN_ON。
     * 单纯的 SCREEN_BRIGHT 唤醒锁会被激进的厂商省电策略丢掉（HyperOS 上见过），
     * 而可见的常亮窗口会被尊重，且不需要 ADB。
     */
    fun setKeepScreenOn(enabled: Boolean) {
        if (!enabled) {
            val view = screenOnView ?: return
            val manager = getSystemService(WINDOW_SERVICE) as? WindowManager
            try {
                manager?.removeViewImmediate(view)
            } catch (error: Exception) {
                Log.w(TAG, "cannot remove keep-screen-on view", error)
            }
            screenOnView = null
            return
        }
        if (screenOnView != null) return
        val manager = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return
        val view = View(this)
        val params = WindowManager.LayoutParams(
            1,
            1,
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
            PixelFormat.TRANSLUCENT,
        ).apply { gravity = Gravity.START or Gravity.TOP }
        try {
            manager.addView(view, params)
            screenOnView = view
            Log.i(TAG, "keep-screen-on overlay attached")
        } catch (error: Exception) {
            Log.w(TAG, "cannot attach keep-screen-on overlay", error)
        }
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        val info = serviceInfo
        Log.d(TAG, "service flags=${info?.flags ?: -1} caps=${info?.capabilities ?: -1}")
        // 重装或强停 App 会把 HTTP 服务一起带走；无障碍绑定是唯一一定会回来的，
        // 所以从这里把桥重新拉起来。
        try {
            BridgeService.start(this)
        } catch (ignored: Exception) {
            // Android 12+ 可能拒绝后台启动前台服务，用户可以自己打开 App。
        }
        setKeepScreenOn(Prefs.keepAwake(this))
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        event.packageName?.let { currentPackage = it.toString() }
        if (event.className != null && event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            currentClass = event.className.toString()
        }
    }

    override fun onInterrupt() = Unit

    override fun onDestroy() {
        setKeepScreenOn(false)
        if (instance === this) instance = null
        super.onDestroy()
    }

    fun canTakeScreenshot(): Boolean {
        if (Build.VERSION.SDK_INT < 30) return false
        val info = serviceInfo ?: return false
        return (info.capabilities and AccessibilityServiceInfo.CAPABILITY_CAN_TAKE_SCREENSHOT) != 0
    }

    fun currentPackage(): String = currentPackage

    /**
     * 设置页刚打开时，上一个事件的包名会短暂过期（或停在通知栏上），
     * 回答「屏幕上是什么」时活动窗口更靠谱。
     */
    fun foregroundPackage(): String {
        val root = activeRoot()
        root?.packageName?.let { return it.toString() }
        return currentPackage
    }

    /** 最近一次 TYPE_WINDOW_STATE_CHANGED 的类名，大致就是持有屏幕的 Activity。 */
    fun currentActivityClass(): String = currentClass

    fun screenSize(): IntArray {
        val manager = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return intArrayOf(0, 0)
        if (Build.VERSION.SDK_INT >= 30) {
            val bounds = manager.currentWindowMetrics.bounds
            return intArrayOf(bounds.width(), bounds.height())
        }
        val metrics = DisplayMetrics()
        manager.defaultDisplay.getRealMetrics(metrics)
        return intArrayOf(metrics.widthPixels, metrics.heightPixels)
    }

    fun rotationDegrees(): Int {
        val manager = getSystemService(WINDOW_SERVICE) as? WindowManager ?: return 0
        return when (manager.defaultDisplay.rotation) {
            1 -> 90
            2 -> 180
            3 -> 270
            else -> 0
        }
    }

    /**
     * 活动窗口并不总是关心的那个：通知栏、输入法或状态栏浮层获得焦点时，
     * getRootInActiveWindow() 可能只返回一条 48px。优先选最大的应用窗口，
     * 其次活动窗口，最后才是所有窗口里最大的。
     */
    private fun activeRoot(): AccessibilityNodeInfo? {
        var bestApp: AccessibilityNodeInfo? = null
        var bestAppArea = -1
        var largest: AccessibilityNodeInfo? = null
        var largestArea = -1
        for (window in windows.orEmpty()) {
            val root = window.root ?: continue
            val box = Rect()
            root.getBoundsInScreen(box)
            val area = box.width() * box.height()
            Log.d(TAG, "win type=${window.type} active=${window.isActive} area=$area pkg=${root.packageName}")
            if (window.type == AccessibilityWindowInfo.TYPE_APPLICATION && area > bestAppArea) {
                bestApp = root
                bestAppArea = area
            }
            if (area > largestArea) {
                largest = root
                largestArea = area
            }
        }
        return bestApp ?: largest ?: rootInActiveWindow
    }

    /**
     * 无障碍节点只能在主线程操作：读到的字段会跨线程失效，`performAction`
     * 在 HTTP 工作线程直接调用会稳定返回 false。所有入口统一投到主线程。
     */
    private fun <T> onMain(block: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return block()
        val latch = CountDownLatch(1)
        val box = arrayOfNulls<Any?>(1)
        val errors = arrayOfNulls<Throwable>(1)
        main.post {
            try {
                box[0] = block()
            } catch (error: Throwable) {
                errors[0] = error
            } finally {
                latch.countDown()
            }
        }
        if (!latch.await(15, TimeUnit.SECONDS)) throw IllegalStateException("main thread did not answer in 15s")
        errors[0]?.let { throw it }
        @Suppress("UNCHECKED_CAST")
        return box[0] as T
    }

    fun dump(): JSONObject = onMain { dumpInternal() }

    private fun dumpInternal(): JSONObject {
        val root = activeRoot()
        val size = screenSize()
        var pkg = currentPackage
        var cls = currentClass
        if (root != null) {
            root.packageName?.let { pkg = it.toString() }
            if (cls.isEmpty()) root.className?.let { cls = it.toString() }
        }
        val result = UiTree.dump(root, size[0], size[1], pkg, cls)
        lastDumpId = result.dumpId
        lastRefs = result.refs
        lastNodes = result.nodes
        val payload = result.json
        if (root == null) {
            payload.put("error", "no active window is readable")
        }
        return payload
    }

    /**
     * 原生节点动作：重新 dump 校验 dumpId，再按 ref 路径下钻执行 performAction。
     * 失败不自动回退坐标——由调用方决定要不要换策略。
     */
    fun nodeAction(dumpId: String, ref: String, action: String, text: String?): JSONObject = onMain {
        // 不重新 dump：ref 是上一次 /v1/ui 的编号，重新 dump 会重建节点表、把 ref
        // 指向别的节点。用 lastDumpId 校验屏幕没变，节点实例失效时 performAction
        // 返回 false，上层再重新 dump 即可。
        val currentId = lastDumpId
        if (dumpId.isNotEmpty() && dumpId != currentId) {
            JSONObject()
                .put("ok", false)
                .put("code", "stale_dump")
                .put("error", "screen changed ($dumpId -> $currentId)")
                .put("dumpId", currentId)
        } else {
            val node = lastNodes[ref]
            when {
                node == null -> JSONObject().put("ok", false).put("code", "not_found")
                    .put("error", "no node with ref $ref in dump $currentId")
                else -> {
                    // Compose 把文字标签暴露成独立节点，可点的是外层容器；按文字 ref
                    // 直接点会 performAction=false。上溯到最近的可点祖先，最多 6 层。
                    var target = node!!
                    var hops = 0
                    val clickLike = action.lowercase() == "click" || action.lowercase() == "long_click"
                    if (clickLike && !target.isClickable) {
                        while (!target.isClickable && hops < 6) {
                            val parent = target.parent ?: break
                            target = parent
                            hops++
                        }
                    }
                    val result = UiTree.performAction(target, action, text)
                    if (result.optBoolean("ok")) {
                        val usedRef = lastNodes.entries.firstOrNull { it.value === target }?.key ?: ref
                        result.put("hops", hops).put("usedRef", usedRef)
                    }
                    result.put("dumpId", currentId).put("ref", ref)
                }
            }
        }
    }

    fun tap(x: Int, y: Int, durationMs: Long): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val stroke = GestureDescription.StrokeDescription(path, 0, maxOf(1, durationMs))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Long): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val stroke = GestureDescription.StrokeDescription(path, 0, maxOf(1, durationMs))
        return dispatch(GestureDescription.Builder().addStroke(stroke).build())
    }

    fun gesture(strokes: JSONArray): Boolean {
        val builder = GestureDescription.Builder()
        for (index in 0 until strokes.length()) {
            val stroke = strokes.getJSONObject(index)
            val points = stroke.getJSONArray("points")
            if (points.length() < 2) continue
            val path = Path().apply {
                moveTo(points.getJSONArray(0).getDouble(0).toFloat(), points.getJSONArray(0).getDouble(1).toFloat())
                for (pointIndex in 1 until points.length()) {
                    lineTo(
                        points.getJSONArray(pointIndex).getDouble(0).toFloat(),
                        points.getJSONArray(pointIndex).getDouble(1).toFloat(),
                    )
                }
            }
            val duration = stroke.optLong("duration", 300)
            builder.addStroke(GestureDescription.StrokeDescription(path, 0, maxOf(1, duration)))
        }
        return dispatch(builder.build())
    }

    private fun dispatch(description: GestureDescription): Boolean {
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        main.post {
            dispatchGesture(
                description,
                object : GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        completed.set(true)
                        latch.countDown()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        latch.countDown()
                    }
                },
                null,
            )
        }
        try {
            if (!latch.await(3, TimeUnit.SECONDS)) return false
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            return false
        }
        return completed.get()
    }

    fun setText(value: String): Boolean {
        val target = findEditable(activeRoot()) ?: return false
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        return target.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
    }

    private fun findEditable(node: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        if (node == null) return null
        val focused = node.findFocus(AccessibilityNodeInfo.FOCUS_INPUT)
        if (focused?.isEditable == true) return focused
        if (node.isEditable) return node
        for (index in 0 until node.childCount) {
            findEditable(node.getChild(index))?.let { return it }
        }
        return null
    }

    fun key(name: String?): Boolean = when (name?.trim()?.lowercase() ?: "") {
        "back" -> performGlobalAction(GLOBAL_ACTION_BACK)
        "home" -> performGlobalAction(GLOBAL_ACTION_HOME)
        "recents" -> performGlobalAction(GLOBAL_ACTION_RECENTS)
        "notifications" -> performGlobalAction(GLOBAL_ACTION_NOTIFICATIONS)
        "quick_settings" -> performGlobalAction(GLOBAL_ACTION_QUICK_SETTINGS)
        else -> false
    }

    @Suppress("DEPRECATION")
    fun wake(): Boolean {
        val manager = getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return false
        if (manager.isInteractive) return true
        manager.newWakeLock(
            PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                PowerManager.ACQUIRE_CAUSES_WAKEUP or
                PowerManager.ON_AFTER_RELEASE,
            "androidmcp:wake",
        ).acquire(10_000L)
        return true
    }

    fun locked(): Boolean {
        val manager = getSystemService(Context.KEYGUARD_SERVICE) as? KeyguardManager
        return manager?.isKeyguardLocked == true
    }

    fun screenshot(): ByteArray {
        if (Build.VERSION.SDK_INT < 30) {
            throw IllegalStateException("screenshots require Android 11 (API 30)")
        }
        val latch = CountDownLatch(1)
        val data = arrayOfNulls<ByteArray>(1)
        val error = arrayOfNulls<String>(1)
        main.post {
            if (Build.VERSION.SDK_INT < 30) {
                error[0] = "API too old"
                latch.countDown()
                return@post
            }
            takeScreenshot(Display.DEFAULT_DISPLAY, mainExecutor, object : TakeScreenshotCallback {
                override fun onSuccess(result: ScreenshotResult) {
                    val buffer = result.hardwareBuffer
                    val stream = ByteArrayOutputStream()
                    try {
                        val bitmap = Bitmap.wrapHardwareBuffer(buffer, result.colorSpace)
                        bitmap?.copy(Bitmap.Config.ARGB_8888, false)?.let { copy ->
                            copy.compress(Bitmap.CompressFormat.PNG, 100, stream)
                            copy.recycle()
                        }
                    } finally {
                        buffer?.close()
                    }
                    data[0] = stream.toByteArray()
                    latch.countDown()
                }

                override fun onFailure(code: Int) {
                    error[0] = "takeScreenshot failed, code $code"
                    latch.countDown()
                }
            })
        }
        try {
            if (!latch.await(8, TimeUnit.SECONDS)) throw IllegalStateException("screenshot timed out")
        } catch (interrupted: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IllegalStateException("screenshot interrupted")
        }
        return data[0] ?: throw IllegalStateException(error[0] ?: "screenshot unavailable")
    }

    companion object {
        private const val TAG = "AndroidMcpBridge"

        @Volatile
        private var instance: BridgeAccessibilityService? = null

        @JvmStatic
        fun get(): BridgeAccessibilityService? = instance
    }
}
