package com.aquastudio.nowbarlyrics.service

import android.accessibilityservice.AccessibilityService
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import com.aquastudio.nowbarlyrics.state.LyricsStateBus

class LyricsAccessibilityService : AccessibilityService() {

    private var lastUpdateMs = 0L

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        if (event == null) return
        val now = System.currentTimeMillis()
        if (now - lastUpdateMs < 500L) return

        val root = rootInActiveWindow ?: return
        val candidate = findLikelyLyricText(root)
        if (!candidate.isNullOrBlank()) {
            val current = LyricsStateBus.state.value
            if (!current.isPreview && candidate != current.displayText) {
                lastUpdateMs = now
                LyricsStateBus.update(candidate, isPlaying = true)
            }
        }
    }

    private fun findLikelyLyricText(node: AccessibilityNodeInfo?, depth: Int = 0): String? {
        if (node == null || depth > 8) return null
        val viewId = node.viewIdResourceName?.lowercase().orEmpty()
        val text = node.text?.toString()?.trim().orEmpty()

        if (text.length in 2..80 && (viewId.contains("lyric") || viewId.contains("lrc"))) {
            return text
        }

        for (i in 0 until node.childCount) {
            val found = findLikelyLyricText(node.getChild(i), depth + 1)
            if (found != null) return found
        }
        return null
    }

    override fun onInterrupt() {
        // No-op
    }
}
