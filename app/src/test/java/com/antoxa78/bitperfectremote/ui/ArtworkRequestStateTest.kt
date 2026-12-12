package com.antoxa78.bitperfectremote.ui

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ArtworkRequestStateTest {
    @Test fun `failed fetch is retried only after backoff`() {
        val state = ArtworkRequestState(retryDelayMs = 5_000)
        assertTrue(state.beginRequest("A", now = 0))
        assertFalse("same track must not start twice", state.beginRequest("A", now = 0))
        state.onFailed("A", now = 1_000)
        assertFalse("no retry inside backoff", state.beginRequest("A", now = 5_999))
        assertTrue("retry after backoff", state.beginRequest("A", now = 6_000))
        assertTrue("different track always starts", state.beginRequest("B", now = 6_001))
    }

    @Test fun `definitive no-artwork result is not retried`() {
        val state = ArtworkRequestState()
        assertTrue(state.beginRequest("A", now = 0))
        assertTrue(state.isCurrent("A"))
        state.onCompleted("A")
        assertFalse("track without artwork is not fetched every poll", state.beginRequest("A", now = 100_000))
    }

    @Test fun `resume allows immediate retry`() {
        val state = ArtworkRequestState(retryDelayMs = 5_000)
        assertTrue(state.beginRequest("A", now = 0))
        state.onFailed("A", now = 0)
        assertFalse(state.beginRequest("A", now = 1))
        state.allowImmediateRetry()
        assertTrue("unlock/resume clears the backoff", state.beginRequest("A", now = 2))
    }

    @Test fun `reset after reconnect forces a fresh fetch`() {
        val state = ArtworkRequestState()
        assertTrue(state.beginRequest("A", now = 0))
        state.onCompleted("A")
        assertFalse(state.beginRequest("A", now = 1))
        state.reset()
        assertTrue("new socket must fetch artwork again", state.beginRequest("A", now = 2))
    }

    @Test fun `late failure of a superseded request does not block the current track`() {
        val state = ArtworkRequestState(retryDelayMs = 5_000)
        assertTrue(state.beginRequest("A", now = 0))
        assertTrue(state.beginRequest("B", now = 1))
        state.onFailed("A", now = 2)
        assertTrue(state.isCurrent("B"))
        state.onFailed("B", now = 3)
        assertFalse(state.beginRequest("B", now = 4))
        assertTrue(state.beginRequest("B", now = 8_000))
    }
}
