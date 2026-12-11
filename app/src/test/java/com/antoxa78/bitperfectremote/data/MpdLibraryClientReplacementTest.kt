package com.antoxa78.bitperfectremote.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

class MpdLibraryClientReplacementTest {
    @Test fun `rejected delete removes only appended entries and leaves original order intact`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val original = mutableListOf("1" to "old-one", "2" to "old-two", "3" to "old-three")
        val queue = original.toMutableList()
        val received = CopyOnWriteArrayList<String>()
        val thread = Thread {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val writer = PrintWriter(socket.getOutputStream().writer(StandardCharsets.UTF_8), true)
                writer.println("OK MPD 0.23.5")
                var nextId = 4
                while (true) {
                    val command = reader.readLine() ?: break
                    received.add(command)
                    when {
                        command == "playlistinfo" -> {
                            queue.forEachIndexed { pos, (id, file) ->
                                writer.println("File: $file")
                                writer.println("Pos: $pos")
                                writer.println("Id: $id")
                            }
                            writer.println("OK")
                        }
                        command.startsWith("add ") -> {
                            queue.add((nextId++).toString() to "new-entry")
                            writer.println("OK")
                        }
                        command == "delete 0:3" -> writer.println("ACK [2@0] {delete} injected rejection")
                        command == "delete 3:4" -> {
                            if (queue.size >= 4) queue.subList(3, 4).clear()
                            writer.println("OK")
                        }
                        command == "clear" -> { queue.clear(); writer.println("OK") }
                        else -> writer.println("OK")
                    }
                }
            }
        }
        thread.start()

        val client = MpdClient()
        check(client.connect("127.0.0.1", server.localPort))
        val library = MpdLibraryClient(client)
        try {
            library.loadFolderToQueue("new-entry", replace = true)
        } catch (e: MpdCommandException) {
            // The injected delete rejection is expected; rollback happens inside.
        }

        val snapshot = client.getQueueSnapshot()
        // Snapshot values are `(id,file)`, matching `original`, in original order.
        assertEquals(original, snapshot)
        assertTrue(received.any { it.startsWith("add ") })
        assertTrue(received.contains("delete 0:3"))
        assertTrue(received.contains("delete 3:4"))
        assertFalse(received.contains("play"))
        assertFalse(received.contains("clear"))

        client.disconnect()
        server.close()
        thread.join(3000)
    }
}
