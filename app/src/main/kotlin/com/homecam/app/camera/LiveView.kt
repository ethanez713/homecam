package com.homecam.app.camera

import android.content.Context
import com.homecam.app.AppGraph
import com.homecam.app.data.AuditLog
import com.homecam.app.media.CameraMediaSession
import com.homecam.app.media.CameraMediaSession.LensVideo
import com.homecam.app.media.ContinuousCapture
import com.homecam.app.net.SignalingServer.PeerSession
import com.homecam.proto.AuditEvent
import com.homecam.proto.Bye
import com.homecam.proto.Candidate
import com.homecam.proto.Resolution
import com.homecam.proto.Sdp
import com.homecam.proto.SessionConfig
import com.homecam.proto.SessionStatus
import com.homecam.proto.SignalMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/** The live picture: [LiveSessions] over WebRTC, and what a viewer may ask of the session it holds. */
class LiveView(
    private val context: Context,
    private val graph: AppGraph,
    private val host: Host,
    /** Ends with the service. */
    private val scope: CoroutineScope,
) {
    interface Host {
        val primaryLensId: String
        val primaryCapture: ContinuousCapture

        /** The selected second lens, or null when there is none. Its capture is null while it is paused. */
        val secondary: LensVideo?
        val bitrateCapBps: Int
        fun refusePrivate()

        /** The media is running, and has not been given a size yet. */
        fun onStarted()
        fun onWatching(viewer: PeerSession)
        fun onEnded()
    }

    private val sessions = LiveSessions(SessionHost(), graph.scope)
    private var requestedWidth = 0
    private var requestedHeight = 0

    val media: CameraMediaSession? get() = sessions.current?.media
    val viewer: PeerSession? get() = sessions.current?.viewer

    suspend fun open(find: () -> PeerSession?, config: SessionConfig): SessionStatus {
        val session = sessions.open(find) { viewer, tearDown -> build(viewer, config, tearDown) }
        return status(session.viewer.fingerprint)
    }

    suspend fun end(reason: Bye.Reason, detail: String) = sessions.end(reason, detail)

    fun onConnectionClosed(viewer: PeerSession, reason: Bye.Reason) = sessions.onConnectionClosed(viewer, reason)

    fun onAnswer(viewer: PeerSession, sdp: Sdp) { mediaOf(viewer)?.onAnswer(sdp) }

    fun onCandidate(viewer: PeerSession, candidate: Candidate) { mediaOf(viewer)?.onCandidate(candidate) }

    private fun mediaOf(viewer: PeerSession) = sessions.current?.takeIf { it.viewer === viewer }?.media

    /** Scales the live sender only. The recording keeps the capture's encoder and bitrate (D6); height 0 asks for that capture size. */
    suspend fun setResolution(resolution: Resolution): SessionStatus {
        requestedWidth = resolution.width
        requestedHeight = resolution.height
        applyScale()
        return status(viewer?.fingerprint.orEmpty())
    }

    /** The capture changed size under the session. */
    fun applyScale() { media?.setLiveResolution(requestedWidth, requestedHeight) }

    suspend fun status(viewerFingerprint: String): SessionStatus {
        val current = sessions.current?.takeIf { it.viewer.fingerprint == viewerFingerprint }
            ?: return SessionStatus.getDefaultInstance()

        val stats = withTimeoutOrNull(STATS_TIMEOUT_MS) {
            suspendCancellableCoroutine { continuation ->
                current.media.stats { continuation.resume(it) { _, _, _ -> } }
            }
        } ?: CameraMediaSession.Stats()

        val capture = host.primaryCapture
        return SessionStatus.newBuilder()
            .setSessionId(current.media.id)
            .setActive(true)
            .setStartedAtMs(current.startedAtMs)
            .setVideoWidth(stats.width.takeIf { it > 0 } ?: capture.format.width)
            .setVideoHeight(stats.height.takeIf { it > 0 } ?: capture.format.height)
            .setBitrateKbps(stats.bitrateKbps)
            .setRttMs(stats.rttMs)
            .setPacketsLost(stats.packetsLost)
            .setOrientationDegrees(capture.orientationDegrees)
            .build()
    }

    private fun build(viewer: PeerSession, config: SessionConfig, tearDown: (Bye.Reason, String) -> Unit) =
        CameraMediaSession(
            context = context,
            config = CameraMediaSession.Config(audio = config.audio && graph.settings.current.microphone),
            transport = object : CameraMediaSession.Transport {
                override fun sendOffer(sdp: Sdp) =
                    viewer.send(SignalMessage.newBuilder().setOffer(sdp).build())

                override fun sendCandidate(candidate: Candidate) =
                    viewer.send(SignalMessage.newBuilder().setCandidate(candidate).build())

                override fun tearDown(reason: Bye.Reason, detail: String) = tearDown(reason, detail)
            },
        )

    private inner class SessionHost : LiveSessions.Host<PeerSession, CameraMediaSession> {
        override fun refusePrivate() = host.refusePrivate()

        // Setup takes long enough for a revoke to land in the middle, and a row written after it
        // would claim a revoked viewer opened a session.
        override suspend fun admit(viewer: PeerSession): Boolean = graph.cameraNode.admission.withLock {
            val key = viewer.viewer
            if (key == null || !graph.cameraNode.isAllowed(key)) return@withLock false
            audit(AuditEvent.Kind.SESSION_OPENED, viewer, AuditLog.LIVE_VIDEO)
            true
        }

        override fun start(session: LiveSessions.Session<PeerSession, CameraMediaSession>) {
            val lenses = listOfNotNull(LensVideo(host.primaryLensId, host.primaryCapture), host.secondary)
            session.media.start(lenses, host.bitrateCapBps)
            graph.diagnostics.liveStart(session.media.id, lenses.map { it.id })
            logStats(session)
            host.onStarted()
            // A size is asked for per session; the last viewer's does not carry over.
            requestedWidth = 0
            requestedHeight = 0
            applyScale()
            host.onWatching(session.viewer)
        }

        override fun logEnd(mediaId: String, reason: Bye.Reason, detail: String, durationMs: Long) =
            graph.diagnostics.liveEnd(mediaId, reason.name, detail, durationMs)

        override fun release() = host.onEnded()

        override suspend fun audit(kind: AuditEvent.Kind, viewer: PeerSession, detail: String) {
            graph.audit.record(
                kind,
                viewerFingerprint = viewer.fingerprint,
                viewerLabel = viewer.label,
                sourceIp = viewer.sourceIp,
                detail = detail,
            )
        }
    }

    /** A frozen live picture is otherwise undiagnosable afterwards: was the camera sending? */
    private fun logStats(session: LiveSessions.Session<PeerSession, CameraMediaSession>) {
        scope.launch {
            while (sessions.current === session) {
                delay(STATS_EVERY_MS)
                if (sessions.current !== session) break
                session.media.stats { graph.diagnostics.liveStats(session.media.id, it) }
            }
        }
    }

    private companion object {
        const val STATS_TIMEOUT_MS = 2_000L
        const val STATS_EVERY_MS = 3_000L
    }
}
