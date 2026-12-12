package com.antoxa78.bitperfectremote.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets

class MpdClientTest {
    @Test fun `status preserves volume single consume server error and MPD integer format`() = runBlocking {
        val responses = listOf(
            "state: play",
            "volume: -1",
            "repeat: 1",
            "random: 0",
            "single: oneshot",
            "consume: 1",
            "elapsed: 1.5",
            "duration: 60",
            "audio: 44100:32:2",
            "error: smb://user:pass@host/share failed"
        )
        oneCommandServer("status", responses).use { server ->
            val client = MpdClient()
            check(client.connect("127.0.0.1", server.localPort))
            val status = client.getStatus()
            assertEquals(-1, status.volume)
            assertTrue(status.repeat)
            assertFalse(status.random)
            assertTrue(status.single)
            assertTrue(status.consume)
            assertEquals(44100, status.sampleRate)
            assertEquals(32, status.bitDepth)
            assertEquals("32-bit integer", status.bitDepthLabel)
            assertEquals("smb://<credentials>@host/share failed", status.serverError)
            client.disconnect()
        }
    }

    @Test fun `MPD float format is not mislabeled integer`() = runBlocking {
        oneCommandServer("status", listOf("audio: 48000:f:2")).use { server ->
            val client = MpdClient()
            check(client.connect("127.0.0.1", server.localPort))
            val status = client.getStatus()
            assertEquals("32-bit float", status.bitDepthLabel)
            assertEquals(32, status.bitDepth)
            client.disconnect()
        }
    }

    @Test fun `available commands are read from MPD commands output`() = runBlocking {
        oneCommandServer(
            "commands",
            listOf("command: status", "command: single", "command: stop", "command: clear")
        ).use { server ->
            val client = MpdClient()
            check(client.connect("127.0.0.1", server.localPort))
            val commands = client.getAvailableCommands()
            assertEquals(setOf("status", "single", "stop", "clear"), commands)
            assertFalse(commands.contains("consume"))
            client.disconnect()
        }
    }

    @Test fun `empty current song has no invented unknown metadata`() = runBlocking {
        oneCommandServer("currentsong", emptyList()).use { server ->
            val client = MpdClient()
            check(client.connect("127.0.0.1", server.localPort))
            val song = client.getCurrentSong()
            assertEquals(TrackInfo(), song)
            client.disconnect()
        }
    }

    @Test fun `prematurely ended binary response never returns partial artwork`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val thread = Thread {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val writer = PrintWriter(socket.getOutputStream().writer(StandardCharsets.UTF_8), true)
                writer.println("OK MPD 0.23.5")
                reader.readLine()
                writer.println("size: 8")
                writer.println("binary: 0")
                writer.println("OK")
            }
        }
        thread.start()
        server.use {
            val client = MpdClient()
            check(client.connect("127.0.0.1", server.localPort))
            // A truncated response must surface as an error so the UI retries,
            // never as null ("this track has no artwork").
            val error = runCatching { client.getAlbumArt("song.mp3") }.exceptionOrNull()
            assertTrue("expected IOException, got $error", error is java.io.IOException)
            client.disconnect()
        }
        thread.join(3000)
    }

    @Test fun `no-artwork response returns null without throwing`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val thread = Thread {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val writer = PrintWriter(socket.getOutputStream().writer(StandardCharsets.UTF_8), true)
                writer.println("OK MPD 0.23.5")
                while (true) {
                    val command = reader.readLine() ?: break
                    // albumart is unknown, readpicture answers OK without data.
                    if (command.startsWith("albumart")) {
                        writer.println("ACK [5@0] {albumart} unknown command \"albumart\"")
                    } else {
                        writer.println("OK")
                    }
                }
            }
        }
        thread.start()
        server.use {
            val client = MpdClient()
            check(client.connect("127.0.0.1", server.localPort))
            assertNull(client.getAlbumArt("song.mp3"))
            client.disconnect()
        }
        thread.join(3000)
    }

    private fun oneCommandServer(command: String, responses: List<String>): CloseableServer {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val thread = Thread {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val writer = PrintWriter(socket.getOutputStream().writer(StandardCharsets.UTF_8), true)
                writer.println("OK MPD 0.23.5")
                if (reader.readLine() == command) {
                    responses.forEach(writer::println)
                    writer.println("OK")
                }
            }
        }
        thread.start()
        return CloseableServer(server, thread)
    }

    private class CloseableServer(
        private val server: ServerSocket,
        private val thread: Thread
    ) : AutoCloseable {
        val localPort: Int get() = server.localPort
        override fun close() {
            server.close()
            thread.join(3000)
        }
    }
}
