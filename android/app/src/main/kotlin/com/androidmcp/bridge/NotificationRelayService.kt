package com.androidmcp.bridge

import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import org.json.JSONArray
import org.json.JSONObject
import java.util.Collections

/** 保留最近若干条通知，任务据此从通知栏确认结果。 */
class NotificationRelayService : NotificationListenerService() {

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
    }

    override fun onListenerDisconnected() {
        connected = false
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val notification = sbn?.notification ?: return
        val item = JSONObject()
            .put("package", sbn.packageName)
            .put("postedAt", sbn.postTime)
            .put("title", notification.extras.getCharSequence("android.title")?.toString() ?: "")
            .put("text", notification.extras.getCharSequence("android.text")?.toString() ?: "")
        synchronized(RECENT) {
            RECENT.add(0, item)
            while (RECENT.size > LIMIT) RECENT.removeAt(RECENT.size - 1)
        }
    }

    companion object {
        private const val LIMIT = 40

        @Volatile
        var connected: Boolean = false
            private set

        private val RECENT: MutableList<JSONObject> = Collections.synchronizedList(ArrayList())

        @JvmStatic
        fun isConnected(): Boolean = connected

        @JvmStatic
        fun snapshot(limit: Int): JSONArray {
            val array = JSONArray()
            synchronized(RECENT) {
                for (index in 0 until minOf(limit, RECENT.size)) array.put(RECENT[index])
            }
            return array
        }
    }
}
