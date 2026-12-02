package com.androidmcp.bridge

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale

/** 一条已配对的电脑。只存 token 的哈希，撤销即失效。 */
data class PairedEntry(
    val entryId: String,
    val clientId: String,
    val clientName: String,
    val ipFirst: String,
    val ipLast: String,
    val created: Long,
    val lastSeen: Long,
    val tokenHash: String,
)

/** Token、别名、端口、配对白名单。Token 在设备上生成，绝不进仓库。 */
object Prefs {
    private const val FILE = "bridge"
    private const val KEY_TOKEN = "token"
    private const val KEY_ID = "id"
    private const val KEY_ALIAS = "alias"
    private const val KEY_PORT = "port"
    private const val KEY_KEEP_AWAKE = "keepAwake"
    private const val KEY_SMS = "smsEnabled"
    private const val KEY_PAIRED = "pairedDevices"
    private const val KEY_REVOKED = "revokedHashes"

    /** 白名单上限：手机屏幕就这么大，8 台够用，满了先撤销。 */
    const val MAX_PAIRED = 8

    private fun sp(context: Context): SharedPreferences =
        context.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    @Synchronized
    fun token(context: Context): String {
        var token = sp(context).getString(KEY_TOKEN, null)
        if (token == null || token.length < 16) {
            token = randomHex(32)
            sp(context).edit().putString(KEY_TOKEN, token).apply()
        }
        return token
    }

    @Synchronized
    fun rotateToken(context: Context): String {
        val token = randomHex(32)
        sp(context).edit().putString(KEY_TOKEN, token).apply()
        return token
    }

    @Synchronized
    fun id(context: Context): String {
        var id = sp(context).getString(KEY_ID, null)
        if (id == null) {
            id = "mcp-" + randomHex(4)
            sp(context).edit().putString(KEY_ID, id).apply()
        }
        return id
    }

    fun alias(context: Context): String = sp(context).getString(KEY_ALIAS, "phone") ?: "phone"

    fun port(context: Context): Int = sp(context).getInt(KEY_PORT, 8765)

    /** 整段桥会话期间保持屏幕常亮（不依赖 ADB）。 */
    fun keepAwake(context: Context): Boolean = sp(context).getBoolean(KEY_KEEP_AWAKE, true)

