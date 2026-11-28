package com.androidmcp.bridge

import android.content.Context
import android.media.AudioManager
import org.json.JSONObject

/**
 * 媒体流静音。只动 STREAM_MUSIC：铃声、闹钟、通话不受影响，
 * 这才是「把手机静音，别让应用外放」的意思。
 */
object AudioControl {
    private const val KEY_SAVED = "savedMusicVolume"

    fun apply(context: Context, mute: Boolean): JSONObject {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            ?: throw IllegalStateException("audio manager unavailable")
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val current = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        if (mute) {
            if (current > 0) Prefs.setInt(context, KEY_SAVED, current)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        } else {
            var saved = Prefs.intValue(context, KEY_SAVED, -1)
            if (saved <= 0) saved = maxOf(1, max / 3)
            audio.setStreamVolume(AudioManager.STREAM_MUSIC, minOf(saved, max), 0)
        }
        val now = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        return JSONObject()
            .put("ok", true)
            .put("muted", now == 0)
            .put("volume", now)
            .put("max", max)
            .put("restore", Prefs.intValue(context, KEY_SAVED, -1))
    }

    /** 供 App 自身界面显示媒体流是否已静音。 */
    fun muted(context: Context): Boolean {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return false
        return audio.getStreamVolume(AudioManager.STREAM_MUSIC) == 0
    }
}
