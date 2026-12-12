package com.antoxa78.bitperfectremote.ui

/**
 * Bookkeeping for artwork requests.
 *
 * A failed fetch must be retried for the same track: the first request after a
 * screen unlock commonly fails on a dead socket or suspended network. A
 * definitive "this track has no artwork" result must not be retried, or every
 * poll would query the server again forever.
 */
internal class ArtworkRequestState(private val retryDelayMs: Long = 5_000L) {
    /** Key of the request that is in flight or completed successfully (incl. no art). */
    private var requestedKey = ""

    /** Key whose request failed and may be retried after [retryAfter]. */
    private var failedKey = ""
    private var retryAfter = 0L

    /** True when a request for [key] should start now. */
    fun beginRequest(key: String, now: Long): Boolean {
        if (key == requestedKey) return false
        if (key == failedKey && now < retryAfter) return false
        requestedKey = key
        failedKey = ""
        retryAfter = 0L
        return true
    }

    /** True when [key] is still the track the app is waiting for. */
    fun isCurrent(key: String): Boolean = key == requestedKey

    /** The request completed (with artwork or with a definitive "no artwork"). */
    fun onCompleted(key: String) {
        if (key != requestedKey) return
        failedKey = ""
        retryAfter = 0L
    }

    /** The request failed; allow a retry after the backoff window. */
    fun onFailed(key: String, now: Long) {
        if (key != requestedKey) return
        requestedKey = ""
        failedKey = key
        retryAfter = now + retryDelayMs
    }

    /** Allows the next poll to retry immediately, e.g. on unlock/resume. */
    fun allowImmediateRetry() {
        failedKey = ""
        retryAfter = 0L
    }

    /** Forget everything, e.g. when the server connection was rebuilt. */
    fun reset() {
        requestedKey = ""
        failedKey = ""
        retryAfter = 0L
    }
}
