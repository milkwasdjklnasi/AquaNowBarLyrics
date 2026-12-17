package com.aquastudio.nowbarlyrics.prefs

import android.content.Context

class AppPrefs(context: Context) {
    private val prefs = context.getSharedPreferences("aqua_nowbar_prefs", Context.MODE_PRIVATE)

    var isEnabled: Boolean
        get() = prefs.getBoolean(KEY_ENABLED, false)
        set(value) = prefs.edit().putBoolean(KEY_ENABLED, value).apply()

    var hideInLandscape: Boolean
        get() = prefs.getBoolean(KEY_HIDE_LANDSCAPE, true)
        set(value) = prefs.edit().putBoolean(KEY_HIDE_LANDSCAPE, value).apply()

    var yOffsetDp: Int
        get() = prefs.getInt(KEY_Y_OFFSET, 8)
        set(value) = prefs.edit().putInt(KEY_Y_OFFSET, value).apply()

    var fontSizeSp: Int
        get() = prefs.getInt(KEY_FONT_SIZE, 13)
        set(value) = prefs.edit().putInt(KEY_FONT_SIZE, value).apply()

    var pillAlphaPercent: Int
        get() = prefs.getInt(KEY_ALPHA, 92)
        set(value) = prefs.edit().putInt(KEY_ALPHA, value).apply()

    companion object {
        private const val KEY_ENABLED = "enabled"
        private const val KEY_HIDE_LANDSCAPE = "hide_landscape"
        private const val KEY_Y_OFFSET = "y_offset_dp"
        private const val KEY_FONT_SIZE = "font_size_sp"
        private const val KEY_ALPHA = "pill_alpha"
    }
}
