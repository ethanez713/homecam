package com.homecam.app.net

import android.util.Log
import com.homecam.app.AppGraph
import com.homecam.app.camera.CameraNode
import com.homecam.app.camera.CameraServices
import com.homecam.app.camera.LiveViewer
import com.homecam.app.camera.MediaController
import com.homecam.app.camera.RuntimeStatusProvider
import com.homecam.core.rpc.Controls
import com.homecam.core.rpc.RpcPeer
import com.homecam.core.crypto.IdentityKey
import com.homecam.core.signaling.CameraHandshake
import com.homecam.core.signaling.ConnectionLimiter
import com.homecam.core.signaling.RejectionCoalescer
import com.homecam.proto.AuditEvent
import com.homecam.proto.Bye
import com.homecam.proto.Candidate
import com.homecam.proto.Presence
import com.homecam.proto.RpcMessage
import com.homecam.proto.Sdp
import com.homecam.proto.SignalMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.java_websocket.WebSocket
import org.java_websocket.WebSocketImpl
import org.java_websocket.drafts.Draft_6455
import org.java_websocket.extensions.DefaultExtension
import org.java_websocket.framing.CloseFrame
import org.java_websocket.protocols.Protocol
import org.java_websocket.handshake.ClientHandshake
import org.java_websocket.server.WebSocketServer
import java.io.IOException
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean

/**
 * The camera's signaling plane (§4.1): a TLS WebSocket serving its own pinned
 * certificate, in front of the mutual challenge-response that decides whether a
 * connection is allowed to exist at all.
 *
 * Everything above the handshake — SDP, ICE and RPC — is reachable
 * only from a connection that already proved possession of an allowlisted identity key.
 */
