package com.antoxa78.bitperfectremote.ui

import android.app.Application
import android.content.SharedPreferences
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys
import com.antoxa78.bitperfectremote.data.MpdClient
import com.antoxa78.bitperfectremote.data.MpdLibraryClient
import com.antoxa78.bitperfectremote.data.OnlineArtwork
import com.antoxa78.bitperfectremote.data.PlayerStatus
import com.antoxa78.bitperfectremote.data.QueueItem
import com.antoxa78.bitperfectremote.data.TrackInfo
import com.antoxa78.bitperfectremote.data.redactSensitiveMpdText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

// A single saved MPD server entry. ip:port together form the identity key used
// when deciding whether an entry already exists.
data class MpdServer(
    val name: String,
    val ip: String,
    val port: String,
    val password: String
) {
    val key: String get() = "$ip:$port"
}

class PlayerViewModel(application: Application) : AndroidViewModel(application) {
    private companion object {
        const val TAG = "PlayerViewModel"
    }

    val client = MpdClient()
    // Separate connection used only for album art, so a slow/hanging artwork
    // request (e.g. online lookup on the server) never blocks status polling
    // or triggers a reconnection.
    private val artClient = MpdClient()
    // Separate connection used only for the music browser, so directory listings
    // don't compete with the polling mutex on the main client. It also carries
    // "add" commands for the network-shares feature: adding a share/folder makes
    // the player enumerate the whole tree over SMB, which can block for minutes,
    // so this connection gets a much larger read timeout than the default 10s.
    private val browserClient = MpdClient(readTimeoutMs = 5 * 60 * 1000)
    val libraryClient = MpdLibraryClient(browserClient)

