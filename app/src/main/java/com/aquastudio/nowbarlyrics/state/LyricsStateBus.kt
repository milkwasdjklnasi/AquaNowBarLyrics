package com.aquastudio.nowbarlyrics.state

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class NowBarState(
    val displayText: String = "",
    val isPlaying: Boolean = false,
    val hasActiveMedia: Boolean = false,
    val isPreview: Boolean = false
)

object LyricsStateBus {
    private val _state = MutableStateFlow(NowBarState())
    val state: StateFlow<NowBarState> = _state.asStateFlow()

    var mediaControlHandler: MediaControlHandler? = null

    fun update(
        text: String,
        isPlaying: Boolean,
        hasActiveMedia: Boolean = true,
        isPreview: Boolean = false
    ) {
        _state.value = NowBarState(
            displayText = text,
            isPlaying = isPlaying,
            hasActiveMedia = hasActiveMedia,
            isPreview = isPreview
        )
    }

    fun clear() {
        _state.value = NowBarState()
    }
}

interface MediaControlHandler {
    fun onPlayPause()
    fun onNext()
    fun onPrevious()
}
