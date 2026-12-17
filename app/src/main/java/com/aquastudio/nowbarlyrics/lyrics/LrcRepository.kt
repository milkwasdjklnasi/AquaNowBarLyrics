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
    private val cache = LruCache<String, List<LyricLine>>(200)
    private const val MAX_DURATION_DIFF_MS = 8000L

    private val JUNK_PATTERNS = listOf(
        Regex("\\((?i)[^)]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.|full|hd|4k|歌詞|動態|純享|官方)[^)]*\\)"),
        Regex("\\[(?i)[^\\]]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.|full|hd|4k|歌詞|動態|純享|官方)[^\\]]*\\]"),
        Regex("（[^）]*）"),
        Regex("【[^】]*】"),
        Regex("(?i)\\s+(feat\\.|ft\\.)\\s+.*$"),
        Regex("(?i)\\s*(official\\s*(music\\s*)?video|official\\s*audio|lyric\\s*video|mv)\\s*$")
    )

    suspend fun fetchSyncedLyrics(
        title: String,
        artist: String,
        durationMs: Long = 0L
    ): List<LyricLine> {
        val cleanTitle = cleanTitleText(title)
        val cleanArtist = cleanArtistText(artist)
        if (cleanTitle.isEmpty()) return emptyList()

        val splitTitle = extractSongPart(cleanTitle)
        val effectiveTitle = if (splitTitle.isNotEmpty()) splitTitle else cleanTitle

        val key = "$cleanArtist|$effectiveTitle|${durationMs / 1000L}".lowercase()
        cache.get(key)?.let { return it }

        val queryFull = if (cleanArtist.isNotEmpty()) "$effectiveTitle $cleanArtist" else effectiveTitle

        val fetched = withContext(Dispatchers.IO) {
            fetchLrcLibExact(effectiveTitle, cleanArtist, durationMs)
                .ifEmpty { fetchLrcLibFuzzy(queryFull, effectiveTitle, durationMs) }
                .ifEmpty { fetchNetEase(queryFull, effectiveTitle, durationMs) }
                .ifEmpty { fetchKugou(queryFull, effectiveTitle, durationMs) }
                .ifEmpty {
                    if (cleanArtist.isNotEmpty()) {
                        fetchNetEase(effectiveTitle, effectiveTitle, durationMs)
                            .ifEmpty { fetchKugou(effectiveTitle, effectiveTitle, durationMs) }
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
        val normTarget = normalizeForCompare(cleanTitleText(targetTitle))
        val normCand = normalizeForCompare(cleanTitleText(candTitle))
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

    private fun cleanArtistText(raw: String): String {
        return raw.replace(Regex("(?i)\\s*-\\s*topic$"), "")
            .replace(Regex("(?i)\\s*vevo$"), "")
            .replace(Regex("(?i)\\s*official$"), "")
            .trim()
    }

    private fun extractSongPart(title: String): String {
        val separators = listOf(" - ", " – ", " — ", "｜", " | ")
        for (sep in separators) {
            if (title.contains(sep)) {
                val parts = title.split(sep).map { it.trim() }.filter { it.isNotEmpty() }
                if (parts.size >= 2) return parts[1]
            }
        }
        return title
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
                val lrcUrl = "https://music.163.com/api/song/lyric?id=$songId&lv=1&kv=1&tv=-1"
                val lrcBody = httpGet(lrcUrl, referer = "https://music.163.com/") ?: continue
                val rawLrc = JSONObject(lrcBody)
                    .optJSONObject("lrc")
                    ?.optString("lyric", "")
                    .orEmpty()
                if (rawLrc.isNotBlank()) {
                    val parsed = LrcParser.parse(rawLrc)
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
                setRequestProperty("User-Agent", "AquaNowBarLyrics/2.3 (Android)")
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