    private val prefs: SharedPreferences = run {
        try {
            val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
            EncryptedSharedPreferences.create(
                "BitperfectRemotePrefs",
                masterKeyAlias,
                application,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            // Never silently downgrade credentials to plaintext. Keep this session
            // working in memory when Android Keystore/encrypted preferences are unavailable.
            InMemorySharedPreferences()
        }
    }

    private fun prefString(key: String, default: String): String = try {
        prefs.getString(key, default) ?: default
    } catch (e: Exception) {
        Log.w(TAG, "Could not read preference $key: ${e.javaClass.simpleName}")
        default
    }

    private fun putString(key: String, value: String) {
        try {
            prefs.edit().putString(key, value).apply()
        } catch (e: Exception) {
            Log.w(TAG, "Could not persist preference $key: ${e.javaClass.simpleName}")
        }
    }

    val savedIp: String get() = prefString("saved_ip", "192.168.1.")
    val savedPort: String get() = prefString("saved_port", "6600")
    val savedPassword: String get() = prefString("saved_password", "")
    val savedName: String get() = prefString("saved_name", "")

    val serverLabel: String
        get() = savedName.ifBlank { "$savedIp:$savedPort" }

    // Ordered, persisted list of saved servers. Kept as a snapshot state list so
    // the Settings screen recomposes as entries are added, edited, or deleted.
    val servers = mutableStateListOf<MpdServer>().apply { addAll(loadServers()) }

    private fun loadServers(): List<MpdServer> {
        val raw = prefString("servers", "").ifBlank { return emptyList() }
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.getJSONObject(i)
                MpdServer(
                    name = o.optString("name"),
                    ip = o.optString("ip"),
                    port = o.optString("port"),
                    password = o.optString("password")
                ).takeIf { it.ip.isNotBlank() }
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun persistServers() {
        val arr = JSONArray()
        servers.forEach { s ->
            arr.put(JSONObject().apply {
                put("name", s.name)
                put("ip", s.ip)
                put("port", s.port)
                put("password", s.password)
            })
        }
        putString("servers", arr.toString())
    }

    // Ports are stored in canonical numeric form so that MpdServer.key always
    // matches the "ip:port" key recorded by connect().
    private fun parsePort(port: String): Int? =
        port.trim().toIntOrNull()?.takeIf { it in 1..65535 }

    /** Adds a new server, or updates an existing one with the same ip:port. */
    fun addServer(name: String, ip: String, port: String, password: String): Boolean {
        val parsedPort = parsePort(port) ?: return false
        val server = MpdServer(name.trim(), ip.trim(), parsedPort.toString(), password)
        if (server.ip.isBlank()) return false
        val idx = servers.indexOfFirst { it.key == server.key }
        if (idx >= 0) {
            servers[idx] = server
        } else {
            servers.add(server)
        }
        persistServers()
        return true
    }

    fun updateServer(key: String, name: String, ip: String, port: String, password: String): Boolean {
        val parsedPort = parsePort(port) ?: return false
        val server = MpdServer(name.trim(), ip.trim(), parsedPort.toString(), password)
        if (server.ip.isBlank()) return false
        val idx = servers.indexOfFirst { it.key == key }
        if (idx < 0) return false
        val conflict = servers.withIndex().any { (index, existing) ->
            index != idx && existing.key == server.key
        }
        if (conflict) return false
        servers[idx] = server
        persistServers()
        return true
    }

    fun removeServer(key: String) {
        val idx = servers.indexOfFirst { it.key == key }
        if (idx >= 0) servers.removeAt(idx)
        persistServers()
    }

    /** Connects to a saved server and marks it as the last-used auto-connect target. */
    fun connectToServer(server: MpdServer) {
        val p = server.port.toIntOrNull()?.takeIf { it in 1..65535 }
        if (p == null || server.ip.isBlank()) {
            setCommandError("Invalid saved server address or port")
            return
        }
        connect(server.ip, p, server.password, true, server.name)
    }

    private var connHost = ""
    private var connPort = 6600
    private var connPassword = ""

    // Theme mode: "system", "dark", "light"
    var themeMode by mutableStateOf(prefString("theme_mode", "system"))
        private set

    // Accent color key; see accentColorPalette for the authoritative list.
    var themeColor by mutableStateOf(prefString("theme_color", "blue"))
        private set

    fun updateThemeMode(mode: String) {
        themeMode = mode
        putString("theme_mode", mode)
    }

    fun updateThemeColor(color: String) {
        themeColor = color
        putString("theme_color", color)
    }

    private val _isConnected = MutableStateFlow(false)
    val isConnected: StateFlow<Boolean> = _isConnected.asStateFlow()

    private val _isConnecting = MutableStateFlow(false)
    val isConnecting: StateFlow<Boolean> = _isConnecting.asStateFlow()

    // Identity (ip:port) of the server this app last connected to. Tracked
    // reactively so the Settings screen can reliably mark the "last used" entry,
    // rather than string-matching on non-reactive prefs properties.
    private val _activeServerKey = MutableStateFlow<String?>(null)
    val activeServerKey: StateFlow<String?> = _activeServerKey.asStateFlow()

    private val _status = MutableStateFlow(PlayerStatus())
    val status: StateFlow<PlayerStatus> = _status.asStateFlow()

    private val _currentSong = MutableStateFlow(TrackInfo())
    val currentSong: StateFlow<TrackInfo> = _currentSong.asStateFlow()

    private val _coverArt = MutableStateFlow<ByteArray?>(null)
    val coverArt: StateFlow<ByteArray?> = _coverArt.asStateFlow()

    // For radio streams MPD can't provide artwork, so we resolve an image URL
    // online from the current track's Artist/Title (see OnlineArtwork).
    private val _coverArtUrl = MutableStateFlow<String?>(null)
    val coverArtUrl: StateFlow<String?> = _coverArtUrl.asStateFlow()

    private val artworkState = ArtworkRequestState()
    private var artJob: Job? = null

    private val _playlist = MutableStateFlow<List<QueueItem>>(emptyList())
    val playlist: StateFlow<List<QueueItem>> = _playlist.asStateFlow()

    private val _supportedCommands = MutableStateFlow<Set<String>>(emptySet())
    val supportedCommands: StateFlow<Set<String>> = _supportedCommands.asStateFlow()

    private val _errorMessage = MutableStateFlow<String?>(null)
    val errorMessage: StateFlow<String?> = _errorMessage.asStateFlow()

    private val _commandError = MutableStateFlow<String?>(null)
    private val _connectionError = MutableStateFlow<String?>(null)
    private val _serverError = MutableStateFlow<String?>(null)

    private fun publishError() {
        _errorMessage.value = _commandError.value ?: _connectionError.value ?: _serverError.value
    }

    private fun setCommandError(message: String) {
        _commandError.value = redactSensitiveMpdText(message).ifBlank { "Command failed" }
        publishError()
    }

    private fun setConnectionError(message: String?) {
        _connectionError.value = message
        publishError()
    }

    private fun setServerError(message: String?) {
        _serverError.value = message?.ifBlank { null }
        publishError()
    }

    /** Lets screens surface validation failures without overwriting connection state. */
    fun showError(message: String) = setCommandError(message)

    private var pollJob: Job? = null
    private var explicitDisconnect = false
    private var connectionGeneration = 0L

    /** True unless the user explicitly disconnected in this session. */
    val canAutoReconnect: Boolean get() = !explicitDisconnect

    fun connect(host: String, port: Int = 6600, password: String = "", remember: Boolean = true, name: String? = null) {
        val serverHost = host.trim()
        if (serverHost.isBlank() || port !in 1..65535) {
            _commandError.value = null
            _serverError.value = null
            setConnectionError("Invalid server address or port")
            _isConnecting.value = false
            return
        }

        explicitDisconnect = false
        val attempt = ++connectionGeneration
        pollJob?.cancel()
        artJob?.cancel()
        libraryClient.resetServerCompatibility()
        connHost = serverHost
        connPort = port
        connPassword = password
        _activeServerKey.value = "$serverHost:$port"
        _isConnecting.value = true
        // Until the new server's `commands` list is fetched, show all controls.
        _supportedCommands.value = emptySet()
        _commandError.value = null
        _connectionError.value = null
        _serverError.value = null
        publishError()
        if (remember) {
            putString("saved_ip", serverHost)
            putString("saved_port", port.toString())
            putString("saved_password", password)
            if (name != null) putString("saved_name", name.trim())
            // Auto-connects (name == null) must not blank out a previously saved
            // display name for this server, so fall back to the stored one.
            val existingName = servers.firstOrNull { it.key == "$serverHost:$port" }?.name
            addServer(name ?: existingName ?: "", serverHost, port.toString(), password)
        }

        viewModelScope.launch {
            try {
                val success = client.connect(serverHost, port, password)
                if (attempt != connectionGeneration || explicitDisconnect) return@launch
                _isConnected.value = success
                _isConnecting.value = false
                if (success) {
                    setConnectionError(null)
                    startPolling(serverHost, port, password)
                } else {
                    setConnectionError("Failed to connect to $serverHost:$port")
                }
            } catch (e: CancellationException) {
                if (attempt == connectionGeneration) _isConnecting.value = false
                throw e
            } catch (e: Exception) {
                if (attempt == connectionGeneration) {
                    _isConnected.value = false
                    _isConnecting.value = false
                    setConnectionError("Failed to connect to $serverHost:$port: ${e.message ?: "unknown error"}")
                }
            }
        }
    }

    fun disconnect() {
        explicitDisconnect = true
        connectionGeneration++
        pollJob?.cancel()
        artJob?.cancel()
        client.disconnect()
        artClient.disconnect()
        browserClient.disconnect()
        _isConnected.value = false
        _isConnecting.value = false
        _commandError.value = null
        _connectionError.value = null
        _serverError.value = null
        publishError()
    }

    /** Ensures the dedicated browser connection is open before a lsinfo call. */
    suspend fun ensureBrowserConnected() {
        if (!browserClient.isConnected && connHost.isNotBlank()) {
            browserClient.connect(connHost, connPort, connPassword)
        }
    }

    /** Attempts to reconnect the browser client with retries. */
    suspend fun reconnectBrowser(): Boolean {
        if (connHost.isBlank()) return false
        var attempts = 0
        while (attempts < 5 && !explicitDisconnect) {
            attempts++
            try {
                browserClient.disconnect()
                val success = browserClient.connect(connHost, connPort, connPassword)
                if (success) return true
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // retry
            }
            delay(1000)
        }
        return false
    }

    private fun startPolling(host: String, port: Int, password: String) {
        pollJob?.cancel()
        resetArtworkConnection()
        pollJob = viewModelScope.launch {
            _connectionError.value = null
            publishError()
            _supportedCommands.value = try {
                client.getAvailableCommands()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                emptySet()
            }
            while (!explicitDisconnect) {
                if (client.isConnected) {
                    try {
                        val s = client.getStatus()
                        _status.value = s
                        val song = client.getCurrentSong()
                        _currentSong.value = song
                        val pl = client.getPlaylist()
                        _playlist.value = pl
                        setServerError(s.serverError)
                        _connectionError.value = null
                        publishError()
                        // Trigger artwork fetch asynchronously on a separate connection.
                        if (song.file.isNotBlank()) requestCoverArt(song.file, song.artist, song.title)
                        else requestCoverArt("", song.artist, song.title)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        if (e is java.net.SocketTimeoutException) {
                            // Rebuild the socket: any partially read response cannot
                            // safely share the protocol stream with the next command.
                            if (recoverQuietly(host, port, password)) continue
                        }
                        handleHardDisconnect(host, port, password)
                        return@launch
                    }
                } else {
                    _isConnected.value = false
                    setConnectionError("Connection lost. Reconnecting...")
                    client.disconnect()
                    attemptReconnection(host, port, password)
                    return@launch
                }
                delay(2000)
            }
        }
    }

    // Re-establishes the main polling connection after a socket timeout without
    // toggling the connected state or flashing a disconnect banner. Kept short so a
    // long-running MPD operation (e.g. scanning a slow external drive) can't spin the
    // UI with repeated "Connection lost" messages; a fresh socket also cleanly resets
    // any partially-read MPD protocol stream after a timeout.
    private suspend fun recoverQuietly(host: String, port: Int, password: String): Boolean {
        var attempts = 0
        while (!explicitDisconnect && attempts < 3) {
            attempts++
            try {
                client.disconnect()
                if (client.connect(host, port, password)) {
                    // The artwork socket may be just as stale as the main one.
                    resetArtworkConnection()
                    return true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Retry only after another complete socket teardown.
            }
            if (attempts < 3) delay(1500)
        }
        return false
    }

    // A genuine hard disconnect (not a timeout): surface it to the user and drive
    // the full reconnection flow.
    private suspend fun handleHardDisconnect(host: String, port: Int, password: String) {
        _isConnected.value = false
        setConnectionError("Connection lost. Reconnecting...")
        client.disconnect()
        attemptReconnection(host, port, password)
    }

    // Fetches cover art on a dedicated connection + coroutine. Failures here
    // must NEVER affect the main connection state or trigger reconnection.
    private fun requestCoverArt(file: String, artist: String, title: String) {
        if (file.isBlank()) {
            artworkState.reset()
            _coverArt.value = null
            _coverArtUrl.value = null
            artJob?.cancel()
            return
        }

        val key = "$file\u0001$artist\u0001$title"
        if (!artworkState.beginRequest(key, SystemClock.elapsedRealtime())) return
        _coverArt.value = null
        _coverArtUrl.value = null
        val previousJob = artJob
        previousJob?.cancel()
        artJob = viewModelScope.launch {
            try {
                // Let a cancelled read clean up its partial response and release
                // artClient before a replacement read starts.
                previousJob?.join()
                if (file.startsWith("http://") || file.startsWith("https://")) {
                    // Radio stream: resolve the playing track's album art online.
                    var lookupArtist = artist
                    var lookupTitle = title
                    if (lookupArtist.isBlank() || lookupArtist == "Unknown Artist") {
                        val dash = title.indexOf(" - ")
                        if (dash > 0) {
                            lookupArtist = title.substring(0, dash).trim()
                            lookupTitle = title.substring(dash + 3).trim()
                        }
                    }
                    val url = OnlineArtwork.resolveTrackArtwork(lookupArtist, lookupTitle)
                    if (artworkState.isCurrent(key)) {
                        artworkState.onCompleted(key)
                        _coverArtUrl.value = url
                    }
                } else {
                    if (!artClient.isConnected &&
                        !artClient.connect(connHost, connPort, connPassword)
                    ) {
                        throw IllegalStateException("Artwork connection failed")
                    }
                    val art = artClient.getAlbumArt(file)
                    if (artworkState.isCurrent(key)) {
                        artworkState.onCompleted(key)
                        _coverArt.value = art
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Do not cache a failure: the next poll retries after a short
                // backoff. This is the normal path after unlock, when the artwork
                // socket may have died while the screen was off.
                artworkState.onFailed(key, SystemClock.elapsedRealtime())
                Log.w(TAG, "Artwork fetch failed: ${e.javaClass.simpleName}")
            }
        }
    }

    /** Drops stale artwork sockets and forces a fresh fetch on the next poll. */
    private fun resetArtworkConnection() {
        artJob?.cancel()
        artClient.disconnect()
        artworkState.reset()
    }

    /**
     * Called when the app returns to the foreground. The screen may have been
     * locked long enough for the artwork socket to die and for the first fetch of
     * a track changed in the background to fail, so retry right away.
     */
    fun onAppResumed() {
        if (explicitDisconnect) return
        artworkState.allowImmediateRetry()
        if (!client.isConnected) return
        viewModelScope.launch {
            try {
                refresh()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Polling/reconnection handles connection failures.
            }
        }
    }

    private suspend fun attemptReconnection(host: String, port: Int, password: String) {
        var attempts = 0
        while (!explicitDisconnect && !client.isConnected && attempts < 10) {
            attempts++
            delay(3000)
            try {
                client.disconnect()
                val success = client.connect(host, port, password)
                if (success) {
                    _isConnected.value = true
                    setConnectionError(null)
                    startPolling(host, port, password)
                    return
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Retry after complete socket teardown.
            }
        }
        if (!explicitDisconnect && !client.isConnected) setConnectionError("Reconnection failed. Please check connection.")
    }

    private inline fun safeAction(crossinline action: suspend () -> Unit) {
        viewModelScope.launch {
            try {
                action()
                refresh()
                _commandError.value = null
                publishError()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val msg = e.message ?: e.javaClass.simpleName
                if (isConnectionFailure(e)) {
                    _isConnected.value = false
                    setConnectionError("Connection lost. Reconnecting...")
                    client.disconnect()
                    // Use the actually-connected endpoint (not prefs, which may be
                    // stale when "remember" was unchecked).
                    val h = connHost.ifBlank { savedIp }.ifBlank { return@launch }
                    val p = connPort.takeIf { it in 1..65535 }
                        ?: savedPort.toIntOrNull()?.takeIf { it in 1..65535 }
                        ?: return@launch
                    attemptReconnection(h, p, connPassword)
                } else {
                    setCommandError(msg)
                }
            }
        }
    }

    private fun isConnectionFailure(e: Exception): Boolean {
        if (e is com.antoxa78.bitperfectremote.data.MpdCommandException) return false
        if (e is java.io.IOException) return true
        return e is IllegalStateException && e.message?.contains("Not connected", ignoreCase = true) == true
    }

    fun togglePlayPause() {
        safeAction {
            if (_status.value.state == "play") {
                client.pause()
            } else if (_status.value.state == "pause") {
                client.resume()
            } else {
                client.play()
            }
        }
    }

    fun next() {
        safeAction {
            client.next()
        }
    }

    fun previous() {
        safeAction { client.previous() }
    }

    fun stop() {
        safeAction { client.stop() }
    }

    fun setVolume(vol: Int) {
        val target = vol.coerceIn(0, 100)
        safeAction {
            client.setVolume(target)
            _status.value = _status.value.copy(volume = target)
        }
    }

    fun seek(pos: Float) {
        val target = if (pos.isFinite()) pos.coerceAtLeast(0f) else 0f
        safeAction { client.seek(target) }
    }

    fun playId(id: String) {
        safeAction {
            client.playId(id)
        }
    }

    /**
     * Removes one entry from the queue. Tries the id-based command first and falls
     * back to the position-based one: the BitPerfect player answers `deleteid` for
     * the currently playing song with a system error (ACK 52), which stock MPD
     * does not do. The second attempt surfaces its own error if that fails too.
     */
    fun removeFromQueue(id: String, pos: Int) {
        safeAction {
            try {
                client.deleteId(id)
            } catch (e: CancellationException) {
                throw e
            } catch (e: com.antoxa78.bitperfectremote.data.MpdCommandException) {
                // Only BitPerfect's known currently-playing restriction (ACK 52)
                // justifies retrying by stable current position. Other server
                // rejections are real errors, not connection loss or permission to retry.
                if (e.errorCode != 52) throw e
                Log.w(TAG, "deleteid rejected for currently playing song; retrying by position")
                client.deletePos(pos.coerceAtLeast(0))
            }
        }
    }

    fun clearQueue() { safeAction { client.clear() } }

    fun moveInQueue(id: String, targetPos: Int) {
        safeAction { client.moveId(id, targetPos.coerceAtLeast(0)) }
    }

    fun toggleRepeat() {
        // Capture intended value once to avoid a race where the polling loop updates
        // _status.value between the setRepeat call and the optimistic local update.
        val newRepeat = !_status.value.repeat
        safeAction {
            client.setRepeat(newRepeat)
            _status.value = _status.value.copy(repeat = newRepeat)
        }
    }

    fun toggleShuffle() {
        val newRandom = !_status.value.random
        safeAction {
            client.setRandom(newRandom)
            _status.value = _status.value.copy(random = newRandom)
        }
    }

    fun toggleSingle() {
        val newSingle = !_status.value.single
        safeAction {
            client.setSingle(newSingle)
            _status.value = _status.value.copy(single = newSingle)
        }
    }

    fun toggleConsume() {
        val newConsume = !_status.value.consume
        safeAction {
            client.setConsume(newConsume)
            _status.value = _status.value.copy(consume = newConsume)
        }
    }

    override fun onCleared() {
        disconnect()
        super.onCleared()
    }

    private suspend fun refresh() {
        try {
            val s = client.getStatus()
            _status.value = s
            val song = client.getCurrentSong()
            _currentSong.value = song
            _playlist.value = client.getPlaylist()
            setServerError(s.serverError)
            _connectionError.value = null
            publishError()
            if (song.file.isNotBlank()) requestCoverArt(song.file, song.artist, song.title)
            else requestCoverArt("", song.artist, song.title)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // The explicitly requested action has already succeeded; status refresh
            // failures are surfaced by polling/reconnect rather than hidden silently.
            Log.w(TAG, "Could not refresh status after command: ${e.javaClass.simpleName}")
            throw e
        }
    }
}

/** Session-only fallback used when Android Keystore/encrypted preferences cannot start. */
private class InMemorySharedPreferences : SharedPreferences {
    private val values = mutableMapOf<String, Any?>()
    private val listeners = mutableSetOf<SharedPreferences.OnSharedPreferenceChangeListener>()

    override fun getAll(): MutableMap<String, *> = HashMap(values)
    override fun getString(key: String, defValue: String?): String? = values[key] as? String ?: defValue
    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String, defValues: Set<String>?): Set<String>? =
        (values[key] as? Set<String>)?.toSet() ?: defValues
    override fun getInt(key: String, defValue: Int): Int = values[key] as? Int ?: defValue
    override fun getLong(key: String, defValue: Long): Long = values[key] as? Long ?: defValue
    override fun getFloat(key: String, defValue: Float): Float = values[key] as? Float ?: defValue
    override fun getBoolean(key: String, defValue: Boolean): Boolean = values[key] as? Boolean ?: defValue
    override fun contains(key: String): Boolean = values.containsKey(key)
    override fun edit(): SharedPreferences.Editor = MemoryEditor()
    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners.add(listener)
    }
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener) {
        listeners.remove(listener)
    }

    private inner class MemoryEditor : SharedPreferences.Editor {
        private val updates = mutableMapOf<String, Any?>()
        private val removals = mutableSetOf<String>()
        private var clearAll = false

        override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { updates[key] = value }
        override fun putStringSet(key: String, value: Set<String>?): SharedPreferences.Editor =
            apply { updates[key] = value?.toSet() }
        override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { updates[key] = value }
        override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { updates[key] = value }
        override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { updates[key] = value }
        override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { updates[key] = value }
        override fun remove(key: String): SharedPreferences.Editor = apply {
            updates.remove(key)
            removals.add(key)
        }
        override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
        override fun commit(): Boolean { applyChanges(); return true }
        override fun apply() = applyChanges()

        private fun applyChanges() {
            val changed = mutableSetOf<String>()
            if (clearAll) {
                changed.addAll(values.keys)
                values.clear()
            }
            for (key in removals) if (values.remove(key) != null) changed.add(key)
            for ((key, value) in updates) {
                if (value == null) {
                    if (values.remove(key) != null) changed.add(key)
                } else {
                    values[key] = value
                    changed.add(key)
                }
            }
            updates.clear()
            removals.clear()
            clearAll = false
            for (key in changed) listeners.forEach { it.onSharedPreferenceChanged(this@InMemorySharedPreferences, key) }
        }
    }
}
