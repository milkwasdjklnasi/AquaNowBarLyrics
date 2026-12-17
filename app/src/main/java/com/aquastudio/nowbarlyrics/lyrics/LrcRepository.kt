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
    private val cache = LruCache<String, List<LyricLine>>(150)

    private val JUNK_PATTERNS = listOf(
        Regex("\\((?i)[^)]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.|full|hd|4k|歌詞|動態|純享|官方)[^)]*\\)"),
        Regex("\\[(?i)[^\\]]*(official|mv|music video|lyric|audio|live|ver\\.|version|remaster|feat\\.|ft\\.|full|hd|4k|歌詞|動態|純享|官方)[^\\]]*\\]"),
        Regex("（[^）]*）"),
        Regex("【[^】]*】"),
        Regex("(?i)\\s+(feat\\.|ft\\.)\\s+.*$"),
        Regex("(?i)\\s*(official\\s*(music\\s*)?video|official\\s*audio|lyric\\s*video|mv)\\s*$")
    )

    suspend fun fetchSyncedLyrics(title: String, artist: String): List<LyricLine> {
        val cleanTitle = cleanTitleText(title)
        val cleanArtist = cleanArtistText(artist)
        if (cleanTitle.isEmpty()) return emptyList()

        val key = "$cleanArtist|$cleanTitle".lowercase()
        cache.get(key)?.let { return it }

        val fetched = withContext(Dispatchers.IO) {
            // 1. LRCLIB 精準搜尋
            fetchLrcLibExact(cleanTitle, cleanArtist)
                // 2. LRCLIB 模糊搜尋 (歌名 + 歌手)
                .ifEmpty {
                    val q = if (cleanArtist.isNotEmpty()) "$cleanTitle $cleanArtist" else cleanTitle
                    fetchLrcLibFuzzy(q)
                }
                // 3. 網易雲音樂 (中/日/韓/動漫/冷門歌主力)
                .ifEmpty {
                    val q = if (cleanArtist.isNotEmpty()) "$cleanTitle $cleanArtist" else cleanTitle
                    fetchNetEase(q)
                }
                // 4. 若標題含有 "歌手 - 歌名" 格式，拆出純歌名再搜一次
                .ifEmpty {
                    val splitTitle = extractSongPart(cleanTitle)
                    if (splitTitle != cleanTitle && splitTitle.isNotEmpty()) {
                        fetchNetEase(splitTitle).ifEmpty { fetchLrcLibFuzzy(splitTitle) }
                    } else {
                        emptyList()
                    }
                }
                // 5. 最後只用純歌名搜網易雲與 LRCLIB
                .ifEmpty {
                    if (cleanArtist.isNotEmpty()) {
                        fetchNetEase(cleanTitle).ifEmpty { fetchLrcLibFuzzy(cleanTitle) }
                    } else {
                        emptyList()
                    }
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

    private fun fetchLrcLibExact(title: String, artist: String): List<LyricLine> {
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

    private fun fetchLrcLibFuzzy(query: String): List<LyricLine> {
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

    private fun fetchNetEase(query: String): List<LyricLine> {
        return try {
            val encodedQuery = URLEncoder.encode(query, "UTF-8")
            val searchUrl = "https://music.163.com/api/search/get/web?csrf_token=&s=$encodedQuery&type=1&offset=0&total=true&limit=5"
            val searchBody = httpGet(searchUrl, isNetEase = true) ?: return emptyList()
            val songs = JSONObject(searchBody)
                .optJSONObject("result")
                ?.optJSONArray("songs") ?: return emptyList()

            val maxTry = minOf(songs.length(), 3)
            for (i in 0 until maxTry) {
                val songId = songs.optJSONObject(i)?.optLong("id", -1L) ?: -1L
                if (songId <= 0L) continue
                val lrcUrl = "https://music.163.com/api/song/lyric?id=$songId&lv=1&kv=1&tv=-1"
                val lrcBody = httpGet(lrcUrl, isNetEase = true) ?: continue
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

    private fun httpGet(urlStr: String, isNetEase: Boolean = false): String? {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6000
            readTimeout = 6000
            if (isNetEase) {
                setRequestProperty("Referer", "https://music.163.com/")
                setRequestProperty(
                    "User-Agent",
                    "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 Chrome/120.0.0.0 Mobile Safari/537.36"
                )
            } else {
                setRequestProperty("User-Agent", "AquaNowBarLyrics/2.1 (Android)")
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