    fun setKeepAwake(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY_KEEP_AWAKE, enabled).apply()
    }

    /**
     * 短信读取默认关：能力存在，但要用户在设置页显式打开。
     * 读到的正文不写日志、不落 artifacts。
     */
    fun smsEnabled(context: Context): Boolean = sp(context).getBoolean(KEY_SMS, false)

    fun setSmsEnabled(context: Context, enabled: Boolean) {
        sp(context).edit().putBoolean(KEY_SMS, enabled).apply()
    }

    /** 小整数槽位，例如静音前的音量，用于恢复。 */
    fun intValue(context: Context, key: String, fallback: Int): Int = sp(context).getInt(key, fallback)

    fun setInt(context: Context, key: String, value: Int) {
        sp(context).edit().putInt(key, value).apply()
    }

    // ------------------------------------------------------------ paired devices
    /** 已配对的电脑，按最近使用排序（新的在前）。 */
    @Synchronized
    fun paired(context: Context): List<PairedEntry> {
        val raw = sp(context).getString(KEY_PAIRED, null) ?: return emptyList()
        return try {
            val array = JSONArray(raw)
            (0 until array.length()).mapNotNull { index ->
                val item = array.optJSONObject(index) ?: return@mapNotNull null
                PairedEntry(
                    entryId = item.optString("entry_id"),
                    clientId = item.optString("client_id"),
                    clientName = item.optString("client_name"),
                    ipFirst = item.optString("ip_first"),
                    ipLast = item.optString("ip_last"),
                    created = item.optLong("created"),
                    lastSeen = item.optLong("last_seen"),
                    tokenHash = item.optString("token_hash"),
                )
            }.sortedByDescending { it.lastSeen }
        } catch (ignored: Exception) {
            emptyList()
        }
    }

    /** 满额返回 null，由调用方拒绝并提示先撤销。 */
    @Synchronized
    fun addPaired(context: Context, entry: PairedEntry): PairedEntry? {
        val current = paired(context)
        if (current.any { it.clientId == entry.clientId }) {
            // 同 client_id 只保留一条：新令牌替换旧的，避免同一台电脑留下两份授权。
            val filtered = current.filterNot { it.clientId == entry.clientId }
            write(context, filtered + entry)
            return entry
        }
        if (current.size >= MAX_PAIRED) return null
        write(context, current + entry)
        return entry
    }

    @Synchronized
    fun removePaired(context: Context, entryId: String): Boolean {
        val current = paired(context)
        val target = current.firstOrNull { it.entryId == entryId } ?: return false
        rememberRevoked(context, target.tokenHash)
        write(context, current.filterNot { it.entryId == entryId })
        return true
    }

    @Synchronized
    fun clearPaired(context: Context) {
        for (entry in paired(context)) rememberRevoked(context, entry.tokenHash)
        sp(context).edit().remove(KEY_PAIRED).apply()
    }

    /**
     * 记住撤销过的令牌哈希，只用于把 401 报成 paired_revoked，
     * 让 PC 知道「是你被撤销了」而不是「令牌抄错」。
     */
    @Synchronized
    fun rememberRevoked(context: Context, tokenHash: String) {
        if (tokenHash.isEmpty()) return
        val array = JSONArray(sp(context).getString(KEY_REVOKED, null) ?: "[]")
        val kept = JSONArray()
        kept.put(tokenHash)
        // 只留最近 20 条：撤销记录本来就是一次性提示，不值得无限增长。
        for (i in 0 until minOf(array.length(), 19)) {
            val value = array.optString(i)
            if (value.isNotEmpty() && value != tokenHash) kept.put(value)
        }
        sp(context).edit().putString(KEY_REVOKED, kept.toString()).apply()
    }

    @Synchronized
    fun isRevoked(context: Context, tokenHash: String): Boolean {
        val array = JSONArray(sp(context).getString(KEY_REVOKED, null) ?: "[]")
        for (i in 0 until array.length()) {
            if (array.optString(i) == tokenHash) return true
        }
        return false
    }

    /** 每次带令牌访问时刷新最近使用时间与来源 IP，撤销列表按它排序。 */
    @Synchronized
    fun touchPaired(context: Context, entryId: String, ip: String) {
        val current = paired(context)
        val target = current.firstOrNull { it.entryId == entryId } ?: return
        val now = System.currentTimeMillis()
        // 同一个来源一分钟内的连续调用不重复落盘：读屏一次动辄几十个请求，
        // 每次都重写整个白名单会把主线程拖住。
        if ((ip.isBlank() || ip == target.ipLast) && now - target.lastSeen < 60_000L) return
        val updated = target.copy(lastSeen = now, ipLast = ip.ifBlank { target.ipLast })
        write(context, current.map { if (it.entryId == entryId) updated else it })
    }

    private fun write(context: Context, entries: List<PairedEntry>) {
        val array = JSONArray()
        for (entry in entries) {
            array.put(
                JSONObject()
                    .put("entry_id", entry.entryId)
                    .put("client_id", entry.clientId)
                    .put("client_name", entry.clientName)
                    .put("ip_first", entry.ipFirst)
                    .put("ip_last", entry.ipLast)
                    .put("created", entry.created)
                    .put("last_seen", entry.lastSeen)
                    .put("token_hash", entry.tokenHash),
            )
        }
        sp(context).edit().putString(KEY_PAIRED, array.toString()).apply()
    }

    // ------------------------------------------------------------ helpers
    fun newToken(): String = randomHex(32)

    fun newEntryId(): String = "pe-" + randomHex(6)

    fun tokenHash(token: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { String.format(Locale.US, "%02x", it) }
    }

    fun hashEquals(left: String, right: String): Boolean = MessageDigest.isEqual(
        left.toByteArray(Charsets.UTF_8),
        right.toByteArray(Charsets.UTF_8),
    )

    private fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        SecureRandom().nextBytes(data)
        return data.joinToString("") { String.format(Locale.US, "%02x", it) }
    }
}
