package com.antoxa78.bitperfectremote.data

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class OnlineArtworkTest {
    @Test fun `JSON parser reads escaped strings whitespace and first matching key`() {
        val json = """{"x":1,"cover_big" : "a\"b\\c\nd\te\bb\ff\/g\u0041"}"""
        assertEquals("a\"b\\c\nd\te\bb\u000Cf/gA", OnlineArtwork.jsonString(json, "cover_big"))
    }

    @Test fun `null non-string absent and malformed values return null`() {
        assertNull(OnlineArtwork.jsonString("""{"cover_big":null,"cover_medium":"x"}""", "cover_big"))
        assertNull(OnlineArtwork.jsonString("""{"cover_big":42}""", "cover_big"))
        assertEquals("", OnlineArtwork.jsonString("""{"cover_big":""}""", "cover_big"))
        assertNull(OnlineArtwork.jsonString("""{"cover_big":"x"}""", "missing"))
        assertNull(OnlineArtwork.jsonString("""{"cover_big":"x}""", "cover_big"))
    }
}
