package com.xxt.helper.config

import android.content.Context
import android.content.SharedPreferences

/**
 * 持久化用户设置（调试模式、视频结束额外缓冲秒数、悬浮窗位置）。
 */
object AppPrefs {
    private const val PREF_NAME = "xxt_helper_prefs"
    private const val KEY_DEBUG_MODE = "debug_mode"
    private const val KEY_VIDEO_EXTRA_BUFFER_SEC = "video_extra_buffer_sec"
    private const val KEY_FLOAT_X = "float_x"
    private const val KEY_FLOAT_Y = "float_y"

    const val DEFAULT_DEBUG_MODE = true
    const val DEFAULT_VIDEO_EXTRA_BUFFER_SEC = 15
    const val MIN_VIDEO_EXTRA_BUFFER_SEC = 0
    const val MAX_VIDEO_EXTRA_BUFFER_SEC = 180

    private fun prefs(context: Context): SharedPreferences {
        return context.applicationContext.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
    }

    fun isDebugMode(context: Context): Boolean {
        return prefs(context).getBoolean(KEY_DEBUG_MODE, DEFAULT_DEBUG_MODE)
    }

    fun setDebugMode(context: Context, enabled: Boolean) {
        prefs(context).edit().putBoolean(KEY_DEBUG_MODE, enabled).apply()
    }

    fun getVideoExtraBufferSec(context: Context): Int {
        return prefs(context)
            .getInt(KEY_VIDEO_EXTRA_BUFFER_SEC, DEFAULT_VIDEO_EXTRA_BUFFER_SEC)
            .coerceIn(MIN_VIDEO_EXTRA_BUFFER_SEC, MAX_VIDEO_EXTRA_BUFFER_SEC)
    }

    fun setVideoExtraBufferSec(context: Context, seconds: Int) {
        val clamped = seconds.coerceIn(MIN_VIDEO_EXTRA_BUFFER_SEC, MAX_VIDEO_EXTRA_BUFFER_SEC)
        prefs(context).edit().putInt(KEY_VIDEO_EXTRA_BUFFER_SEC, clamped).apply()
    }

    fun getFloatX(context: Context, defaultX: Int): Int {
        return prefs(context).getInt(KEY_FLOAT_X, defaultX)
    }

    fun getFloatY(context: Context, defaultY: Int): Int {
        return prefs(context).getInt(KEY_FLOAT_Y, defaultY)
    }

    fun saveFloatPosition(context: Context, x: Int, y: Int) {
        prefs(context).edit()
            .putInt(KEY_FLOAT_X, x)
            .putInt(KEY_FLOAT_Y, y)
            .apply()
    }
}