class SignalingServer(
    private val graph: AppGraph,
    private val node: CameraNode,
    port: Int = Signaling.DEFAULT_PORT,
) : WebSocketServer(
    InetSocketAddress(port),
    Runtime.getRuntime().availableProcessors(),
    // The default draft's extension and protocol lists, which the handshake needs to match at all;
    // only the frame limit differs.
    listOf(Draft_6455(listOf(DefaultExtension()), listOf(Protocol("")), MAX_FRAME_BYTES)),
) {

    interface Listener {
        fun onAuthenticated(session: PeerSession)
        fun onOffer(session: PeerSession, sdp: Sdp)
        fun onAnswer(session: PeerSession, sdp: Sdp)
        fun onCandidate(session: PeerSession, candidate: Candidate)
        fun onClosed(session: PeerSession, reason: Bye.Reason)
    }

    var listener: Listener? = null

    /** The port could not be opened, or the server died. It does not come back; a new one has to be made. */
    var onFailed: ((Exception) -> Unit)? = null

    val statusProvider = RuntimeStatusProvider(graph, node)

    /** Set by [com.homecam.app.camera.CameraService] once the capture pipeline is up. */
    var mediaController: MediaController? = null

    /** Set alongside [mediaController] once the recorder is up. */
    var clipStore: com.homecam.app.data.ClipStore? = null

    /**
     * One authenticated (or still-authenticating) connection. Messages are drained by a
     * single consumer coroutine so that handling stays in arrival order — a handshake
     * whose `auth` overtook its `hello` would fail for no reason.
     */
    inner class PeerSession(val socket: WebSocket) : LiveViewer {
        val id: String = UUID.randomUUID().toString()
        override val sourceIp: String = socket.remoteSocketAddress?.address?.hostAddress ?: "unknown"

        val handshake = CameraHandshake(
            signer = graph.identity,
            servedCertificateHash = graph.identity.certificateFingerprint,
            isAllowed = node::isAllowed,
            activePairing = node::activePairing,
            nowMs = System::currentTimeMillis,
        )

        @Volatile var viewer: IdentityKey? = null
            private set
        @Volatile override var label: String = ""
            private set
        val authenticated: Boolean get() = viewer != null
        override val fingerprint: String get() = viewer?.shortFingerprint.orEmpty()
        override val connected: Boolean get() = socket.isOpen

        val openedAtMs: Long = System.currentTimeMillis()

        /**
         * Control RPC for this connection. It shares the WebSocket, so reading status or the
         * roster never requires a media session (docs/DECISIONS.md D5).
         */
        val rpc: RpcPeer = RpcPeer { message ->
            if (message.type == RpcMessage.Type.STREAM) awaitRoom()
            send(SignalMessage.newBuilder().setRpc(message).build())
        }

        /** The library queues without bound, so a clip read faster than the link carries it would sit in memory whole. */
        private suspend fun awaitRoom() {
            val queue = (socket as WebSocketImpl).outQueue
            while (socket.isOpen && queue.size >= MAX_QUEUED_CHUNKS) delay(QUEUE_POLL_MS)
            if (!socket.isOpen) throw IOException("the viewer is gone")
        }

        internal val inbox = Channel<SignalMessage>(INBOX_CAPACITY)
        internal var pump: Job? = null
        internal val ended = AtomicBoolean(false)

        fun send(message: SignalMessage) {
            if (socket.isOpen) runCatching { socket.send(message.toByteArray()) }
        }

        override fun sendBye(reason: Bye.Reason, detail: String) {
            send(
                SignalMessage.newBuilder()
                    .setBye(Bye.newBuilder().setReason(reason).setDetail(detail))
                    .build()
            )
            socket.close()
            // A peer that stops reading never drains the queue the close frame waits in.
            scope.launch {
                delay(CLOSE_GRACE_MS)
                socket.closeConnection(CloseFrame.NORMAL, "closed")
            }
        }

        internal fun accept(key: IdentityKey, deviceLabel: String) {
            viewer = key
            label = deviceLabel
        }
    }

    private val sessions = java.util.concurrent.ConcurrentHashMap<WebSocket, PeerSession>()
    private val rejections = RejectionCoalescer()
    private val scope: CoroutineScope get() = graph.scope

    init {
        isReuseAddr = true
        connectionLostTimeout = 30
        setWebSocketFactory(
            BoundedTlsFactory(
                PinnedTls.serverContext(graph.identity), ConnectionLimiter(), ::onRefused, ::closeUnlessAuthenticated,
            )
        )
        // A revoke has to reach a live connection, not just the next one (§2.6).
        node.onRevoked = { fingerprint -> disconnect(fingerprint, Bye.Reason.REVOKED) }
    }

    fun connection(id: String): PeerSession? = sessions.values.firstOrNull { it.id == id }

    /** Ends what the viewer is doing first: its socket closes only as fast as it reads. */
    fun disconnect(viewerFingerprint: String, reason: Bye.Reason) {
        sessions.values
            .filter { it.viewer?.shortFingerprint == viewerFingerprint }
            .forEach { session ->
                session.inbox.close()
                end(session, reason)
                session.sendBye(reason)
                session.pump?.cancel()
            }
    }

    override fun onStart() {
        Log.i(TAG, "signaling server listening on ${address.port}")
        scope.launch { graph.audit.record(AuditEvent.Kind.CAMERA_STARTED, detail = "port ${address.port}") }
    }

    override fun onOpen(conn: WebSocket, handshake: ClientHandshake) {
        if (handshake.resourceDescriptor != Signaling.PATH) {
            logTls(conn, accepted = false, reason = "path")
            conn.close()
            return
        }
        logTls(conn, accepted = true)
        val session = PeerSession(conn)
        sessions[conn] = session
        session.pump = scope.launch {
            for (message in session.inbox) {
                // A download lasts as long as the clip; the viewer's other requests must not wait for it.
                if (isDownload(message)) launch { handleOrClose(session, message) }
                else handleOrClose(session, message)
            }
        }
    }

    private fun onRefused(address: String) {
        noteRefusal(address, "limit", "too many connections")
        graph.diagnostics.tls("none", address, accepted = false, reason = "limit")
    }

    /** A peer may not sit on one of the few slots without proving who it is; a real viewer takes under a second. */
    private fun closeUnlessAuthenticated(conn: WebSocket) {
        scope.launch {
            delay(PRE_AUTH_TIMEOUT_MS)
            val session = sessions[conn]
            if (session == null) conn.closeConnection(CloseFrame.NORMAL, "timeout")
            else if (!session.authenticated) reject(session, Bye.Reason.AUTH_FAILED, "timeout")
        }
    }

    override fun onMessage(conn: WebSocket, message: String) {
        // The protocol is binary protobuf; a text frame is not something a real peer sends.
        logTls(conn, accepted = false, reason = "text")
        conn.close()
    }

    override fun onMessage(conn: WebSocket, message: ByteBuffer) {
        val session = sessions[conn] ?: return
        val parsed = runCatching { SignalMessage.parseFrom(message) }.getOrNull()
        if (parsed == null) {
            reject(session, Bye.Reason.INCOMPATIBLE, "unparseable frame")
            return
        }
        val queued = session.inbox.trySend(parsed)
        if (queued.isFailure && !queued.isClosed) {
            // A peer sending faster than the handler drains is not behaving like a viewer.
            noteRefusal(session.sourceIp, "flood", "inbox full")
            logTls(session.socket, accepted = false, reason = "flood")
            session.socket.close()
        }
    }

    override fun onClose(conn: WebSocket, code: Int, reason: String?, remote: Boolean) {
        val session = sessions.remove(conn) ?: return
        session.inbox.close()
        scope.launch { session.rpc.failAllPending("signaling channel closed") }
        session.pump?.cancel()
        end(session, Bye.Reason.HANGUP)
    }

    /** Runs once per authenticated connection, whichever of a revoke and a closed socket comes first. */
    private fun end(session: PeerSession, reason: Bye.Reason) {
        if (!session.authenticated || !session.ended.compareAndSet(false, true)) return
        listener?.onClosed(session, reason)
        val duration = System.currentTimeMillis() - session.openedAtMs
        scope.launch {
            graph.audit.record(
                AuditEvent.Kind.SESSION_CLOSED,
                viewerFingerprint = session.viewer?.shortFingerprint.orEmpty(),
                viewerLabel = session.label,
                sourceIp = session.sourceIp,
                detail = "${duration / 1000}s",
            )
        }
    }

    /**
     * The library reports a peer's bad frame here and then closes it, so [onClose] does the
     * cleaning up. With no connection named, it is the server itself that has stopped.
     */
    override fun onError(conn: WebSocket?, ex: Exception) {
        Log.w(TAG, "signaling error", ex)
        if (conn != null) conn.close() else onFailed?.invoke(ex)
    }

    private fun isDownload(message: SignalMessage): Boolean =
        message.hasRpc() && message.rpc.service == RpcMessage.Service.MEDIA &&
            message.rpc.control == Controls.Media.CLIP_DATA

    private suspend fun handleOrClose(session: PeerSession, message: SignalMessage) {
        try {
            handle(session, message)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "could not handle ${message.bodyCase}", e)
            session.sendBye(Bye.Reason.HANGUP, "internal error")
        }
    }

    private suspend fun handle(session: PeerSession, message: SignalMessage) {
        when (message.bodyCase) {
            SignalMessage.BodyCase.HELLO -> onHello(session, message)
            SignalMessage.BodyCase.AUTH -> onAuth(session, message)
            SignalMessage.BodyCase.OFFER -> ifAuthenticated(session) { listener?.onOffer(it, message.offer) }
            SignalMessage.BodyCase.ANSWER -> ifAuthenticated(session) { listener?.onAnswer(it, message.answer) }
            SignalMessage.BodyCase.CANDIDATE -> ifAuthenticated(session) { listener?.onCandidate(it, message.candidate) }
            SignalMessage.BodyCase.RPC -> ifAuthenticated(session) { it.rpc.onMessage(message.rpc) }
            SignalMessage.BodyCase.BYE -> {
                // The viewer checks its half of the media path; what it found belongs in this log too.
                val mismatch = message.bye.reason == Bye.Reason.FINGERPRINT_MISMATCH
                end(session, if (mismatch) Bye.Reason.FINGERPRINT_MISMATCH else Bye.Reason.HANGUP)
                session.socket.close()
            }
            // An unknown body from a newer viewer degrades rather than erroring (§4.2).
            else -> Unit
        }
    }

    private suspend fun onHello(session: PeerSession, message: SignalMessage) {
        when (val outcome = session.handshake.onHello(message.hello)) {
            is CameraHandshake.Outcome.Challenged ->
                session.send(SignalMessage.newBuilder().setChallenge(outcome.challenge).build())
            is CameraHandshake.Outcome.Rejected -> reject(session, outcome.reason, "hello")
            else -> reject(session, Bye.Reason.AUTH_FAILED, "hello")
        }
    }

    private suspend fun onAuth(session: PeerSession, message: SignalMessage) {
        when (val outcome = session.handshake.onAuth(message.auth)) {
            is CameraHandshake.Outcome.Accepted -> {
                // The handshake checked the allowlist some steps ago. A revoke that landed since
                // must win, and one that lands after this block finds the connection accepted
                // and disconnects it, so the check, the audit row and the accept are one step,
                // which a socket closing meanwhile must not cut in half.
                val admitted = withContext(NonCancellable) { node.admission.withLock {
                    if (!outcome.pairedNow && !node.isAllowed(outcome.viewer)) return@withLock false
                    // The name a viewer paired under stays its name; it cannot sign the log as another.
                    val label: String
                    if (outcome.pairedNow) {
                        label = outcome.label
                        node.completePairing(outcome.viewer, label, session.sourceIp, outcome.verificationPhrase)
                    } else {
                        val viewers = graph.database.viewers()
                        label = viewers.byFingerprint(outcome.viewer.shortFingerprint)?.label ?: outcome.label
                        viewers.touch(outcome.viewer.shortFingerprint, System.currentTimeMillis())
                        graph.audit.record(
                            AuditEvent.Kind.SESSION_OPENED,
                            viewerFingerprint = outcome.viewer.shortFingerprint,
                            viewerLabel = label,
                            sourceIp = session.sourceIp,
                        )
                    }
                    session.accept(outcome.viewer, label)
                    true
                } }
                if (!admitted) {
                    reject(session, Bye.Reason.ACCESS_DENIED, "auth")
                    return
                }
                if (sessions[session.socket] !== session) {
                    end(session, Bye.Reason.HANGUP)
                    return
                }
                session.send(SignalMessage.newBuilder().setAuthResult(outcome.result).build())
                session.send(
                    SignalMessage.newBuilder()
                        .setPresence(
                            Presence.newBuilder()
                                .setState(Presence.State.AVAILABLE)
                                .setCameraAlias(graph.settings.current.alias)
                        )
                        .build()
                )
                CameraServices(
                    graph = graph,
                    node = node,
                    status = statusProvider,
                    media = mediaController,
                    clips = clipStore,
                    viewerLabel = session.label,
                    viewerFingerprint = outcome.viewer.shortFingerprint,
                    viewerIp = session.sourceIp,
                    connectionId = session.id,
                    isConnected = { fingerprint ->
                        sessions.values.any { it.viewer?.shortFingerprint == fingerprint }
                    },
                ).registerOn(session.rpc)
                listener?.onAuthenticated(session)
            }
            is CameraHandshake.Outcome.Rejected -> reject(session, outcome.reason, "auth")
            else -> reject(session, Bye.Reason.AUTH_FAILED, "auth")
        }
    }

    private suspend inline fun ifAuthenticated(session: PeerSession, block: (PeerSession) -> Unit) {
        if (session.authenticated) block(session) else {
            logTls(session.socket, accepted = false, reason = "access_denied")
            session.sendBye(Bye.Reason.ACCESS_DENIED)
        }
    }

    /**
     * Every refusal is logged — §2.7 counts a rejected attempt as an access event — but a
     * peer repeating the same refusal is one row and a count, so a flood cannot grow the
     * audit table or bury the rejection that matters.
     */
    private fun reject(session: PeerSession, reason: Bye.Reason, stage: String) {
        noteRefusal(session.sourceIp, stage, reason.name, session.viewer?.shortFingerprint.orEmpty())
        logTls(session.socket, accepted = false, reason = tlsReason(stage, reason))
        session.sendBye(reason, stage)
    }

    /** A fixed token. The audit row keeps the stage text; this line does not copy it. */
    private fun tlsReason(stage: String, reason: Bye.Reason): String = when (stage) {
        "timeout" -> "timeout"
        "unparseable frame" -> "unparseable"
        "hello" -> "hello:${reason.name.lowercase()}"
        "auth" -> "auth:${reason.name.lowercase()}"
        else -> "refused"
    }

    private fun logTls(socket: WebSocket, accepted: Boolean, reason: String? = null) {
        val protocol = if (socket.hasSSLSupport()) {
            runCatching { socket.sslSession.protocol }.getOrDefault("unknown")
        } else {
            "unknown"
        }
        graph.diagnostics.tls(protocol, socket.remoteSocketAddress?.address?.hostAddress, accepted, reason)
    }

    private fun noteRefusal(sourceIp: String, stage: String, reason: String, fingerprint: String = "") {
        val key = "$sourceIp|$stage"
        when (val decision = rejections.onReject(key, System.currentTimeMillis())) {
            RejectionCoalescer.Decision.Record -> scope.launch {
                graph.audit.record(
                    AuditEvent.Kind.CONNECTION_REJECTED,
                    viewerFingerprint = fingerprint,
                    sourceIp = sourceIp,
                    detail = "$stage: $reason",
                )
            }
            is RejectionCoalescer.Decision.Suppress -> if (decision.startsWindow) scope.launch {
                delay(rejections.windowDurationMs)
                val count = rejections.takeSuppressed(key)
                if (count > 0) graph.audit.record(
                    AuditEvent.Kind.CONNECTION_REJECTED,
                    sourceIp = sourceIp,
                    detail = "$stage: $reason, and $count more in ${rejections.windowDurationMs / 1000}s",
                )
            }
        }
    }

    private companion object {
        const val TAG = "SignalingServer"

        // The largest legitimate frame is an SDP or a 48 KB clip chunk; 256 KB leaves headroom.
        const val MAX_FRAME_BYTES = 256 * 1024
        const val INBOX_CAPACITY = 256
        const val PRE_AUTH_TIMEOUT_MS = 10_000L
        const val CLOSE_GRACE_MS = 2_000L
        const val MAX_QUEUED_CHUNKS = 8
        const val QUEUE_POLL_MS = 5L
    }
}
