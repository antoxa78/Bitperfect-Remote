package com.antoxa78.bitperfectremote.data

import com.antoxa78.bitperfectremote.BuildConfig
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Resolves album artwork for internet radio streams. MPD's `albumart`/`readpicture`
 * commands only work for local files, so for streams we match the currently playing
 * track ("Artist - Title" from the stream metadata) against online catalogs and return
 * the artwork URL. Coil then loads the image directly from that URL.
 */
object OnlineArtwork {
    private const val TAG = "OnlineArtwork"

    private const val TIMEOUT_MS = 5000

    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .readTimeout(TIMEOUT_MS.toLong(), TimeUnit.MILLISECONDS)
        .callTimeout((TIMEOUT_MS * 2).toLong(), TimeUnit.MILLISECONDS)
        .build()

    /**
     * Returns the artwork URL, or null when no catalog match exists.
     * Network/server failures are thrown so the caller can retry instead of
     * caching "no artwork" for a track whose lookup merely failed.
     */
    suspend fun resolveTrackArtwork(artist: String, title: String): String? = withContext(Dispatchers.IO) {
        if (title.isBlank() || title == "Unknown Title") return@withContext null
        deezerArtwork(artist, title) ?: itunesArtwork(artist, title)
    }

    private fun escapeSearchValue(value: String): String =
        value.replace("\\", "\\\\").replace("\"", "\\\"")

    private suspend fun deezerArtwork(artist: String, title: String): String? {
        val rawQuery = buildString {
            append("track:\"")
            append(escapeSearchValue(title))
            append("\"")
            if (artist.isNotBlank() && artist != "Unknown Artist") {
                append(" artist:\"")
                append(escapeSearchValue(artist))
                append("\"")
            }
        }
        val url = "https://api.deezer.com/search?q=${URLEncoder.encode(rawQuery, "UTF-8")}&limit=1"
        val body = httpGet(url)
        return jsonString(body, "cover_big")?.takeIf { it.isNotBlank() }
            ?: jsonString(body, "cover_medium")?.takeIf { it.isNotBlank() }
    }

    private suspend fun itunesArtwork(artist: String, title: String): String? {
        val effectiveArtist = artist.takeUnless { it.isBlank() || it == "Unknown Artist" }
        val raw = if (effectiveArtist == null) title else "$effectiveArtist $title"
        val term = URLEncoder.encode(raw, "UTF-8").replace("+", "%20")
        val url = "https://itunes.apple.com/search?term=$term&entity=song&media=music&limit=1"
        val body = httpGet(url)
        val art = jsonString(body, "artworkUrl100")?.takeIf { it.isNotBlank() } ?: return null
        // iTunes serves artwork at the size encoded in the URL path; upscale to 600x600.
        return art.replace("100x100bb", "600x600bb")
    }

    internal suspend fun httpGet(url: String): String = suspendCancellableCoroutine { continuation ->
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", "BitperfectRemote/${BuildConfig.VERSION_NAME}")
            .build()
        val call = httpClient.newCall(request)

        continuation.invokeOnCancellation { call.cancel() }

        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (continuation.isActive) continuation.resumeWithException(e)
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use { r ->
                        if (!r.isSuccessful) throw IOException("HTTP ${r.code}")
                        val body = r.body?.string() ?: throw IOException("Empty response body")
                        if (continuation.isActive) continuation.resume(body)
                    }
                } catch (e: CancellationException) {
                    // The caller cancelled; `invokeOnCancellation` cancelled the call.
                } catch (e: Exception) {
                    if (continuation.isActive) continuation.resumeWithException(e)
                }
            }
        })
    }

    // JSON string-value extractor: returns the first value of `"key": "value"`.
    // Returns null for absent keys and for keys whose value is null/non-string.
    internal fun jsonString(json: String, key: String): String? {
        var i = 0
        while (i < json.length) {
            if (json[i] != '"') { i++; continue }
            val parsedKey = readJsonString(json, i) ?: return null
            var afterKey = parsedKey.second + 1
            afterKey = skipWhitespace(json, afterKey)
            if (afterKey >= json.length || json[afterKey] != ':') {
                i = parsedKey.second + 1
                continue
            }
            if (parsedKey.first != key) { i = parsedKey.second + 1; continue }
            val valueStart = skipWhitespace(json, afterKey + 1)
            if (valueStart >= json.length || json[valueStart] != '"') return null
            return readJsonString(json, valueStart)?.first
        }
        return null
    }

    private fun skipWhitespace(json: String, start: Int): Int {
        var i = start
        while (i < json.length && json[i].isWhitespace()) i++
        return i
    }

    /** Reads a JSON string beginning at [start], returning content and closing-quote index. */
    private fun readJsonString(json: String, start: Int): Pair<String, Int>? {
        if (start >= json.length || json[start] != '"') return null
        val sb = StringBuilder()
        var i = start + 1
        while (i < json.length) {
            val c = json[i]
            if (c == '"') return Pair(sb.toString(), i)
            if (c == '\\') {
                if (i + 1 >= json.length) return null
                when (val n = json[i + 1]) {
                    'u' -> {
                        if (i + 6 > json.length) return null
                        val hex = json.substring(i + 2, i + 6).toIntOrNull(16)
                        sb.append(hex?.toChar() ?: '?')
                        i += 6
                        continue
                    }
                    'n' -> sb.append('\n')
                    't' -> sb.append('\t')
                    'r' -> sb.append('\r')
                    'b' -> sb.append('\b')
                    'f' -> sb.append('\u000C')
                    '/' -> sb.append('/')
                    '"' -> sb.append('"')
                    '\\' -> sb.append('\\')
                    else -> sb.append(n)
                }
                i += 2
                continue
            }
            sb.append(c)
            i++
        }
        return null
    }
}
