package com.aquastudio.nowbarlyrics.service

import android.accessibilityservice.AccessibilityService
import android.graphics.Rect
import android.os.SystemClock
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aquastudio.nowbarlyrics.state.LyricsStateBus

class LyricsAccessibilityService : AccessibilityService() {

    private var lastScanTimeMs: Long = 0L
    private var lastEmittedLine: String = ""

    private val ignoredLabels = setOf(
        "接下來播放", "歌詞", "相關內容", "歌曲", "影片", "訂閱", "分享", "下載", "儲存",
        "up next", "lyrics", "related", "song", "video", "subscribe", "share", "download",
        "來源：lyricfind", "來源：musixmatch", "source: lyricfind", "source: musixmatch"
    )

    private val timePattern = Regex("^\\d{1,2}:\\d{2}(\\s*/\\s*\\d{1,2}:\\d{2})?$")

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg != YTM_PACKAGE && pkg != YT_PACKAGE) return

        val now = SystemClock.elapsedRealtime()
        if (now - lastScanTimeMs < 180L) return
        lastScanTimeMs = now

        val root = rootInActiveWindow ?: return
        try {
            val screenHeight = resources.displayMetrics.heightPixels
            val lyricLine = when (pkg) {
                YTM_PACKAGE -> extractYtmActiveLyric(root, screenHeight)
                YT_PACKAGE -> extractYoutubeCaption(root, screenHeight)
                else -> null
            }
            if (!lyricLine.isNullOrBlank() && lyricLine != lastEmittedLine) {
                lastEmittedLine = lyricLine
                LyricsStateBus.updateNativeLyric(lyricLine)
            }
        } catch (_: Exception) {
        } finally {
            root.recycle()
        }
    }

    override fun onInterrupt() {
    }

    private fun extractYtmActiveLyric(root: AccessibilityNodeInfo, screenHeight: Int): String? {
        val selectedCandidates = mutableListOf<Pair<Int, String>>()
        val viewportCandidates = mutableListOf<Pair<Int, String>>()
        val currentTitle = LyricsStateBus.state.value.title.trim().lowercase()
        val currentArtist = LyricsStateBus.state.value.artist.trim().lowercase()

        val minTop = (screenHeight * 0.14f).toInt()
        val maxBottom = (screenHeight * 0.80f).toInt()
        val focusTop = (screenHeight * 0.18f).toInt()
        val focusBottom = (screenHeight * 0.55f).toInt()

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null) return
            val cls = node.className?.toString().orEmpty()
            val text = node.text?.toString()?.trim().orEmpty()

            if (text.isNotEmpty() && cls.contains("TextView", ignoreCase = true)) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                val inContentArea = rect.top >= minTop && rect.bottom <= maxBottom && rect.height() > 0

                if (inContentArea && isValidLyricText(text, currentTitle, currentArtist)) {
                    if (node.isSelected || node.isFocused) {
                        selectedCandidates.add(rect.top to text)
                    } else if (rect.top in focusTop..focusBottom) {
                        viewportCandidates.add(rect.top to text)
                    }
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    traverse(child)
                    child.recycle()
                }
            }
        }

        traverse(root)

        if (selectedCandidates.isNotEmpty()) {
            return selectedCandidates.minByOrNull { it.first }?.second
        }
        if (viewportCandidates.size >= 2) {
            return viewportCandidates.minByOrNull { it.first }?.second
        }
        return null
    }

    private fun extractYoutubeCaption(root: AccessibilityNodeInfo, screenHeight: Int): String? {
        val currentTitle = LyricsStateBus.state.value.title.trim().lowercase()
        val currentArtist = LyricsStateBus.state.value.artist.trim().lowercase()
        val maxPlayerBottom = (screenHeight * 0.42f).toInt()
        var foundCaption: String? = null

        fun traverse(node: AccessibilityNodeInfo?) {
            if (node == null || foundCaption != null) return
            val viewId = node.viewIdResourceName.orEmpty().lowercase()
            val text = node.text?.toString()?.trim().orEmpty()

            if (text.isNotEmpty() && (viewId.contains("caption") || viewId.contains("subtitle"))) {
                val rect = Rect()
                node.getBoundsInScreen(rect)
                if (rect.top >= 0 && rect.bottom <= maxPlayerBottom &&
                    isValidLyricText(text, currentTitle, currentArtist)
                ) {
                    foundCaption = text.replace("\n", " ")
                    return
                }
            }

            for (i in 0 until node.childCount) {
                val child = node.getChild(i)
                if (child != null) {
                    traverse(child)
                    child.recycle()
                }
            }
        }

        traverse(root)
        return foundCaption
    }

    private fun isValidLyricText(text: String, titleLower: String, artistLower: String): Boolean {
        if (text.length < 2 || text.length > 140) return false
        val lower = text.lowercase()
        if (lower in ignoredLabels) return false
        if (lower.startsWith("來源：") || lower.startsWith("source:")) return false
        if (timePattern.matches(text)) return false
        if (titleLower.isNotEmpty() && lower == titleLower) return false
        if (artistLower.isNotEmpty() && lower == artistLower) return false
        return true
    }

    companion object {
        private const val YTM_PACKAGE = "com.google.android.apps.youtube.music"
        private const val YT_PACKAGE = "com.google.android.youtube"
    }
}
