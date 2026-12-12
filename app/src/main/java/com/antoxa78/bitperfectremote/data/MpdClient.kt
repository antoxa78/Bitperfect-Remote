package com.antoxa78.bitperfectremote.data

import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.OutputStreamWriter
import java.io.PrintWriter
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Removes URI userinfo from server diagnostics before showing or logging them. */
internal fun redactSensitiveMpdText(text: String): String {
    val uriUserinfo = Regex("([a-zA-Z][a-zA-Z0-9+.-]*://)[^\\s/]+@")
    return uriUserinfo.replace(text) { match -> match.groupValues[1] + "<credentials>@" }
}

/**
 * Quotes one MPD protocol argument. MPD uses backslash escaping inside double-quoted
 * strings; CR/LF cannot occur inside a protocol line and are rejected rather than
 * allowing a second command to be injected.
 */
internal fun mpdQuote(value: String): String {
    require(!value.contains('\n') && !value.contains('\r')) {
        "MPD arguments cannot contain newline characters"
    }
    val escaped = buildString(value.length + 8) {
        for (ch in value) {
            when (ch) {
                '\\' -> append("\\\\")
                '"' -> append("\\\"")
                else -> append(ch)
            }
        }
    }
    return "\"$escaped\""
}

/**
 * A command the server refused. MPD reports failures with a single line of the form
 * `ACK [error@commandListNum] {command} message`, e.g.
 * `ACK [50@0] {load} No such playlist`. Callers need the numeric code to react to a
 * specific failure, and the UI needs the message text rather than the protocol line, so
 * both are parsed out here.
 */
class MpdCommandException(
    /** MPD's numeric error code, or -1 if the line did not carry one. */
    val errorCode: Int,
    /** The command MPD was executing, e.g. "load". Empty if not reported. */
    val command: String,
    /** The server's own wording for the failure, e.g. "No such playlist". */
    val reason: String,
    /** The untouched line, for logging. */
    val rawLine: String
) : Exception(reason.ifBlank { rawLine }) {

    /** The server found no such file, directory or playlist (ACK_ERROR_NO_EXIST). */
    val isNoSuchFile: Boolean get() = errorCode == ERROR_NO_EXIST

    companion object {
        const val ERROR_NO_EXIST = 50

        fun parse(line: String): MpdCommandException {
            var rest = line.trim().removePrefix("ACK").trim()
            var code = -1
            val open = rest.indexOf('[')
            if (open >= 0) {
                val close = rest.indexOf(']', open)
                if (close > open) {
                    code = rest.substring(open + 1, close).substringBefore('@').trim().toIntOrNull() ?: -1
                    rest = rest.substring(close + 1).trim()
                }
            }
            var command = ""
            if (rest.startsWith("{")) {
                val close = rest.indexOf('}')
                if (close > 0) {
                    command = rest.substring(1, close).trim()
                    rest = rest.substring(close + 1).trim()
                }
            }
            val safeReason = redactSensitiveMpdText(rest)
            val safeRawLine = redactSensitiveMpdText(line)
            return MpdCommandException(code, command, safeReason, safeRawLine)
        }
    }
}

class MpdClient(private val readTimeoutMs: Int = DEFAULT_READ_TIMEOUT_MS) {
    companion object {
        private const val TAG = "MpdClient"
        // Generous enough for the server's online album-art lookups without ever
        // hanging the UI. The network-shares browser uses a much larger timeout
        // because adding a share/folder can block the player for minutes while it
        // enumerates files over SMB.
        private const val DEFAULT_READ_TIMEOUT_MS = 10000
        private const val MAX_PROTOCOL_LINE_BYTES = 8 * 1024 * 1024
        private const val MAX_BINARY_RESPONSE_BYTES = 64 * 1024 * 1024
    }

    private var socket: Socket? = null
    private var inputStream: BufferedInputStream? = null
    private var writer: PrintWriter? = null
    private var host: String = ""
    private var port: Int = 6600
    private val mutex = Mutex()

    private fun readLine(bis: BufferedInputStream): String {
        val baos = ByteArrayOutputStream()
        while (true) {
            val b = bis.read()
            if (b == -1) throw IOException("Connection closed")
            if (b == '\n'.code) break
            if (baos.size() >= MAX_PROTOCOL_LINE_BYTES) throw IOException("MPD line exceeds size limit")
            baos.write(b)
        }
        val result = baos.toString("UTF-8")
        return result.removeSuffix("\r")
    }

