package com.aquastudio.nowbarlyrics.service

import android.content.ComponentName
import android.content.Context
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
    private var currentTrackKey: String = ""
    private var currentTrackFallback: String = ""
    private var currentLyrics: List<LyricLine> = emptyList()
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
            // Permission not granted yet
        }
    }

    override fun onListenerDisconnected() {
        detachController()
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener)
        } catch (_: Exception) {
        }
        LyricsStateBus.mediaControlHandler = null
        super.onListenerDisconnected()
    }

    override fun onDestroy() {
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
        activeController?.unregisterCallback(controllerCallback)
        activeController = null
    }

    private fun handleMetadata(metadata: MediaMetadata?) {
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
        if (title.isEmpty()) {
            currentTrackKey = ""
            currentLyrics = emptyList()
            LyricsStateBus.clear()
            return
        }

        val trackKey = "$artist|$title"
        if (trackKey == currentTrackKey) return

        currentTrackKey = trackKey
        currentTrackFallback = if (artist.isNotEmpty()) "$title · $artist" else title
        currentLyrics = emptyList()

        val playing = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
        LyricsStateBus.update(currentTrackFallback, isPlaying = playing)

        scope.launch {
            val fetched = LrcRepository.fetchSyncedLyrics(title, artist)
            if (currentTrackKey == trackKey) {
                currentLyrics = fetched
                refreshSyncLoop()
            }
        }
    }

    private fun refreshSyncLoop() {
        syncJob?.cancel()
        val controller = activeController ?: return
        val state = controller.playbackState
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING

        if (!isPlaying) {
            val text = if (currentLyrics.isNotEmpty() && state != null) {
                LrcParser.findLineAt(currentLyrics, state.position) ?: currentTrackFallback
            } else {
                currentTrackFallback
            }
            if (text.isNotEmpty()) {
                LyricsStateBus.update(text, isPlaying = false)
            }
            return
        }

        syncJob = scope.launch {
            while (isActive) {
                val pb = activeController?.playbackState ?: break
                if (pb.state != PlaybackState.STATE_PLAYING) break

                val elapsed = SystemClock.elapsedRealtime() - pb.lastPositionUpdateTime
                val estimatedPos = pb.position + (elapsed * pb.playbackSpeed).toLong()

                val line = if (currentLyrics.isNotEmpty()) {
                    LrcParser.findLineAt(currentLyrics, estimatedPos) ?: currentTrackFallback
                } else {
                    currentTrackFallback
                }

                if (line.isNotEmpty()) {
                    LyricsStateBus.update(line, isPlaying = true)
                }
                delay(300L)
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
}
