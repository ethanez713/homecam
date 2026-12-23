package com.homecam.app.net

import com.homecam.core.signaling.ConnectionLimiter
import org.java_websocket.WebSocket
import org.java_websocket.server.CustomSSLWebSocketServerFactory
import java.io.IOException
import java.nio.channels.ByteChannel
import java.nio.channels.SelectionKey
import java.nio.channels.SocketChannel
import javax.net.ssl.SSLContext

/**
 * TLS for the signaling port, counting a connection from the moment TCP accepts it. The
 * library tells a server about a connection only once its WebSocket upgrade is complete,
 * which a peer can put off for as long as it likes.
 */
class BoundedTlsFactory(
    context: SSLContext,
    private val limiter: ConnectionLimiter,
    private val onRefused: (address: String) -> Unit,
    private val onAccepted: (WebSocket) -> Unit,
) : CustomSSLWebSocketServerFactory(context, PinnedTls.protocolsOf(context), null) {

    override fun wrapChannel(channel: SocketChannel, key: SelectionKey): ByteChannel {
        val address = channel.socket().inetAddress?.hostAddress ?: "unknown"
        if (!limiter.tryAdmit(address, channel::isOpen)) {
            onRefused(address)
            // The library answers this by closing the channel.
            throw IOException("too many connections")
        }
        return super.wrapChannel(channel, key).also { onAccepted(key.attachment() as WebSocket) }
    }
}
