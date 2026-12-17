package com.aquastudio.nowbarlyrics.lyrics

import android.util.Base64
import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

object LrcRepository {
    const val BILINGUAL_DELIMITER = " ||| "

    private val cache = LruCache<String, List<LyricLine>>(200)
    private const val MAX_DURATION_DIFF_MS = 10000L

    private val JUNK_PATTERNS = listOf(
        Regex("《[^》]*》"),
        Regex("「[^」]*」"),
        Regex("【[^】]*】"),
        Regex("（[^）]*）"),
        Regex("\\((?i)[^)]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.|full|hd|4k|歌詞|動態|純享|官方|主題曲|片尾曲|插曲)[^)]*\\)"),
        Regex("\\[(?i)[^\\]]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.|full|hd|4k|歌詞|動態|純享|官方|主題曲|片尾曲|插曲)[^\\]]*\\]"),
        Regex("(?i)\\s+(feat\\.|ft\\.)\\s+.*$"),
        Regex("(?i)\\s*(official\\s*(music\\s*)?video|official\\s*audio|lyric\\s*video|mv)\\s*$")
    )

    private val LRC_LINE_REGEX = Regex("^\\[(\\d{1,2}):(\\d{2})(?:\\.(\\d{1,3}))?\\](.*)$")

    suspend fun fetchSyncedLyrics(
        title: String,
        artist: String,
        durationMs: Long = 0L
    ): List<LyricLine> {
        val cleanRawTitle = cleanTitleText(title)
        val cleanRawArtist = cleanArtistText(artist)
        if (cleanRawTitle.isEmpty()) return emptyList()

        val (splitArtist, splitTitle) = splitArtistAndTitle(cleanRawTitle)
        val effectiveTitle = if (splitTitle.isNotEmpty()) stripAllParens(splitTitle) else stripAllParens(cleanRawTitle)
        val effectiveArtist = when {
            splitArtist.isNotEmpty() -> stripAllParens(splitArtist)
            cleanRawArtist.isNotEmpty() -> stripAllParens(cleanRawArtist)
            else -> ""
        }

        if (effectiveTitle.isEmpty()) return emptyList()

        val key = "$effectiveArtist|$effectiveTitle|${durationMs / 1000L}".lowercase()
        cache.get(key)?.let { return it }

        val queryFull = if (effectiveArtist.isNotEmpty()) "$effectiveTitle $effectiveArtist" else effectiveTitle

        val fetched = withContext(Dispatchers.IO) {
            fetchNetEase(queryFull, effectiveTitle, durationMs)
                .ifEmpty { fetchLrcLibExact(effectiveTitle, effectiveArtist, durationMs) }
                .ifEmpty { fetchLrcLibFuzzy(queryFull, effectiveTitle, durationMs) }
                .ifEmpty { fetchKugou(queryFull, effectiveTitle, durationMs) }
                .ifEmpty {
                    if (effectiveArtist.isNotEmpty()) {
                        fetchNetEase(effectiveTitle, effectiveTitle, durationMs)
                            .ifEmpty { fetchKugou(effectiveTitle, effectiveTitle, durationMs) }
                            .ifEmpty { fetchLrcLibFuzzy(effectiveTitle, effectiveTitle, durationMs) }
                    } else {
                        emptyList()
                    }
                }
        }

        cache.put(key, fetched)
        return fetched
    }

    private fun isCandidateMatch(
        targetTitle: String,
        targetDurationMs: Long,
        candTitle: String,
        candDurationMs: Long
    ): Boolean {
        val normTarget = normalizeForCompare(stripAllParens(cleanTitleText(targetTitle)))
        val normCand = normalizeForCompare(stripAllParens(cleanTitleText(candTitle)))
        if (normTarget.isEmpty() || normCand.isEmpty()) return false

        val titleOk = when {
            normCand == normTarget -> true
            normTarget.length >= 2 && normCand.contains(normTarget) &&
                normCand.length <= normTarget.length * 2 -> true
            normCand.length >= 2 && normTarget.contains(normCand) &&
                normTarget.length <= normCand.length * 2 -> true
            else -> false
        }
        if (!titleOk) return false

        if (targetDurationMs > 0L && candDurationMs > 0L) {
            if (abs(targetDurationMs - candDurationMs) > MAX_DURATION_DIFF_MS) {
                return false
            }
        }
        return true
    }

    private fun normalizeForCompare(raw: String): String {
        return raw.lowercase().replace(Regex("[^\\p{L}\\p{N}]"), "")
    }

    private fun cleanTitleText(raw: String): String {
        var result = raw.trim()
        for (regex in JUNK_PATTERNS) {
            result = result.replace(regex, "")
        }
        return result.replace(Regex("\\s{2,}"), " ").trim()
    }