    suspend fun connect(host: String, port: Int = 6600, password: String = ""): Boolean = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                disconnectInternal()
                val sock = Socket()
                sock.connect(InetSocketAddress(host, port), 3000)
                sock.soTimeout = readTimeoutMs // Prevent socket hangs; generous for heavy ops
                socket = sock
                inputStream = BufferedInputStream(sock.getInputStream())
                writer = PrintWriter(
                    OutputStreamWriter(sock.getOutputStream(), StandardCharsets.UTF_8),
                    true
                )

                val bis = inputStream ?: return@withContext false
                val greeting = readLine(bis)
                if (greeting.startsWith("OK MPD")) {
                    this@MpdClient.host = host
                    this@MpdClient.port = port

                    if (password.isNotEmpty()) {
                        val w = writer ?: return@withContext false
                        w.println("password ${mpdQuote(password)}")
                        if (w.checkError()) {
                            disconnectInternal()
                            return@withContext false
                        }
                        val line = readLine(bis)
                        if (!line.startsWith("OK")) {
                            // Never log the server's echo of an authentication command.
                            Log.e(TAG, "Password authentication failed")
                            disconnectInternal()
                            return@withContext false
                        }
                    }

                    Log.d(TAG, "Connected to MPD server at $host:$port")
                    true
                } else {
                    disconnectInternal()
                    false
                }
            } catch (e: CancellationException) {
                disconnectInternal()
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "Connection failed", e)
                disconnectInternal()
                false
            }
        }
    }

    fun disconnect() {
        try {
            writer?.close()
            inputStream?.close()
            socket?.close()
        } catch (e: Exception) {
            // ignore — we're tearing down
        } finally {
            writer = null
            inputStream = null
            socket = null
        }
    }

    private fun disconnectInternal() {
        try {
            writer?.close()
            inputStream?.close()
            socket?.close()
        } catch (e: Exception) {
            // ignore
        } finally {
            writer = null
            inputStream = null
            socket = null
        }
    }

    val isConnected: Boolean
        // Capture a local reference to avoid a race where another thread nulls out
        // `socket` between the null check and the dereference.
        get() = socket?.let { !it.isClosed && it.isConnected } ?: false

    suspend fun sendCommand(command: String): List<String> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val w = writer ?: throw IllegalStateException("Not connected")
            val bis = inputStream ?: throw IllegalStateException("Not connected")

            require(!command.contains('\n') && !command.contains('\r')) {
                "MPD commands cannot contain newline characters"
            }

            try {
                w.println(command)
                if (w.checkError()) throw IOException("Failed to write MPD command")
                val lines = mutableListOf<String>()
                while (true) {
                    val line = readLine(bis)
                    if (line == "OK") break
                    if (line.startsWith("ACK")) {
                        // A rejected command means the server is alive and reachable, so
                        // callers must not mistake it for a dropped connection.
                        val ack = MpdCommandException.parse(line)
                        // Rejected SMB URIs and filenames can contain secrets. Keep only
                        // protocol metadata in logs; callers receive the sanitized ACK reason.
                        Log.w(TAG, "Command rejected: ${commandName(command)} [${ack.errorCode}]")
                        throw ack
                    }
                    lines.add(line)
                }
                lines
            } catch (e: CancellationException) {
                disconnectInternal()
                throw e
            } catch (e: MpdCommandException) {
                // ACK is a complete response; the protocol stream remains synchronized.
                throw e
            } catch (e: Exception) {
                // A timeout or malformed/partial response cannot safely be reused.
                disconnectInternal()
                throw e
            }
        }
    }

    private fun commandName(command: String): String =
        command.takeWhile { !it.isWhitespace() }.take(64)

    /**
     * Returns the artwork bytes, or null when the server definitively has no
     * artwork for [uri]. I/O failures and malformed responses are thrown so the
     * caller can retry; null never means "try again later".
     */
    suspend fun getAlbumArt(uri: String): ByteArray? = withContext(Dispatchers.IO) {
        if (uri.isBlank()) return@withContext null
        mutex.withLock {
            val w = writer ?: throw IllegalStateException("Not connected")
            val bis = inputStream ?: throw IllegalStateException("Not connected")

            try {
                // Attempt albumart first, then fall back to readpicture.
                readBinaryFull(w, bis, "albumart", uri)
                    ?: readBinaryFull(w, bis, "readpicture", uri)
            } catch (e: CancellationException) {
                disconnectInternal()
                throw e
            } catch (e: Exception) {
                // Failed binary reads cannot be resynchronized safely. No partial
                // artwork is returned; close this connection for recreation next time.
                disconnectInternal()
                Log.e(TAG, "Failed to fetch album art: ${e.javaClass.simpleName}")
                throw e
            }
        }
    }

    // MPD's albumart/readpicture are paginated: each reply reports the *total* file
    // size ("size: <n>") separately from the size of just this chunk ("binary: <n>",
    // capped at MPD's binary_limit, default 8192 bytes). We must keep requesting
    // increasing offsets until we've collected the full "size" worth of bytes.
    private fun readBinaryFull(w: PrintWriter, bis: BufferedInputStream, command: String, uri: String): ByteArray? {
        var offset = 0
        var totalSize = -1
        var out: ByteArrayOutputStream? = null
        val quotedUri = mpdQuote(uri)

        while (true) {
            w.println("$command $quotedUri $offset")
            if (w.checkError()) throw IOException("Failed to write MPD command")
            val chunk = readBinaryChunk(bis)
            if (chunk == null) {
                if (offset == 0) return null
                throw IOException("Truncated MPD binary response at offset $offset of $totalSize")
            }

            if (totalSize == -1) {
                totalSize = chunk.totalSize
                if (totalSize <= 0) return null
                out = ByteArrayOutputStream(totalSize)
            } else if (chunk.totalSize != totalSize) {
                throw IOException("Inconsistent MPD binary size")
            }

            out?.write(chunk.data)
            offset += chunk.data.size
            if (offset > totalSize) throw IOException("MPD binary response exceeds announced size")

            if (offset == totalSize) break
            if (chunk.data.isEmpty()) throw IOException("Truncated MPD binary response")
        }
        if (offset != totalSize) throw IOException("Truncated MPD binary response")
        return out?.toByteArray()
    }

    private data class BinaryChunk(val totalSize: Int, val data: ByteArray)

    private fun readBinaryChunk(bis: BufferedInputStream): BinaryChunk? {
        var totalSize = -1
        var chunkSize: Int
        while (true) {
            val line = readLine(bis)
            if (line == "OK") return null
            if (line.startsWith("ACK")) return null
            if (line.startsWith("size: ")) {
                totalSize = line.substringAfter("size: ").trim().toIntOrNull()
                    ?: throw IOException("Invalid MPD binary size")
                if (totalSize < 0 || totalSize > MAX_BINARY_RESPONSE_BYTES) throw IOException("Invalid MPD binary size")
                continue
            }
            if (line.startsWith("binary: ")) {
                chunkSize = line.substringAfter("binary: ").trim().toIntOrNull()
                    ?: throw IOException("Invalid MPD binary chunk size")
                if (chunkSize < 0 || chunkSize > MAX_BINARY_RESPONSE_BYTES) throw IOException("Invalid MPD binary chunk size")
                if (totalSize >= 0 && chunkSize > totalSize) throw IOException("MPD binary chunk exceeds announced size")
                break // raw binary data follows immediately after this line
            }
        }

        val buffer = ByteArray(chunkSize)
        var totalRead = 0
        while (totalRead < chunkSize) {
            val read = bis.read(buffer, totalRead, chunkSize - totalRead)
            if (read == -1) throw IOException("Connection closed inside MPD binary data")
            totalRead += read
        }

        // The MPD protocol terminates the binary chunk with "\nOK\n". The leading
        // '\n' arrives as an empty line from readLine(); subsequent non-empty lines
        // are the terminal "OK". Skip empty separator lines explicitly.
        while (true) {
            val line = readLine(bis)
            if (line.isEmpty()) continue          // '\n' separator between binary data and text
            if (line == "OK") break
            if (line.startsWith("ACK")) throw IOException("MPD rejected binary chunk")
            // Any other text means the framing is no longer trustworthy.
            throw IOException("Unexpected data after MPD binary chunk")
        }
        return BinaryChunk(totalSize, buffer)
    }

    suspend fun getAvailableCommands(): Set<String> = withContext(Dispatchers.IO) {
        sendCommand("commands").mapNotNull { line ->
            line.substringAfter(':', "").trim().ifBlank { null }?.lowercase()
        }.toSet()
    }

    suspend fun getStatus(): PlayerStatus = withContext(Dispatchers.IO) {
        val lines = sendCommand("status")
        var state = "stop"
        var volume = -1
        var repeat = false
        var random = false
        var single = false
        var consume = false
        var songPos = -1
        var songId = -1
        var elapsed = 0f
        var duration = 0f
        var bitrate = 0
        var sampleRate = 0
        var bitDepth = 0
        var channels = 0
        var sampleRateRaw = ""
        var bitDepthRaw = ""
        var bitDepthLabel = ""
        var serverError = ""

        for (line in lines) {
            val parts = line.split(": ", limit = 2)
            if (parts.size == 2) {
                when (parts[0]) {
                    "state" -> state = parts[1]
                    "volume" -> volume = parts[1].toIntOrNull() ?: -1
                    "repeat" -> repeat = parts[1] == "1"
                    "random" -> random = parts[1] == "1"
                    "single" -> single = parts[1] == "1" || parts[1] == "oneshot"
                    "consume" -> consume = parts[1] == "1" || parts[1] == "oneshot"
                    "song" -> songPos = parts[1].toIntOrNull() ?: -1
                    "songid" -> songId = parts[1].toIntOrNull() ?: -1
                    "elapsed" -> elapsed = parts[1].toFloatOrNull() ?: 0f
                    "duration" -> duration = parts[1].toFloatOrNull() ?: 0f
                    "bitrate" -> bitrate = parts[1].toIntOrNull() ?: 0
                    "error" -> serverError = redactSensitiveMpdText(parts[1])
                    "audio" -> {
                        // Format: sampleRate:bits:channels e.g. "44100:24:2";
                        // MPD also permits `f`, `dsd`, `dsd64`, ... and DSD rates.
                        val a = parts[1].split(":")
                        if (a.isNotEmpty()) {
                            sampleRateRaw = a[0].trim()
                            sampleRate = sampleRateRaw.toIntOrNull() ?: 0
                        }
                        if (a.size >= 2) {
                            val rawBits = a[1].trim()
                            bitDepthRaw = rawBits
                            when (rawBits.lowercase()) {
                                "f" -> {
                                    bitDepth = 32
                                    bitDepthLabel = "32-bit float"
                                }
                                "32" -> {
                                    bitDepth = 32
                                    bitDepthLabel = "32-bit integer"
                                }
                                "8", "16", "24" -> bitDepth = rawBits.toIntOrNull() ?: 0
                                "dsd", "dsd64", "dsd128", "dsd256", "dsd512" ->
                                    bitDepthLabel = rawBits.uppercase()
                                else -> bitDepth = rawBits.toIntOrNull() ?: 0
                            }
                            if (bitDepthLabel.isBlank() && bitDepth > 0) bitDepthLabel = "$bitDepth-bit"
                        }
                        if (a.size >= 3) channels = a[2].toIntOrNull() ?: 0
                    }
                }
            }
        }
        PlayerStatus(
            state = state,
            volume = volume,
            repeat = repeat,
            random = random,
            single = single,
            consume = consume,
            songPos = songPos,
            songId = songId,
            elapsed = elapsed,
            duration = duration,
            bitrate = bitrate,
            sampleRate = sampleRate,
            bitDepth = bitDepth,
            channels = channels,
            sampleRateRaw = sampleRateRaw,
            bitDepthRaw = bitDepthRaw,
            bitDepthLabel = bitDepthLabel,
            serverError = serverError
        )
    }

    suspend fun getCurrentSong(): TrackInfo = withContext(Dispatchers.IO) {
        val lines = sendCommand("currentsong")
        var id = ""
        var title = ""
        var artist = ""
        var album = ""
        var duration = 0f
        var file = ""

        for (line in lines) {
            val parts = line.split(": ", limit = 2)
            if (parts.size == 2) {
                when (parts[0].lowercase()) {
                    "id" -> id = parts[1]
                    "title" -> title = parts[1]
                    "artist" -> artist = parts[1]
                    "album" -> album = parts[1]
                    "duration" -> duration = parts[1].toFloatOrNull() ?: 0f
                    "file" -> file = parts[1]
                }
            }
        }
        if (title.isEmpty() && file.isNotEmpty()) {
            title = file.substringAfterLast('/')
        }
        if (file.isBlank() && title.isBlank() && artist.isBlank() && album.isBlank() && id.isBlank()) {
            return@withContext TrackInfo()
        }
        TrackInfo(id, title, artist, album, duration, file)
    }

    suspend fun getPlaylist(): List<QueueItem> = withContext(Dispatchers.IO) {
        val lines = sendCommand("playlistinfo")
        val items = mutableListOf<QueueItem>()
        var currId = ""
        var currPos = -1
        var currTitle = ""
        var currArtist = ""
        var currAlbum = ""
        var currFile = ""

        for (line in lines) {
            val parts = line.split(": ", limit = 2)
            if (parts.size == 2) {
                when (parts[0].lowercase()) {
                    "file" -> {
                        if (currFile.isNotEmpty()) {
                            items.add(QueueItem(currId, currPos, currTitle.ifEmpty { currFile.substringAfterLast('/') }, currArtist, currAlbum))
                            currId = ""; currPos = -1; currTitle = ""; currArtist = ""; currAlbum = ""
                        }
                        currFile = parts[1]
                    }
                    "id" -> currId = parts[1]
                    "pos" -> currPos = parts[1].toIntOrNull() ?: -1
                    "title" -> currTitle = parts[1]
                    "artist" -> currArtist = parts[1]
                    "album" -> currAlbum = parts[1]
                }
            }
        }
        if (currFile.isNotEmpty()) {
            items.add(QueueItem(currId, currPos, currTitle.ifEmpty { currFile.substringAfterLast('/') }, currArtist, currAlbum))
        }
        items
    }

    // The queue as (Id, file) pairs in queue order. Song ids are assigned per queue entry,
    // so comparing two snapshots tells "the old entries are still at the front" apart from
    // "the queue was replaced", even when the same files were loaded again.
    suspend fun getQueueSnapshot(): List<Pair<String, String>> = withContext(Dispatchers.IO) {
        val lines = sendCommand("playlistinfo")
        val entries = mutableListOf<Pair<String, String>>()
        var currFile = ""
        for (line in lines) {
            val parts = line.split(": ", limit = 2)
            if (parts.size != 2) continue
            when (parts[0].lowercase()) {
                "file" -> currFile = parts[1]
                // "Id" closes each song record in MPD's playlistinfo output.
                "id" -> entries.add(parts[1] to currFile)
            }
        }
        entries
    }

    // Removes the queue range [start, endExclusive). MPD ranges include the start and
    // exclude the end, so this drops positions start until endExclusive - 1.
    suspend fun deleteRange(start: Int, endExclusive: Int): List<String> {
        require(start >= 0 && endExclusive >= start) { "Invalid queue range" }
        return sendCommand("delete $start:$endExclusive")
    }

    suspend fun play() = sendCommand("play")
    suspend fun pause() = sendCommand("pause 1")
    suspend fun resume() = sendCommand("pause 0")
    suspend fun stop() = sendCommand("stop")
    suspend fun next() = sendCommand("next")
    suspend fun previous() = sendCommand("previous")
    suspend fun setVolume(vol: Int) = sendCommand("setvol ${vol.coerceIn(0, 100)}")
    suspend fun seek(pos: Float) {
        require(pos.isFinite()) { "Seek position must be finite" }
        sendCommand("seekcur ${pos.coerceAtLeast(0f)}")
    }
    suspend fun playId(id: String) = sendCommand("playid ${requireSongId(id)}")
    // Removes a single entry from the queue. Uses the unique song id rather than
    // "delete <pos>" because positions shift as soon as anything is removed.
    suspend fun deleteId(id: String) = sendCommand("deleteid ${requireSongId(id)}")
    // Position-based counterpart of [deleteId], kept as a fallback: some players
    // reject the id form for the currently playing song.
    suspend fun deletePos(pos: Int) = sendCommand("delete ${pos.coerceAtLeast(0)}")
    suspend fun clear() = sendCommand("clear")
    /** Moves a stable song id to a zero-based target queue position. */
    suspend fun moveId(id: String, targetPos: Int) =
        sendCommand("moveid ${requireSongId(id)} ${targetPos.coerceAtLeast(0)}")
    suspend fun setRepeat(enable: Boolean) = sendCommand(if (enable) "repeat 1" else "repeat 0")
    suspend fun setRandom(enable: Boolean) = sendCommand(if (enable) "random 1" else "random 0")
    suspend fun setSingle(enable: Boolean) = sendCommand(if (enable) "single 1" else "single 0")
    suspend fun setConsume(enable: Boolean) = sendCommand(if (enable) "consume 1" else "consume 0")

    private fun requireSongId(id: String): String {
        val numeric = id.toLongOrNull() ?: throw IllegalArgumentException("Invalid MPD song id")
        require(numeric >= 0) { "Invalid MPD song id" }
        return numeric.toString()
    }
}
