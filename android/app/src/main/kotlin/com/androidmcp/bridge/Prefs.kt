package com.androidmcp.bridge

import android.content.Context
import android.content.SharedPreferences
import java.security.SecureRandom
import java.util.Locale

/** Token、别名、端口。Token 在设备上生成，绝不进仓库。 */
object Prefs {
    private const val FILE = "bridge"
    private const val KEY_TOKEN = "token"
    private const val KEY_ID = "id"
    private const val KEY_ALIAS = "alias"
    private const val KEY_PORT = "port"
    private const val KEY_KEEP_AWAKE = "keepAwake"
    private const val KEY_SMS = "smsEnabled"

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

    private fun randomHex(bytes: Int): String {
        val data = ByteArray(bytes)
        SecureRandom().nextBytes(data)
        return data.joinToString("") { String.format(Locale.US, "%02x", it) }
    }
}
