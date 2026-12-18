package com.aquastudio.nowbarlyrics.service

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.icu.text.Transliterator
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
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
    private var currentTitle: String = ""
    private var currentArtist: String = ""
    private var currentDurationMs: Long = 0L
    private var currentAlbumArt: Bitmap? = null
    private var currentTrackFallback: String = ""
    private var currentLyrics: List<LyricLine> = emptyList()
    private var currentIsJapanese: Boolean = false
    private var currentOffsetMs: Long = DEFAULT_OFFSET_MS
    private var syncJob: Job? = null

    private val offsetPrefs by lazy {
        getSharedPreferences("aqua_track_offsets", Context.MODE_PRIVATE)
    }

    private val s2tTransliterator: Transliterator? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                Transliterator.getInstance("Simplified-Traditional")
            } catch (_: Exception) {
                null
            }
        } else {
            null
        }
    }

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

    private fun containsJapaneseKana(text: String): Boolean {
        return text.any { ch ->
            ch in '\u3040'..'\u309F' || ch in '\u30A0'..'\u30FF'
        }
    }

    private fun toTraditional(text: String, skipIfJapanese: Boolean): String {
        if (text.isBlank()) return text
        if (skipIfJapanese && (currentIsJapanese || containsJapaneseKana(text))) {
            return text
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                s2tTransliterator?.transliterate(text) ?: text
            } catch (_: Exception) {
                text
            }
        } else {
            text
        }
    }

    private fun handleMetadata(metadata: MediaMetadata?) {
        val title = metadata?.getString(MediaMetadata.METADATA_KEY_TITLE).orEmpty().trim()
        val artist = metadata?.getString(MediaMetadata.METADATA_KEY_ARTIST).orEmpty().trim()
        val durationMs = metadata?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L

        if (title.isEmpty()) {
            currentTrackKey = ""
            currentTitle = ""
            currentArtist = ""
            currentDurationMs = 0L
            currentAlbumArt = null
            currentLyrics = emptyList()
            currentIsJapanese = false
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
                emitState(cur.displayText, cur.subText, cur.isPlaying, cur.progressPermille)
            }
            return
        }

        LyricsStateBus.clearNativeLyric()
        currentTrackKey = trackKey
        currentTitle = title
        currentArtist = artist
        currentDurationMs = durationMs
        currentTrackFallback = if (artist.isNotEmpty()) "$title · $artist" else title
        currentLyrics = emptyList()
        currentIsJapanese = containsJapaneseKana(title) || containsJapaneseKana(artist)
        currentOffsetMs = offsetPrefs.getLong(trackKey, DEFAULT_OFFSET_MS)

        val playing = activeController?.playbackState?.state == PlaybackState.STATE_PLAYING
        emitState(currentTrackFallback, "", playing, 0)

        scope.launch {
            val fetched = LrcRepository.fetchSyncedLyrics(title, artist, durationMs)
            if (currentTrackKey == trackKey) {
                currentLyrics = fetched
                if (!currentIsJapanese) {
                    currentIsJapanese = fetched.any { line ->
                        val mainPart = line.toString().substringBefore(LrcRepository.BILINGUAL_DELIMITER)
                        containsJapaneseKana(mainPart)
                    }
                }
                refreshSyncLoop()
            }
        }
    }

    private fun splitBilingual(rawLine: String): Pair<String, String> {
        val idx = rawLine.indexOf(LrcRepository.BILINGUAL_DELIMITER)
        return if (idx >= 0) {
            val main = rawLine.substring(0, idx).trim()
            val sub = rawLine.substring(idx + LrcRepository.BILINGUAL_DELIMITER.length).trim()
            main to sub
        } else {
            rawLine to ""
        }
    }

    private fun emitState(
        text: String,
        subText: String,
        isPlaying: Boolean,
        progressPermille: Int
    ) {
        val nativeActive = LyricsStateBus.isNativeLyricActive()
        val rawMain = if (nativeActive) {
            LyricsStateBus.state.value.displayText.ifBlank { text }
        } else {
            text
        }
        val rawSub = if (nativeActive) "" else subText

        val finalMain = toTraditional(rawMain, skipIfJapanese = true)
        val finalSub = toTraditional(rawSub, skipIfJapanese = false)

        LyricsStateBus.update(
            text = finalMain,
            subText = finalSub,
            isPlaying = isPlaying,
            hasActiveMedia = true,
            isPreview = false,
            title = currentTitle,
            artist = currentArtist,
            albumArt = currentAlbumArt,
            progressPermille = progressPermille,
            offsetMs = currentOffsetMs
        )
    }

    private fun computeProgressPermille(posMs: Long): Int {
        if (currentDurationMs <= 0L) return 0
        return ((posMs.coerceAtLeast(0L) * 1000L) / currentDurationMs).toInt().coerceIn(0, 1000)
    }

    private fun refreshSyncLoop() {
        syncJob?.cancel()
        val controller = activeController ?: return
        val state = controller.playbackState
        val isPlaying = state?.state == PlaybackState.STATE_PLAYING

        if (!isPlaying) {
            val rawPos = state?.position ?: 0L
            val adjustedPos = (rawPos + currentOffsetMs).coerceAtLeast(0L)
            val rawLine = if (currentLyrics.isNotEmpty() && state != null) {
                LrcParser.findLineAt(currentLyrics, adjustedPos) ?: currentTrackFallback
            } else {
                currentTrackFallback
            }
            val (main, sub) = splitBilingual(rawLine)
            if (main.isNotEmpty()) {
                emitState(main, sub, false, computeProgressPermille(rawPos))
            }
            return
        }

        syncJob = scope.launch {
            while (isActive) {
                val pb = activeController?.playbackState ?: break
                if (pb.state != PlaybackState.STATE_PLAYING) break

                val elapsed = SystemClock.elapsedRealtime() - pb.lastPositionUpdateTime
                val rawPos = (pb.position + (elapsed * pb.playbackSpeed).toLong()).coerceAtLeast(0L)
                val adjustedPos = (rawPos + currentOffsetMs).coerceAtLeast(0L)

                val rawLine = if (currentLyrics.isNotEmpty()) {
                    LrcParser.findLineAt(currentLyrics, adjustedPos) ?: currentTrackFallback
                } else {
                    currentTrackFallback
                }
                val (main, sub) = splitBilingual(rawLine)

                if (main.isNotEmpty()) {
                    emitState(main, sub, true, computeProgressPermille(rawPos))
                }
                delay(180L)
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

    override fun onAdjustOffset(deltaMs: Long) {
        currentOffsetMs = (currentOffsetMs + deltaMs).coerceIn(-20_000L, 20_000L)
        if (currentTrackKey.isNotEmpty()) {
            offsetPrefs.edit().putLong(currentTrackKey, currentOffsetMs).apply()
        }
        refreshSyncLoop()
    }

    override fun onResetOffset() {
        currentOffsetMs = DEFAULT_OFFSET_MS
        if (currentTrackKey.isNotEmpty()) {
            offsetPrefs.edit().remove(currentTrackKey).apply()
        }
        refreshSyncLoop()
    }

    companion object {
        private const val DEFAULT_OFFSET_MS = -350L
    }
}
