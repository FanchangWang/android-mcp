package com.androidmcp.bridge

import android.graphics.Rect
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONArray
import org.json.JSONObject

/** 把无障碍节点树序列化成 router 归一化用的 JSON 结构。 */
object UiTree {
    private const val MAX_NODES = 2500
    private const val MAX_DEPTH = 40

    fun dump(
        root: AccessibilityNodeInfo?,
        width: Int,
        height: Int,
        pkg: String?,
        screenClass: String?,
    ): JSONObject {
        val payload = JSONObject()
            .put("width", width)
            .put("height", height)
            .put("package", pkg ?: "")
            .put("activity", screenClass ?: "")
        if (root == null) {
            payload.put("root", JSONObject())
            return payload
        }
        val counter = intArrayOf(0)
        payload.put("root", serialise(root, 0, counter))
        payload.put("nodeCount", counter[0])
        return payload
    }

    private fun serialise(node: AccessibilityNodeInfo, depth: Int, counter: IntArray): JSONObject {
        counter[0]++
        val rect = Rect()
        node.getBoundsInScreen(rect)
        val bounds = JSONArray().put(rect.left).put(rect.top).put(rect.right).put(rect.bottom)
        val json = JSONObject()
            .put("text", text(node.text))
            .put("desc", text(node.contentDescription))
            .put("id", text(node.viewIdResourceName))
            .put("cls", text(node.className))
            .put("bounds", bounds)
            .put("clickable", node.isClickable)
            .put("enabled", node.isEnabled)
            .put("checked", node.isChecked)
            .put("editable", node.isEditable)
            .put("scrollable", node.isScrollable)
            .put("visible", node.isVisibleToUser)
            .put("focusable", node.isFocusable)

        val children = JSONArray()
        if (depth < MAX_DEPTH && counter[0] < MAX_NODES) {
            for (index in 0 until node.childCount) {
                if (counter[0] >= MAX_NODES) break
                node.getChild(index)?.let { children.put(serialise(it, depth + 1, counter)) }
            }
        }
        json.put("children", children)
        return json
    }

    private fun text(value: CharSequence?): String = value?.toString() ?: ""
}
