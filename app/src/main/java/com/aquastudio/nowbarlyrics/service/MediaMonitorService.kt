package com.aquastudio.nowbarlyrics.service

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.SystemClock
import android.service.notification.NotificationListenerService
import com.aquastudio.nowbarlyrics.lyrics.LrcParser
import com.aquastudio.nowbarlyrics.lyrics.LrcRepository
import com.aquastudio.nowbarlyrics.lyrics.LyricLine
import com.aquastudio.nowbarlyrics.state.LyricsStateBus
import com.aquastudio.nowbarlyrics.state.MediaControlHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MediaMonitorService : NotificationListenerService(), MediaControlHandler {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private lateinit var speakerRecognizer: SpeakerLyricRecognizer

    private var currentTrackKey: String = ""
    private var currentTitle: String = ""
    private var currentArtist: String = ""
    private var currentAlbumArt: Bitmap? = null
    private var currentTrackFallback: String = ""
    private var currentLyrics: List<LyricLine> = emptyList()
    private var lastRecognizedText: String = ""
    private var lastRecognizedTimeMs: Long = 0L
    private var syncJob: Job? = null

    private val sessionsChangedListener =
        MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
            attachBestController(controllers.orEmpty())
        }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onMetadataChanged(metadata: MediaMetadata?) {
            handleMetadata(metadata)
        }

        override fun onPlaybackStateChanged(state: PlaybackState?) {
            refreshSyncLoop()
        }
    }

    override fun onCreate() {
        super.onCreate()
        speakerRecognizer = SpeakerLyricRecognizer(this) { text ->
            lastRecognizedText = text
            lastRecognizedTimeMs = SystemClock.elapsedRealtime()
            val playing = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
            if (playing && !LyricsStateBus.isNativeLyricActive()) {
                emitState("🎙 $text", true)
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        LyricsStateBus.mediaControlHandler = this
        mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
        val component = ComponentName(this, MediaMonitorService::class.java)
        try {
            mediaSessionManager?.addOnActiveSessionsChangedListener(sessionsChangedListener, component)
            val controllers = mediaSessionManager?.getActiveSessions(component).orEmpty()
            attachBestController(controllers)
        } catch (_: SecurityException) {
        }
    }

    override fun onListenerDisconnected() {
        speakerRecognizer.stop()
        detachController()
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (_: Exception) {
        }
        LyricsStateBus.mediaControlHandler = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
        speakerRecognizer.stop()
        detachController()
        scope.cancel()
        super.onDestroy()
    }

    private fun attachBestController(controllers: List<MediaController>) {
        val chosen = controllers.firstOrNull {
            it.playbackState?.state == PlaybackState.STATE_PLAYING
        } ?: controllers.firstOrNull()

        if (chosen?.sessionToken == activeController?.sessionToken) {
            refreshSyncLoop()
            return
        }

        detachController()
        activeController = chosen
        activeController?.registerCallback(controllerCallback)
        handleMetadata(activeController?.metadata)
        refreshSyncLoop()
    }

    private fun detachController() {
        syncJob?.cancel()
        speakerRecognizer.stop()
        activeController?.unregisterCallback(controllerCallback)
        activeController = null
    }

    private fun extractAlbumArt(metadata: MediaMetadata?): Bitmap? {
        val raw = metadata?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: metadata?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: return null
        return try {
            Bitmap.createScaledBitmap(raw, 96, 96, true)
        } catch (_: Exception) {
            raw
        }
    }

    private fun handleMetadata(metadata: MediaMetadata?) {
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        if (title.isEmpty()) {
            speakerRecognizer.stop()
            currentTrackKey = ""
            currentTitle = ""
            currentArtist = ""
            currentAlbumArt = null
            currentLyrics = emptyList()
            lastRecognizedText = ""
            LyricsStateBus.clear()
            return
        }

        val trackKey = "$artist|$title|${durationMs / 1000L}"
        val art = extractAlbumArt(metadata)
        if (art != null) {
            currentAlbumArt = art
        }

        if (trackKey == currentTrackKey) {
            val cur = LyricsStateBus.state.value
            if (cur.albumArt == null && currentAlbumArt != null) {
                emitState(cur.displayText, cur.isPlaying)
            }
            return
        }

        LyricsStateBus.clearNativeLyric()
        lastRecognizedText = ""
        lastRecognizedTimeMs = 0L
        currentTrackKey = trackKey
        currentTitle = title
        currentArtist = artist
        currentTrackFallback = if (artist.isNotEmpty()) "$title · $artist" else title
        currentLyrics = emptyList()

        val playing = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
        emitState(currentTrackFallback, playing)

        scope.launch {
            val fetched = LrcRepository.fetchSyncedLyrics(title, artist, durationMs)
            if (currentTrackKey == trackKey) {
                currentLyrics = fetched
                refreshSyncLoop()
            }
        }
    }

    private fun emitState(text: String, isPlaying: Boolean) {
        val displayText = if (LyricsStateBus.isNativeLyricActive()) {
            LyricsStateBus.state.value.displayText.ifBlank { text }
        } else {
            text
        }
        LyricsStateBus.update(
            text = displayText,
            isPlaying = isPlaying,
            hasActiveMedia = true,
            isPreview = false,
            title = currentTitle,
            artist = currentArtist,
            albumArt = currentAlbumArt
        )
    }

    private fun refreshSyncLoop() {
        syncJob?.cancel()
        val controller = activeController ?: return
        val state = controller.playbackState
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING

        if (!isPlaying) {
            speakerRecognizer.stop()
            val adjustedPos = ((state?.position ?: 0L) - AUDIO_LATENCY_OFFSET_MS).coerceAtLeast(0L)
            val text = if (currentLyrics.isNotEmpty() && state != null) {
                LrcParser.findLineAt(currentLyrics, adjustedPos) ?: currentTrackFallback
            } else {
                currentTrackFallback
            }
            if (text.isNotEmpty()) {
                emitState(text, false)
            }
            return
        }

        syncJob = scope.launch {
            while (isActive) {
                val pb = activeController?.playbackState ?: break
                if (pb.state != PlaybackState.STATE_PLAYING) {
                    speakerRecognizer.stop()
                    break
                }

                val useSpeakerRec = !LyricsStateBus.isNativeLyricActive() &&
                    speakerRecognizer.isSpeakerOutputActive() &&
                    speakerRecognizer.hasRecordPermission()

                if (useSpeakerRec) {
                    speakerRecognizer.start()
                    val recFresh = lastRecognizedText.isNotEmpty() &&
                        (SystemClock.elapsedRealtime() - lastRecognizedTimeMs) < 6000L
                    if (recFresh) {
                        emitState("🎙 $lastRecognizedText", true)
                    } else if (currentTrackFallback.isNotEmpty()) {
                        emitState("🎙 辨識中 · $currentTrackFallback", true)
                    }
                } else {
                    speakerRecognizer.stop()
                    val elapsed = SystemClock.elapsedRealtime() - pb.lastPositionUpdateTime
                    val estimatedPos = (
                        pb.position + (elapsed * pb.playbackSpeed).toLong() - AUDIO_LATENCY_OFFSET_MS
                    ).coerceAtLeast(0L)

                    val line = if (currentLyrics.isNotEmpty()) {
                        LrcParser.findLineAt(currentLyrics, estimatedPos) ?: currentTrackFallback
                    } else {
                        currentTrackFallback
                    }

                    if (line.isNotEmpty()) {
                        emitState(line, true)
                    }
                }

                delay(250L)
            }
        }
    }

    override fun onPlayPause() {
        val controller = activeController ?: return
        val isPlaying = controller.playbackState?.state == PlaybackState.STATE_PLAYING
        if (isPlaying) {
            controller.transportControls.pause()
        } else {
            controller.transportControls.play()
        }
    }

    override fun onNext() {
        activeController?.transportControls?.skipToNext()
    }

    override fun onPrevious() {
        activeController?.transportControls?.skipToPrevious()
    }

    companion object {
        private const val AUDIO_LATENCY_OFFSET_MS = 350L
    }
}
