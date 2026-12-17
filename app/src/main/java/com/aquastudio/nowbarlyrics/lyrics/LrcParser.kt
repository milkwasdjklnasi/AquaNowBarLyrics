package com.aquastudio.nowbarlyrics.lyrics

data class LyricLine(
    val timeMs: Long,
    val text: String
)

object LrcParser {
    private val TIME_TAG_REGEX = Regex("\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?]")

    fun parse(lrcContent: String?): List<LyricLine> {
        if (lrcContent.isNullOrBlank()) return emptyList()
        val result = mutableListOf<LyricLine>()

        lrcContent.lineSequence().forEach { rawLine ->
            val matches = TIME_TAG_REGEX.findAll(rawLine).toList()
            if (matches.isEmpty()) return@forEach

            val lyricText = rawLine.replace(TIME_TAG_REGEX, "").trim()
            if (lyricText.isEmpty()) return@forEach

            for (match in matches) {
                val min = match.groupValues[1].toLongOrNull() ?: 0L
                val sec = match.groupValues[2].toLongOrNull() ?: 0L
                val fracRaw = match.groupValues[3]
                val millis = when (fracRaw.length) {
                    0 -> 0L
                    1 -> (fracRaw.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracRaw.toLongOrNull() ?: 0L) * 10L
                    else -> fracRaw.take(3).toLongOrNull() ?: 0L
                }
                val totalMs = min * 60_000L + sec * 1_000L + millis
                result.add(LyricLine(totalMs, lyricText))
            }
        }

        return result.sortedBy { it.timeMs }
    }

    fun findLineAt(lines: List<LyricLine>, positionMs: Long): String? {
        if (lines.isEmpty()) return null
        var low = 0
        var high = lines.lastIndex
        var ans = -1

        while (low <= high) {
            val mid = (low + high) ushr 1
            if (lines[mid].timeMs <= positionMs + 150L) {
                ans = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return if (ans >= 0) lines[ans].text else lines.first().text
    }
}
