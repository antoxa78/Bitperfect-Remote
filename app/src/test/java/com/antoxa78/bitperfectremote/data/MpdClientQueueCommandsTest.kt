package com.antoxa78.bitperfectremote.data

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CopyOnWriteArrayList

class MpdClientQueueCommandsTest {
    @Test fun `stop single consume clear move volume seek and repeat commands use valid MPD syntax`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val received = CopyOnWriteArrayList<String>()
        val thread = Thread {
            server.accept().use { socket ->
                val reader = BufferedReader(InputStreamReader(socket.getInputStream(), StandardCharsets.UTF_8))
                val writer = PrintWriter(socket.getOutputStream().writer(StandardCharsets.UTF_8), true)
                writer.println("OK MPD 0.23.5")
                while (true) {
                    val command = reader.readLine() ?: break
                    received.add(command)
                    writer.println("OK")
                }
            }
        }
        thread.start()

        val client = MpdClient()
        check(client.connect("127.0.0.1", server.localPort))
        client.stop()
        client.setSingle(true)
        client.setSingle(false)
        client.setConsume(true)
        client.setConsume(false)
        client.clear()
        client.moveId("12", 3)
        client.setVolume(101)
        client.setVolume(-4)
        client.seek(-1f)
        client.seek(1.5f)
        client.playId("12")
        client.deleteId("12")
        client.disconnect()
        server.close()
        thread.join(3000)

        assertTrue(received.contains("stop"))
        assertTrue(received.contains("single 1"))
        assertTrue(received.contains("single 0"))
        assertTrue(received.contains("consume 1"))
        assertTrue(received.contains("consume 0"))
        assertTrue(received.contains("clear"))
        assertTrue(received.contains("moveid 12 3"))
        assertTrue(received.contains("setvol 100"))
        assertTrue(received.contains("setvol 0"))
        assertTrue(received.contains("seekcur 0.0"))
        assertTrue(received.contains("seekcur 1.5"))
        assertTrue(received.contains("playid 12"))
        assertTrue(received.contains("deleteid 12"))
    }
}
