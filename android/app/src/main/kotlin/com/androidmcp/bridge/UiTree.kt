package com.androidmcp.bridge

import android.graphics.Rect
import android.os.Bundle
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest

/**
 * 把无障碍节点树序列化成 router 归一化用的 JSON 结构。
 *
 * 每个节点带稳定的 `ref`（n0、n1…深度优先），并记录 `ref → 子索引路径`，
 * 供 `/v1/node/action` 重新下钻后执行原生 Action；这样就不必长期缓存
 * AccessibilityNodeInfo（它在窗口变化后随时会失效）。
 */
object UiTree {
    private const val MAX_NODES = 2500
    private const val MAX_DEPTH = 40

    class DumpResult(
        val json: JSONObject,
        val dumpId: String,
        val refs: Map<String, String>,
        val nodes: Map<String, AccessibilityNodeInfo>,
    )

    fun dump(
        root: AccessibilityNodeInfo?,
        width: Int,
        height: Int,
        pkg: String?,
        screenClass: String?,
    ): DumpResult {
        val payload = JSONObject()
            .put("width", width)
            .put("height", height)
            .put("package", pkg ?: "")
            .put("activity", screenClass ?: "")

        if (root == null) {
            payload.put("root", JSONObject())
            payload.put("nodeCount", 0)
            payload.put("truncated", false)
            payload.put("emptyTree", true)
            payload.put("hint", "UI tree unusable, fall back to screenshot")
            val id = digest(payload.toString())
            payload.put("dumpId", id)
            return DumpResult(payload, id, emptyMap(), emptyMap())
        }

        val walk = Walk()
        val tree = serialise(root, "0", 0, walk)
        payload.put("root", tree)
        payload.put("nodeCount", walk.count)
        payload.put("truncated", walk.truncated)
        if (walk.truncated) payload.put("truncationReason", walk.reason)

        val box = Rect()
        root.getBoundsInScreen(box)
        val empty = walk.count <= 1 || box.width() * box.height() == 0
        payload.put("emptyTree", empty)
        if (empty) payload.put("hint", "UI tree unusable, fall back to screenshot")

        val id = digest(payload.toString())
        payload.put("dumpId", id)
        return DumpResult(payload, id, walk.refs, walk.nodes)
    }

    fun performAction(
        target: AccessibilityNodeInfo,
        action: String,
        text: String?,
    ): JSONObject {
        if (!target.isEnabled) return error("node_disabled", "node is disabled")

        val actionId = when (action.lowercase()) {
            "click" -> AccessibilityNodeInfo.ACTION_CLICK
            "long_click" -> AccessibilityNodeInfo.ACTION_LONG_CLICK
            "focus" -> AccessibilityNodeInfo.ACTION_FOCUS
            "scroll_forward" -> AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            "scroll_backward" -> AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            "set_text" -> AccessibilityNodeInfo.ACTION_SET_TEXT
            else -> return error("unsupported", "unknown action $action")
        }

        // 上溯由调用方完成（BridgeAccessibilityService.nodeAction），
        // 这样上层能知道实际命中哪个 ref。

        val performed = if (actionId == AccessibilityNodeInfo.ACTION_SET_TEXT) {
            if (!target.isEditable) return error("node_not_actionable", "node is not editable")
            val arguments = Bundle().apply {
                putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text ?: "")
            }
            target.performAction(actionId, arguments)
        } else {
            target.performAction(actionId)
        }
        if (!performed) return error("node_not_actionable", "performAction returned false for $action")
        return JSONObject().put("ok", true).put("action", action)
    }

    private fun serialise(
        node: AccessibilityNodeInfo,
        path: String,
        depth: Int,
        walk: Walk,
    ): JSONObject {
        val index = walk.count
        walk.count++
        val ref = "n$index"
        walk.refs[ref] = path
        walk.nodes[ref] = node

        val rect = Rect()
        node.getBoundsInScreen(rect)
        val bounds = JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom)

        val actions = JSONArray()
        val actionIds = JSONArray()
        node.actionList?.forEach { action ->
            actionIds.put(action.id)
            action.label?.toString()?.takeIf { it.isNotBlank() }?.let { actions.put(it) }
        }

        val json = JSONObject()
            .put("ref", ref)
            .put("text", text(node.text))
            .put("desc", text(node.contentDescription))
            .put("id", text(node.viewIdResourceName))
            .put("cls", text(node.className))
            .put("bounds", bounds)
            .put("clickable", node.isClickable)
            .put("longClickable", node.isLongClickable)
            .put("enabled", node.isEnabled)
            .put("checked", node.isChecked)
            .put("editable", node.isEditable)
            .put("inputType", node.inputType)
            .put("scrollable", node.isScrollable)
            .put("visible", node.isVisibleToUser)
            .put("focusable", node.isFocusable)
            .put("actions", actions)
            .put("actionIds", actionIds)

        val childCount = node.childCount
        val children = JSONArray()
        if (childCount > 0) {
            if (depth >= MAX_DEPTH) {
                walk.truncated = true
                walk.reason = "max_depth"
            } else {
                for (childIndex in 0 until childCount) {
                    if (walk.count >= MAX_NODES) {
                        walk.truncated = true
                        walk.reason = "max_nodes"
                        break
                    }
                    val child = node.getChild(childIndex) ?: continue
                    children.put(serialise(child, "$path/$childIndex", depth + 1, walk))
                }
            }
        }
        json.put("children", children)
        return json
    }

    private fun digest(text: String): String {
        val sha = MessageDigest.getInstance("SHA-1").digest(text.toByteArray(Charsets.UTF_8))
        val hex = sha.joinToString("") { "%02x".format(it) }
        return "d" + hex.take(10)
    }

    private fun text(value: CharSequence?): String = value?.toString() ?: ""

    private fun error(code: String, message: String): JSONObject =
        JSONObject().put("ok", false).put("code", code).put("error", message)

    private class Walk {
        var count = 0
        var truncated = false
        var reason = ""
        val refs = HashMap<String, String>()
        val nodes = HashMap<String, AccessibilityNodeInfo>()
    }
}
