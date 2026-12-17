package com.aquastudio.nowbarlyrics.lyrics

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object LrcRepository {
    private val cache = LruCache<String, List<LyricLine>>(100)

    private val JUNK_PATTERNS = listOf(
        Regex("\\((?i)[^)]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.)[^)]*\\)"),
        Regex("\\[(?i)[^\\]]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.)[^\\]]*\\]"),
        Regex("【[^】]*】"),
        Regex("(?i)\\s+(feat\\.|ft\\.)\\s+.*$")
    )

    suspend fun fetchSyncedLyrics(title: String, artist: String): List<LyricLine> {
        val cleanTitle = cleanTitleText(title)
        val cleanArtist = cleanArtistText(artist)
        if (cleanTitle.isEmpty()) return emptyList()

        val key = "$cleanArtist|$cleanTitle".lowercase()
        cache.get(key)?.let { return it }

        val fetched = withContext(Dispatchers.IO) {
            fetchExact(cleanTitle, cleanArtist).ifEmpty {
                val queryWithArtist = if (cleanArtist.isNotEmpty()) "$cleanTitle $cleanArtist" else cleanTitle
                fetchFuzzy(queryWithArtist)
            }.ifEmpty {
                if (cleanArtist.isNotEmpty()) fetchFuzzy(cleanTitle) else emptyList()
            }
        }

        if (fetched.isNotEmpty()) {
            cache.put(key, fetched)
        }
        return fetched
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
            .trim()
    }

    private fun fetchExact(title: String, artist: String): List<LyricLine> {
        if (artist.isEmpty()) return emptyList()
        return try {
            val encodedTrack = URLEncoder.encode(title, "UTF-8")
            val encodedArtist = URLEncoder.encode(artist, "UTF-8")
            val urlStr = "https://lrclib.net/api/get?track_name=$encodedTrack&artist_name=$encodedArtist"
            val body = httpGet(urlStr) ?: return emptyList()
            val synced = JSONObject(body).optString("syncedLyrics", "")
            LrcParser.parse(synced)
        } catch (_: Exception) {
            emptyList()
        }
    }

    private fun fetchFuzzy(query: String): List<LyricLine> {
        return try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val urlStr = "https://lrclib.net/api/search?q=$encodedQuery"
            val body = httpGet(urlStr) ?: return emptyList()
            val arr = JSONArray(body)
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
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

    private fun httpGet(urlStr: String): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 6000
            setRequestProperty("User-Agent", "AquaNowBarLyrics/2.0 (Android)")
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