    private fun stripAllParens(raw: String): String {
        return raw.replace(Regex("\\([^)]*\\)"), "")
            .replace(Regex("\\[[^\\]]*\\]"), "")
            .replace(Regex("\\s{2,}"), " ")
            .trim()
    }

    private fun cleanArtistText(raw: String): String {
        return raw.replace(Regex("(?i)\\s*-\\s*topic$"), "")
            .replace(Regex("(?i)\\s*vevo$"), "")
            .replace(Regex("(?i)\\s*official$"), "")
            .trim()
    }

    private fun splitArtistAndTitle(title: String): Pair<String, String> {
        val separators = listOf(" - ", " – ", " — ", "｜", " | ")
        for (sep in separators) {
            if (title.contains(sep)) {
                val parts = title.split(sep).map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size >= 2) {
                    return parts[0] to parts[1]
                }
            }
        }
        return "" to title
    }

    private fun mergeBilingualLrc(rawLrc: String, rawTrans: String): String {
        if (rawTrans.isBlank()) return rawLrc
        val transMap = linkedMapOf<Long, String>()
        for (line in rawTrans.lines()) {
            val match = LRC_LINE_REGEX.find(line.trim()) ?: continue
            val min = match.groupValues[1].toLongOrNull() ?: continue
            val sec = match.groupValues[2].toLongOrNull() ?: continue
            val frac = match.groupValues[3]
            val ms = when (frac.length) {
                0 -> 0L
                1 -> (frac.toLongOrNull() ?: 0L) * 100L
                2 -> (frac.toLongOrNull() ?: 0L) * 10L
                else -> (frac.take(3).toLongOrNull() ?: 0L)
            }
            val totalMs = min * 60_000L + sec * 1000L + ms
            val text = match.groupValues[4].trim()
            if (text.isNotEmpty()) {
                transMap[totalMs] = text
            }
        }
        if (transMap.isEmpty()) return rawLrc

        val merged = StringBuilder()
        for (line in rawLrc.lines()) {
            val trimmed = line.trim()
            val match = LRC_LINE_REGEX.find(trimmed)
            if (match == null) {
                merged.appendLine(line)
                continue
            }
            val min = match.groupValues[1].toLongOrNull() ?: 0L
            val sec = match.groupValues[2].toLongOrNull() ?: 0L
            val frac = match.groupValues[3]
            val ms = when (frac.length) {
                0 -> 0L
                1 -> (frac.toLongOrNull() ?: 0L) * 100L
                2 -> (frac.toLongOrNull() ?: 0L) * 10L
                else -> (frac.take(3).toLongOrNull() ?: 0L)
            }
            val totalMs = min * 60_000L + sec * 1000L + ms
            val mainText = match.groupValues[4].trim()

            val nearestTrans = transMap.entries
                .minByOrNull { abs(it.key - totalMs) }
                ?.takeIf { abs(it.key - totalMs) <= 450L }
                ?.value

            if (mainText.isNotEmpty() && !nearestTrans.isNullOrBlank() &&
                !mainText.equals(nearestTrans, ignoreCase = true)
            ) {
                val tagEnd = trimmed.indexOf(']') + 1
                val timeTag = trimmed.substring(0, tagEnd)
                merged.appendLine("$timeTag$mainText$BILINGUAL_DELIMITER$nearestTrans")
            } else {
                merged.appendLine(trimmed)
            }
        }
        return merged.toString()
    }

    private fun fetchLrcLibExact(
        title: String,
        artist: String,
        targetDurationMs: Long
    ): List<LyricLine> {
        if (artist.isEmpty()) return emptyList()
        return try {
            val encodedTrack = URLEncoder.encode(title, "UTF-8")
            val encodedArtist = URLEncoder.encode(artist, "UTF-8")
            val urlStr = "https://lrclib.net/api/get?track_name=$encodedTrack&artist_name=$encodedArtist"
            val body = httpGet(urlStr) ?: return emptyList()
            val obj = JSONObject(body)
            val candTitle = obj.optString("trackName", title)
            val candDurMs = (obj.optDouble("duration", 0.0) * 1000.0).toLong()
            if (!isCandidateMatch(title, targetDurationMs, candTitle, candDurMs)) {
                return emptyList()
            }
            val synced = obj.optString("syncedLyrics", "")
            LrcParser.parse(synced)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchLrcLibFuzzy(
        query: String,
        targetTitle: String,
        targetDurationMs: Long
    ): List<LyricLine> {
        return try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val urlStr = "https://lrclib.net/api/search?q=$encodedQuery"
            val body = httpGet(urlStr) ?: return emptyList()
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val candTitle = item.optString("trackName", "")
                val candDurMs = (item.optDouble("duration", 0.0) * 1000.0).toLong()
                if (!isCandidateMatch(targetTitle, targetDurationMs, candTitle, candDurMs)) {
                    continue
                }
                val synced = item.optString("syncedLyrics", "")
                if (synced.isNotBlank()) {
                    val parsed = LrcParser.parse(synced)
                    if (parsed.isNotEmpty()) return parsed
                }
            }
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchNetEase(
        query: String,
        targetTitle: String,
        targetDurationMs: Long
    ): List<LyricLine> {
        return try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "https://music.163.com/api/search/get/web?csrf_token=&s=$encodedQuery&type=1&offset=0&total=true&limit=6"
            val searchBody = httpGet(searchUrl, referer = "https://music.163.com/") ?: return emptyList()
            val songs = JSONObject(searchBody)
                .optJSONObject("result")
                ?.optJSONArray("songs") ?: return emptyList()

            val maxTry = minOf(songs.length(), 6)
            for (i in 0 until maxTry) {
                val song = songs.optJSONObject(i) ?: continue
                val candTitle = song.optString("name", "")
                val candDurMs = song.optLong("duration", 0L)
                if (!isCandidateMatch(targetTitle, targetDurationMs, candTitle, candDurMs)) {
                    continue
                }
                val songId = song.optLong("id", -1L)
                if (songId <= 0L) continue
                val lrcUrl = "https://music.163.com/api/song/lyric?id=$songId&lv=1&kv=1&tv=1"
                val lrcBody = httpGet(lrcUrl, referer = "https://music.163.com/") ?: continue
                val json = JSONObject(lrcBody)
                val rawLrc = json.optJSONObject("lrc")?.optString("lyric", "").orEmpty()
                val rawTrans = json.optJSONObject("tlyric")?.optString("lyric", "").orEmpty()
                if (rawLrc.isNotBlank()) {
                    val combined = mergeBilingualLrc(rawLrc, rawTrans)
                    val parsed = LrcParser.parse(combined)
                    if (parsed.isNotEmpty()) return parsed
                }
            }
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchKugou(
        query: String,
        targetTitle: String,
        targetDurationMs: Long
    ): List<LyricLine> {
        return try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "https://mobilecdn.kugou.com/api/v3/search/song?format=json&keyword=$encodedQuery&page=1&pagesize=5"
            val searchBody = httpGet(searchUrl) ?: return emptyList()
            val infoArr = JSONObject(searchBody)
                .optJSONObject("data")
                ?.optJSONArray("info") ?: return emptyList()

            val maxTry = minOf(infoArr.length(), 5)
            for (i in 0 until maxTry) {
                val item = infoArr.optJSONObject(i) ?: continue
                val candTitle = item.optString("songname", "")
                val candDurMs = item.optLong("duration", 0L) * 1000L
                if (!isCandidateMatch(targetTitle, targetDurationMs, candTitle, candDurMs)) {
                    continue
                }
                val hash = item.optString("hash", "")
                if (hash.isEmpty()) continue

                val candUrl = "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=$encodedQuery&duration=$candDurMs&hash=$hash"
                val candBody = httpGet(candUrl) ?: continue
                val candidates = JSONObject(candBody).optJSONArray("candidates") ?: continue
                if (candidates.length() == 0) continue

                val cand = candidates.optJSONObject(0) ?: continue
                val id = cand.optString("id", "")
                val accessKey = cand.optString("accesskey", "")
                if (id.isEmpty() || accessKey.isEmpty()) continue

                val dlUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$accessKey&fmt=lrc&charset=utf8"
                val dlBody = httpGet(dlUrl) ?: continue
                val encodedContent = JSONObject(dlBody).optString("content", "")
                if (encodedContent.isBlank()) continue

                val decodedLrc = String(Base64.decode(encodedContent, Base64.DEFAULT), Charsets.UTF_8)
                val parsed = LrcParser.parse(decodedLrc)
                if (parsed.isNotEmpty()) return parsed
            }
            emptyList()
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun httpGet(urlStr: String, referer: String? = null): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 5000
            readTimeout = 5000
            if (referer != null) {
                setRequestProperty("Referer", referer)
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"
                )
            } else {
                setRequestProperty("User-Agent", "AquaNowBarLyrics/3.0 (Android)")
            }
        }
        return try {
            if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                conn.inputStream.bufferedReader().use { it.readText() }
            } else {
                null
            }
        } finally {
            conn.disconnect()
        }
    }
}
