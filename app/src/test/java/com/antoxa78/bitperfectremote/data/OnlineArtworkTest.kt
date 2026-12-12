package com.antoxa78.bitperfectremote.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket

class OnlineArtworkTest {
    @Test fun `HTTP failures throw so artwork can be retried`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val thread = Thread {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                val writer = PrintWriter(socket.getOutputStream().writer(), true)
                reader.readLine()
                while (reader.readLine().orEmpty().isNotEmpty()) { /* skip headers */ }
                writer.println("HTTP/1.1 500 Internal Server Error")
                writer.println("Content-Length: 0")
                writer.println()
            }
        }
        thread.start()
        server.use {
            val error = runCatching {
                OnlineArtwork.httpGet("http://127.0.0.1:${server.localPort}/fail")
            }.exceptionOrNull()
            assertTrue("expected IOException, got $error", error is IOException)
        }
        thread.join(3000)
    }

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
