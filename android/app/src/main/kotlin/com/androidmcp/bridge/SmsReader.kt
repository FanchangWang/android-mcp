package com.androidmcp.bridge

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * 只读短信收件箱。默认关闭（见 [Prefs.smsEnabled]），不提供发送能力。
 *
 * 这是公开项目应提供的能力，不是验证码绕过工具：调用方必须显式打开开关，
 * 正文只经 HTTP 返回给本机调用方，不写日志、不落 artifacts。
 */
object SmsReader {
    private val INBOX: Uri = Uri.parse("content://sms/inbox")

    fun query(context: Context, sinceId: Long, limit: Int, unreadOnly: Boolean): JSONObject {
        val projection = arrayOf("_id", "address", "body", "date", "read")
        val clauses = mutableListOf<String>()
        if (sinceId > 0) clauses.add("_id > $sinceId")
        if (unreadOnly) clauses.add("read = 0")
        val selection = clauses.joinToString(" AND ").ifEmpty { null }
        val take = limit.coerceIn(1, 200)

        val items = JSONArray()
        try {
            context.contentResolver.query(INBOX, projection, selection, null, "_id DESC")?.use { cursor ->
                val idIndex = cursor.getColumnIndexOrThrow("_id")
                val addressIndex = cursor.getColumnIndexOrThrow("address")
                val bodyIndex = cursor.getColumnIndexOrThrow("body")
                val dateIndex = cursor.getColumnIndexOrThrow("date")
                val readIndex = cursor.getColumnIndexOrThrow("read")
                while (cursor.moveToNext() && items.length() < take) {
                    items.put(
                        JSONObject()
                            .put("id", cursor.getLong(idIndex))
                            .put("address", cursor.getString(addressIndex) ?: "")
                            .put("body", cursor.getString(bodyIndex) ?: "")
                            .put("date", cursor.getLong(dateIndex))
                            .put("read", cursor.getInt(readIndex) == 1),
                    )
                }
            }
        } catch (error: Exception) {
            return JSONObject()
                .put("ok", false)
                .put("code", "sms_unavailable")
                .put("error", error.message ?: "cannot query the SMS inbox")
        }
        return JSONObject()
            .put("ok", true)
            .put("count", items.length())
            .put("items", items)
            .put("note", "read-only snapshot; body is not logged")
    }
}
