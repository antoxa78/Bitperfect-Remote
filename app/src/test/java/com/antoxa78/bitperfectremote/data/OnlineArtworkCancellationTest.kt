package com.antoxa78.bitperfectremote.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.charset.StandardCharsets
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class OnlineArtworkCancellationTest {
    @Test fun `cancellation cancels an in-progress OkHttp call`() = runBlocking {
        val server = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
        val requestReceived = CountDownLatch(1)
        val clientClosed = CountDownLatch(1)
        val thread = Thread {
            server.accept().use { socket ->
                val input = socket.getInputStream()
                val request = ByteArrayOutputStream()
                while (!request.toString(StandardCharsets.UTF_8.name()).endsWith("\r\n\r\n")) {
                    val b = input.read()
                    if (b == -1) break
                    request.write(b)
                }
                requestReceived.countDown()
                val response = (
                    "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/json\r\n" +
                        "Content-Length: 1000\r\n\r\n"
                    ).toByteArray(StandardCharsets.UTF_8)
                socket.getOutputStream().write(response)
                socket.getOutputStream().flush()
                // Wait for OkHttp's `Call.cancel()` to close the connection.
                while (input.read() != -1) { /* discard any unexpected body */ }
                clientClosed.countDown()
            }
        }
        thread.start()

        val url = "http://127.0.0.1:${server.localPort}/slow"
        val job = launch(Dispatchers.IO) { OnlineArtwork.httpGet(url) }
        assertTrue(requestReceived.await(5, TimeUnit.SECONDS))
        withTimeout(3000) { job.cancelAndJoin() }
        assertTrue("cancelled HTTP call did not close", clientClosed.await(3, TimeUnit.SECONDS))

        server.close()
        thread.join(3000)
    }
}
