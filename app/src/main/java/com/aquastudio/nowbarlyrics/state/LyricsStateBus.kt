package com.aquastudio.nowbarlyrics.state

import android.graphics.Bitmap
import android.os.SystemClock
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NowBarState(
    val displayText: String = "",
    val subText: String = "",
    val title: String = "",
    val artist: String = "",
    val albumArt: Bitmap? = null,
    val isPlaying: Boolean = false,
    val hasActiveMedia: Boolean = false,
    val isPreview: Boolean = false,
    val progressPermille: Int = 0,
    val offsetMs: Long = -350L
)

object LyricsStateBus {
    private val _state = MutableStateFlow(NowBarState())
    val state: StateFlow<NowBarState> = _state.asStateFlow()

    var mediaControlHandler: MediaControlHandler? = null

    @Volatile
    private var lastNativeLyricTimeMs: Long = 0L

    fun isNativeLyricActive(timeoutMs: Long = 4500L): Boolean {
        return lastNativeLyricTimeMs > 0L &&
            (SystemClock.elapsedRealtime() - lastNativeLyricTimeMs) < timeoutMs
    }

    fun clearNativeLyric() {
        lastNativeLyricTimeMs = 0L
    }

    fun updateNativeLyric(text: String) {
        val clean = text.trim()
        if (clean.isEmpty()) return
        lastNativeLyricTimeMs = SystemClock.elapsedRealtime()
        val cur = _state.value
        _state.value = cur.copy(
            displayText = clean,
            subText = "",
            hasActiveMedia = true,
            isPreview = false
        )
    }

    fun update(
        text: String,
        isPlaying: Boolean,
        hasActiveMedia: Boolean = true,
        isPreview: Boolean = false,
        title: String = "",
        artist: String = "",
        albumArt: Bitmap? = null,
        subText: String = "",
        progressPermille: Int = 0,
        offsetMs: Long = -350L
    ) {
        _state.value = NowBarState(
            displayText = text,
            subText = subText,
            title = title,
            artist = artist,
            albumArt = albumArt,
            isPlaying = isPlaying,
            hasActiveMedia = hasActiveMedia,
            isPreview = isPreview,
            progressPermille = progressPermille,
            offsetMs = offsetMs
        )
    }

    fun clear() {
        lastNativeLyricTimeMs = 0L
        _state.value = NowBarState()
    }
}

interface MediaControlHandler {
    fun onPlayPause()
    fun onNext()
    fun onPrevious()
    fun onAdjustOffset(deltaMs: Long) {}
    fun onResetOffset() {}
}
