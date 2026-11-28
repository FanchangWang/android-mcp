package com.androidmcp.bridge

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * PC 发起的权限申请登记处：限流、给轮询用的内存结果，
 * 以及少量历史，保证 App 重启时刚到的那条请求还能被应答。
 */
object PermissionRequests {
    private val LOCK = Any()
    private const val MAX_RESULTS = 20
    private const val PER_PERMISSION_MS = 60_000L
    private const val BATCH_WINDOW_MS = 180_000L
    private const val BATCH_MAX = 2

    private val RECORDS = LinkedHashMap<String, JSONObject>()
    private val LAST_PERMISSION = LinkedHashMap<String, Long>()
    private val BATCHES = LinkedHashMap<String, MutableList<Long>>()
    private var counter = 0

    @Synchronized
    fun create(context: Context, clientId: String?, items: JSONArray): String {
        val id = "pr-" + Integer.toHexString(++counter) + "-" +
            java.lang.Long.toHexString(System.currentTimeMillis() and 0xffffff)
        val record = JSONObject()
            .put("request_id", id)
            .put("client", if (clientId.isNullOrBlank()) "unknown" else clientId.trim())
            .put("host", Discovery.localAddress() ?: "")
            .put("created", System.currentTimeMillis())
            .put("state", "pending_user")
            .put("items", items)
        synchronized(LOCK) {
            RECORDS[id] = record
            trim()
        }
        return id
    }

    @Synchronized
    fun record(id: String): JSONObject? {
        val record = RECORDS[id] ?: return null
        return try {
            JSONObject(record.toString())
        } catch (error: Exception) {
            null
        }
    }

    @Synchronized
    fun finish(id: String, results: JSONArray, state: String?) {
        val record = RECORDS[id] ?: return
        var granted = 0
        var denied = 0
        var pending = 0
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val value = item.optString("state", "")
            if (value == "granted") {
                granted++
            } else if (value.startsWith("denied")) {
                denied++
            } else {
                pending++
            }
        }
        val summary = JSONObject()
            .put("granted", granted)
            .put("denied", denied)
            .put("pending", pending)
        record.put("state", state ?: "finished")
        record.put("results", results)
        record.put("summary", summary)
        record.put("finished", System.currentTimeMillis())
    }

    @Synchronized
    fun poll(id: String): JSONObject {
        val record = RECORDS[id]
            ?: return JSONObject()
                .put("ok", false)
                .put("error", "unknown request_id $id")
                .put("code", "not_found")
        return JSONObject(record.toString()).put("ok", true)
    }

    /** @return 允许继续时返回 null，否则返回给用户看的原因。 */
    @Synchronized
    fun rateCheck(clientId: String?, items: JSONArray): String? {
        val now = System.currentTimeMillis()
        val client = if (clientId.isNullOrBlank()) "unknown" else clientId.trim()

        val batches = BATCHES.getOrPut(client) { ArrayList() }
        while (batches.isNotEmpty() && now - batches[0] > BATCH_WINDOW_MS) batches.removeAt(0)
        if (batches.size >= BATCH_MAX) {
            return "too many permission requests from $client within 3 minutes"
        }

        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            val permission = item.optString("permission", "")
            val last = LAST_PERMISSION["$client|$permission"]
            if (last != null && now - last < PER_PERMISSION_MS) {
                return "permission $permission was requested less than 60s ago"
            }
        }
        for (i in 0 until items.length()) {
            val item = items.optJSONObject(i) ?: continue
            LAST_PERMISSION["$client|${item.optString("permission", "")}"] = now
        }
        batches.add(now)
        return null
    }

    private fun trim() {
        while (RECORDS.size > MAX_RESULTS) {
            val first = RECORDS.keys.first()
            RECORDS.remove(first)
        }
    }
}
