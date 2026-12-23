package com.homecam.app.net

import com.homecam.core.signaling.ConnectionLimiter
import org.java_websocket.WebSocket
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext

class BoundedTlsFactoryTest {

    private val tls = SSLContext.getInstance("TLS").apply { init(null, null, null) }
    private val refused = LinkedBlockingQueue<String>()
    private val accepted = LinkedBlockingQueue<WebSocket>()
    private val server = Server()
    private val clients = mutableListOf<Socket>()

    @Before fun start() {
        server.setWebSocketFactory(
            BoundedTlsFactory(tls, ConnectionLimiter(maxTotal = 2, maxPerAddress = 2), refused::add, accepted::add),
        )
        server.start()
        assertTrue(server.ready.await(5, TimeUnit.SECONDS))
    }

    @After fun stop() {
        clients.forEach { it.close() }
        server.stop(500)
    }

    @Test
    fun `a connection that never says anything still takes a slot`() {
        val first = connect()
        val second = connect()
        assertFalse(closedByServer(first))
        assertFalse(closedByServer(second))

        assertTrue("the third silent connection was kept", closedByServer(connect()))
        assertEquals("127.0.0.1", refused.poll(5, TimeUnit.SECONDS))
    }

    @Test
    fun `a slot comes back when its connection closes, and the port keeps answering`() {
        connect()
        connect()
        assertTrue(closedByServer(connect()))

        accepted.poll(5, TimeUnit.SECONDS)!!.closeConnection(1000, "timeout")

        assertFalse("the freed slot was not reused", closedByServer(connect()))
    }

    @Test
    fun `nothing older than TLS 1_2 is offered`() {
        assertEquals(setOf("TLSv1.2", "TLSv1.3"), PinnedTls.protocolsOf(tls).toSet())
    }

    private fun connect() = Socket(LOOPBACK, server.port).also {
        it.soTimeout = 300
        clients += it
    }

    private fun closedByServer(socket: Socket): Boolean = try {
        socket.getInputStream().read() == -1
    } catch (e: SocketTimeoutException) {
        false
    }

    private class Server : WebSocketServer(InetSocketAddress(LOOPBACK, 0), 1) {
        val ready = CountDownLatch(1)
        override fun onStart() = ready.countDown()
        override fun onOpen(conn: WebSocket, handshake: ClientHandshake) = Unit
        override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) = Unit
        override fun onMessage(conn: WebSocket, message: String) = Unit
        override fun onError(conn: WebSocket?, ex: Exception) = Unit
    }

    private companion object { val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1)) }
}
