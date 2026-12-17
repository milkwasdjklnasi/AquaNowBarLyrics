package com.aquastudio.nowbarlyrics.lyrics

import android.util.LruCache
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

object LrcRepository {
    private val cache = LruCache<String, List<LyricLine>>(50)

    suspend fun fetchSyncedLyrics(title: String, artist: String): List<LyricLine> {
        val cleanTitle = title.trim()
        val cleanArtist = artist.trim()
        if (cleanTitle.isEmpty()) return emptyList()

        val key = "$cleanArtist|$cleanTitle".lowercase()
        cache.get(key)?.let { return it }

        val fetched = withContext(Dispatchers.IO) {
            try {
                val encodedTrack = URLEncoder.encode(cleanTitle, "UTF-8")
                val encodedArtist = URLEncoder.encode(cleanArtist, "UTF-8")
                val urlStr = "https://lrclib.net/api/get?track_name=$encodedTrack&artist_name=$encodedArtist"
                val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                    requestMethod = "GET"
                    connectTimeout = 5000
                    readTimeout = 5000
                    setRequestProperty("User-Agent", "AquaNowBarLyrics/2.0 (Android)")
                }

                if (conn.responseCode == HttpURLConnection.HTTP_OK) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    val synced = json.optString("syncedLyrics", "")
                    LrcParser.parse(synced)
                } else {
                    emptyList()
                }
            } catch (_: Exception) {
                emptyList()
            }
        }

        cache.put(key, fetched)
        return fetched
    }
}
