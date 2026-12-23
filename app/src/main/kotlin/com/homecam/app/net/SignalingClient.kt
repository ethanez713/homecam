package com.homecam.app.net

import android.util.Log
import com.homecam.app.crypto.DeviceIdentity
import com.homecam.core.crypto.IdentityKey
import com.homecam.core.rpc.RpcPeer
import com.homecam.core.signaling.HostPort
import com.homecam.core.signaling.ViewerHandshake
import com.homecam.proto.Bye
import com.homecam.proto.Candidate
import com.homecam.proto.Presence
import com.homecam.proto.RpcMessage
import com.homecam.proto.Sdp
import com.homecam.proto.SignalMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import org.java_websocket.client.WebSocketClient
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.handshake.ServerHandshake
import java.net.URI
import java.security.MessageDigest
import java.nio.ByteBuffer
import javax.net.ssl.SSLParameters

/**
 * The viewer's end of the signaling plane. Two things must both hold before this is a
 * connection worth using: the TLS certificate matches the one pinned at pairing time, and
 * the camera signs a transcript that binds that same certificate to its identity key.
 */
class SignalingClient(
    private val identity: DeviceIdentity,
    val camera: IdentityKey,
    private val deviceLabel: String,
    host: String,
    port: Int,
    private val pairingToken: ByteArray = ByteArray(0),
) {
    interface Listener {
        fun onAuthenticated(verificationPhrase: String)
        fun onPresence(presence: Presence)
        fun onOffer(sdp: Sdp)
        fun onAnswer(sdp: Sdp)
        fun onCandidate(candidate: Candidate)
        fun onClosed(reason: Bye.Reason, detail: String)
    }

    var listener: Listener? = null

    /** Control RPC for this connection. It shares the WebSocket (docs/DECISIONS.md D5). */
    val rpc: RpcPeer = RpcPeer { message -> send(SignalMessage.newBuilder().setRpc(message).build()) }

    /** Typed calls against this camera. */
    val link = CameraLink(rpc)

    private val rpcScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * One consumer, so a download's STREAM chunks and its terminating RESPONSE reach
     * [rpc] in arrival order. A REQUEST is handed off: its handler must not stall the
     * replies queued behind it.
     */
    private val rpcInbound = Channel<RpcMessage>(Channel.UNLIMITED)

    init {
        rpcScope.launch {
            try {
                for (message in rpcInbound) dispatchRpc(message)
            } finally {
                rpc.failAllPending("signaling channel closed")
            }
        }
    }

    /**
     * Built in `onOpen` rather than up front, because the transcript binds the hash of the
     * certificate this connection actually received — which does not exist until TLS has
     * completed.
     */
    private lateinit var handshake: ViewerHandshake

    @Volatile private var servedCertificateHash: ByteArray? = null

    private val authenticated = CompletableDeferred<String>()
    private var closeReason: Bye.Reason = Bye.Reason.UNSPECIFIED
    private var closeDetail = ""
    @Volatile private var abandoned = false

    private val tls = PinnedTls.clientContext(camera.spki) { certificate ->
        servedCertificateHash = MessageDigest.getInstance("SHA-256").digest(certificate.encoded)
    }

    private val socket = object : WebSocketClient(
        URI("wss://${HostPort.forUri(host)}:$port${Signaling.PATH}"), Draft_6455(), null, CONNECT_TIMEOUT_MS,
    ) {
        override fun onOpen(handshakedata: ServerHandshake) {
            // Closing a socket that is still connecting does nothing, so it is closed here instead.
            if (abandoned) return close()
            val bound = servedCertificateHash
            if (bound == null) {
                closeReason = Bye.Reason.AUTH_FAILED
                close()
                return
            }
            handshake = ViewerHandshake(
                signer = identity,
                expectedCamera = camera,
                servedCertificateHash = bound,
                deviceLabel = deviceLabel,
                pairingToken = pairingToken,
            )
            send(SignalMessage.newBuilder().setHello(handshake.hello()).build().toByteArray())
        }

        override fun onSetSSLParameters(sslParameters: SSLParameters) {
            super.onSetSSLParameters(sslParameters)
            sslParameters.protocols = PinnedTls.protocolsOf(tls)
        }

        override fun onMessage(message: String) = close()

        override fun onMessage(bytes: ByteBuffer) {
            val parsed = runCatching { SignalMessage.parseFrom(bytes) }.getOrNull() ?: return close()
            dispatch(parsed)
        }

        override fun onClose(code: Int, reason: String?, remote: Boolean) {
            if (!authenticated.isCompleted) {
                authenticated.completeExceptionally(
                    SignalingRefused(closeReason.takeIf { it != Bye.Reason.UNSPECIFIED } ?: Bye.Reason.HANGUP)
                )
            }
            rpcInbound.close()
            listener?.onClosed(closeReason, closeDetail.ifBlank { reason.orEmpty() })
        }

        override fun onError(ex: Exception) {
            Log.w(TAG, "signaling client error", ex)
        }
    }

    init {
        socket.setSocketFactory(tls.socketFactory)
        socket.connectionLostTimeout = 30
    }

    /** Connects, completes the mutual handshake, and returns the verification phrase. */
    suspend fun connect(): String = try {
        socket.connect()
        authenticated.await()
    } catch (e: Throwable) {
        close()
        throw e
    }

    fun send(message: SignalMessage) {
        if (socket.isOpen) runCatching { socket.send(message.toByteArray()) }
    }

    fun close(reason: Bye.Reason = Bye.Reason.HANGUP) {
        abandoned = true
        send(SignalMessage.newBuilder().setBye(Bye.newBuilder().setReason(reason)).build())
        socket.close()
    }

    private fun dispatch(message: SignalMessage) {
        when (message.bodyCase) {
            SignalMessage.BodyCase.CHALLENGE -> onChallenge(message)
            SignalMessage.BodyCase.AUTH_RESULT -> onAuthResult(message)
            SignalMessage.BodyCase.PRESENCE -> listener?.onPresence(message.presence)
            SignalMessage.BodyCase.OFFER -> listener?.onOffer(message.offer)
            SignalMessage.BodyCase.ANSWER -> listener?.onAnswer(message.answer)
            SignalMessage.BodyCase.CANDIDATE -> listener?.onCandidate(message.candidate)
            SignalMessage.BodyCase.RPC -> rpcInbound.trySend(message.rpc)
            SignalMessage.BodyCase.BYE -> {
                closeReason = message.bye.reason
                closeDetail = message.bye.detail
                socket.close()
            }
            else -> Unit
        }
    }

    private suspend fun dispatchRpc(message: RpcMessage) {
        when (message.type) {
            RpcMessage.Type.REQUEST, RpcMessage.Type.NOTIFICATION -> rpcScope.launch { receiveRpc(message) }
            else -> receiveRpc(message)
        }
    }

    private suspend fun receiveRpc(message: RpcMessage) {
        try {
            rpc.onMessage(message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "rpc", e)
        }
    }

    /** Available once [connect] has returned; shown alongside a live session. */
    var verificationPhrase: String? = null
        private set

    private var pendingPhrase: String? = null

    private fun onChallenge(message: SignalMessage) {
        when (val outcome = handshake.onChallenge(message.challenge)) {
            is ViewerHandshake.Outcome.Authenticating -> {
                pendingPhrase = outcome.verificationPhrase
                socket.send(SignalMessage.newBuilder().setAuth(outcome.auth).build().toByteArray())
            }
            is ViewerHandshake.Outcome.Rejected -> {
                closeReason = outcome.reason
                socket.close()
            }
        }
    }

    private fun onAuthResult(message: SignalMessage) {
        // Derived here from the transcript, never taken from the camera, so a relay shows up as
        // two different codes on two screens. Without one the camera skipped its challenge.
        val phrase = pendingPhrase
        val refusal = handshake.onAuthResult(message.authResult)
        if (refusal != null || phrase == null) {
            closeReason = refusal ?: Bye.Reason.AUTH_FAILED
            socket.close()
            return
        }
        verificationPhrase = phrase
        authenticated.complete(phrase)
        listener?.onAuthenticated(phrase)
    }

    private companion object {
        const val TAG = "SignalingClient"
        const val CONNECT_TIMEOUT_MS = 10_000
    }
}

class SignalingRefused(val reason: Bye.Reason) : Exception("camera refused the connection: $reason")
