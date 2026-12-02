package com.androidmcp.bridge

import android.content.Context
import org.json.JSONObject

/**
 * PC 发起的配对请求登记处。只保留内存里的待审请求：
 * 30 秒不确认就过期，令牌只在第一次查询时交出去一次。
 */
object PairRequests {
    /** 请求有效时长：局域网上一次往返足够，拖太久用户也早不在屏幕前了。 */
    const val TTL_MS = 30_000L

    private const val IP_WINDOW_MS = 60_000L
    private const val MAX_RESULTS = 10

    private val LOCK = Any()
    private val RECORDS = LinkedHashMap<String, JSONObject>()
    private val LAST_IP = LinkedHashMap<String, Long>()
    private var counter = 0

    /** id 为 null 时 reason 说明为什么没建成。 */
    data class Created(val id: String?, val reason: String?, val reused: Boolean = false)

    @Synchronized
    fun create(clientId: String, clientName: String, ip: String): Created {
        val now = System.currentTimeMillis()
        prune(now)

        // 同一台电脑重复点「配对」不该弹两个窗：把还在等的那个原样还回去。
        val pending = RECORDS.values.firstOrNull {
            it.optString("state") == "pending_user" && it.optString("client_id") == clientId
        }
        if (pending != null) {
            return Created(pending.optString("request_id"), null, reused = true)
        }

        // 全局只允许一条待审：别人弹窗正开着时再塞一条，用户会点错。
        val otherPending = RECORDS.values.any { it.optString("state") == "pending_user" }
        if (otherPending) {
            return Created(null, "another pairing request is waiting on the phone")
        }

        val last = LAST_IP[ip]
        if (last != null && now - last < IP_WINDOW_MS) {
            return Created(null, "a pairing request from $ip was made less than 60s ago")
        }
        LAST_IP[ip] = now

        val id = "pq-" + Integer.toHexString(++counter) + "-" + java.lang.Long.toHexString(now and 0xffffff)
        val record = JSONObject()
            .put("request_id", id)
            .put("client_id", clientId)
            .put("client_name", clientName)
            .put("ip", ip)
            .put("created", now)
            .put("deadline", now + TTL_MS)
            .put("state", "pending_user")
        RECORDS[id] = record
        trim()
        return Created(id, null)
    }

    @Synchronized
    fun record(id: String): JSONObject? = RECORDS[id]?.let {
        try {
            JSONObject(it.toString())
        } catch (ignored: Exception) {
            null
        }
    }

    /** 用户点了「同意」：签发令牌、写白名单，令牌暂存在记录里等 PC 取一次。 */
    @Synchronized
    fun approve(context: Context, id: String): JSONObject? {
        val record = RECORDS[id] ?: return null
        if (record.optString("state") != "pending_user") return JSONObject(record.toString())
        val clientId = record.optString("client_id").ifBlank { "unknown" }
        val clientName = record.optString("client_name").ifBlank { clientId }
        val ip = record.optString("ip")
        val token = Prefs.newToken()
        val entry = PairedEntry(
            entryId = Prefs.newEntryId(),
            clientId = clientId,
            clientName = clientName,
            ipFirst = ip,
            ipLast = ip,
            created = System.currentTimeMillis(),
            lastSeen = System.currentTimeMillis(),
            tokenHash = Prefs.tokenHash(token),
        )
        if (Prefs.addPaired(context, entry) == null) {
            record.put("state", "denied").put("reason", "pairing list is full (max ${Prefs.MAX_PAIRED})")
            return JSONObject(record.toString()).put("ok", false).put("code", "list_full")
        }
        record.put("state", "approved")
        record.put("entry_id", entry.entryId)
        record.put("token", token)
        return JSONObject(record.toString())
    }

    @Synchronized
    fun deny(id: String, reason: String = "denied by user"): JSONObject? {
        val record = RECORDS[id] ?: return null
        if (record.optString("state") == "pending_user") {
            record.put("state", "denied").put("reason", reason)
        }
        return JSONObject(record.toString())
    }

    /** 页面关掉但没点按钮：按过期处理，避免请求一直挂着。 */
    @Synchronized
    fun abandon(id: String) {
        val record = RECORDS[id] ?: return
        if (record.optString("state") == "pending_user") record.put("state", "expired")
    }

    /**
     * PC 轮询入口。approved 第一次被查时把令牌交出去并从记录里删掉，
     * 之后再查只报状态，不会重复下发凭证。
     */
    @Synchronized
    fun poll(id: String): JSONObject {
        val record = RECORDS[id]
            ?: return JSONObject()
                .put("ok", false)
                .put("error", "unknown request_id $id")
                .put("code", "not_found")
        if (record.optString("state") == "pending_user" &&
            System.currentTimeMillis() > record.optLong("deadline")
        ) {
            record.put("state", "expired")
        }
        val reply = JSONObject(record.toString()).put("ok", true)
        reply.put("remaining_ms", maxOf(0L, record.optLong("deadline") - System.currentTimeMillis()))
        if (record.has("token")) {
            reply.put("token", record.optString("token"))
            record.remove("token")
        }
        return reply
    }

    /** 后台弹窗失败时给页面一个明确状态，PC 侧据此提示用户手动打开 App。 */
    @Synchronized
    fun failedLaunch(id: String, reason: String) {
        val record = RECORDS[id] ?: return
        if (record.optString("state") == "pending_user") {
            record.put("state", "failed_launch").put("reason", reason)
        }
    }

    @Synchronized
    fun pendingCount(): Int = RECORDS.values.count { it.optString("state") == "pending_user" }

    private fun prune(now: Long) {
        for (record in RECORDS.values) {
            if (record.optString("state") == "pending_user" && now > record.optLong("deadline")) {
                record.put("state", "expired")
            }
        }
        val stale = LAST_IP.entries.filter { now - it.value > IP_WINDOW_MS }
        for (entry in stale) LAST_IP.remove(entry.key)
    }

    private fun trim() {
        while (RECORDS.size > MAX_RESULTS) {
            val first = RECORDS.keys.first()
            RECORDS.remove(first)
        }
    }
}
