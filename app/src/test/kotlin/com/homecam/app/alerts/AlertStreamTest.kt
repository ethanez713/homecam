package com.homecam.app.alerts

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class AlertStreamTest {

    private val requests = LinkedBlockingQueue<String>()
    private val received = LinkedBlockingQueue<String>()
    private val server = ServerSocket(0, 5, InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)))
    private val url = "http://127.0.0.1:${server.localPort}/topic"

    @After fun stop() = server.close()

    /** Answers each connection with [status] and [lines], then holds it open when [hold] is set. */
    private fun serve(vararg lines: String, status: String = "200 OK", hold: Boolean = false) {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val socket = runCatching { server.accept() }.getOrNull() ?: return@thread
                requests += answer(socket, status, lines)
                if (!hold) socket.close()
            }
        }
    }

    private fun answer(socket: Socket, status: String, lines: Array<out String>): String {
        val reader = socket.getInputStream().bufferedReader()
        val request = reader.readLine()
        generateSequence(reader::readLine).takeWhile { it.isNotEmpty() }.count()
        socket.getOutputStream().apply {
            write("HTTP/1.1 $status\r\nConnection: close\r\n\r\n".toByteArray())
            lines.forEach { write("$it\n".toByteArray()) }
            flush()
        }
        return request
    }

    private fun stream(silenceMs: Int = 5_000) = AlertStream(url, silenceMs) { line ->
        received += line
        line.takeIf { it.startsWith("id") }
    }

    @Test
    fun `a new connection asks for what came after the last message seen`() = runBlocking {
        serve("open", "id1", "id2", "keepalive")
        val stream = stream()

        stream.read {}
        stream.read {}

        assertEquals("GET /topic/json HTTP/1.1", requests.poll(5, TimeUnit.SECONDS))
        assertEquals("GET /topic/json?since=id2 HTTP/1.1", requests.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `cancelling ends a read that is waiting for the next line`() = runBlocking {
        serve("open", hold = true)
        val connected = CountDownLatch(1)
        val reading = launch(Dispatchers.Default) { stream(silenceMs = 60_000).read(connected::countDown) }
        assertTrue(connected.await(5, TimeUnit.SECONDS))
        assertEquals("open", received.poll(5, TimeUnit.SECONDS))

        withTimeout(5_000) { reading.cancelAndJoin() }
    }

    @Test
    fun `a connection that goes silent is given up on`() {
        serve("open", hold = true)
        assertThrows(IOException::class.java) { runBlocking { stream(silenceMs = 200).read {} } }
    }

    @Test
    fun `a refusal is a failure, not the end of a stream`() {
        serve(status = "429 Too Many Requests")
        var connected = false
        assertThrows(IOException::class.java) { runBlocking { stream().read { connected = true } } }
        assertEquals(false, connected)
    }
}
