package com.homecam.app.camera

import com.homecam.app.media.LiveMedia
import com.homecam.proto.AuditEvent
import com.homecam.proto.Bye
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** The connection a live session was asked for on. One viewer can briefly hold two. */
interface LiveViewer {
    val fingerprint: String
    val label: String
    val sourceIp: String
    val connected: Boolean
    fun sendBye(reason: Bye.Reason, detail: String = "")
}

/**
 * At most one media session at a time, and the newest wins. A camera that answers
 * "busy" when you pick up your own phone is a camera you stop trusting to be there;
 * the displaced viewer gets SESSION_REPLACED, which says what happened.
 *
 * One session starts or ends at a time, so one that privacy mode or a revoke must end is either
 * refused in [open] or visible to them.
 */
class LiveSessions<V : LiveViewer, M : LiveMedia>(
    private val host: Host<V, M>,
    /** Outlives the caller: a session's end is recorded even when the connection that caused it is gone. */
    private val scope: CoroutineScope,
    private val nowMs: () -> Long = System::currentTimeMillis,
) {
    class Session<V, M>(val viewer: V, val media: M, val startedAtMs: Long)

    interface Host<V : LiveViewer, M : LiveMedia> {
        /** Throws when privacy mode is on. */
        fun refusePrivate()

        /** Checks the allowlist and writes the "opened" row in one step with a revoke. False when refused. */
        suspend fun admit(viewer: V): Boolean

        fun start(session: Session<V, M>)
        fun logEnd(mediaId: String, reason: Bye.Reason, detail: String, durationMs: Long)

        /** The media is closed; whatever [start] engaged is let go. */
        fun release()
        suspend fun audit(kind: AuditEvent.Kind, viewer: V, detail: String)
    }

    private val lock = Mutex()
    @Volatile var current: Session<V, M>? = null
        private set

    /**
     * [find] is asked once this is the only session starting or ending. [build] is given the way
     * the media says that it has to end.
     */
    suspend fun open(
        find: () -> V?,
        build: (viewer: V, tearDown: (Bye.Reason, String) -> Unit) -> M,
    ): Session<V, M> = lock.withLock {
        host.refusePrivate()
        val viewer = find() ?: error("the connection is gone")
        check(host.admit(viewer)) { "viewer ${viewer.fingerprint} is not admitted" }

        val reopening = current?.viewer === viewer
        if (reopening) close(Bye.Reason.HANGUP, "new lens set")
        else close(Bye.Reason.SESSION_REPLACED, "replaced by ${viewer.fingerprint}")

        var opened: Session<V, M>? = null
        val media = build(viewer) { reason, detail ->
            opened?.let { mine -> scope.launch { end(reason, detail, mine) } }
        }
        val session = Session(viewer, media, nowMs())
        opened = session
        current = session
        // A revoke during setup closed the socket before this session was visible to its teardown.
        if (!viewer.connected) {
            close(Bye.Reason.REVOKED, "viewer gone during setup")
            error("viewer ${viewer.fingerprint} disconnected during setup")
        }
        host.start(session)
        session
    }

    suspend fun end(reason: Bye.Reason, detail: String) = lock.withLock { close(reason, detail) }

    /** Another connection's session, even the same viewer's, is left alone. */
    fun onConnectionClosed(viewer: V, reason: Bye.Reason) {
        scope.launch { lock.withLock { if (current?.viewer === viewer) close(reason, "connection closed") } }
    }

    private suspend fun end(reason: Bye.Reason, detail: String, expected: Session<V, M>) =
        lock.withLock { if (current === expected) close(reason, detail) }

    /** The caller holds [lock]. */
    private suspend fun close(reason: Bye.Reason, detail: String) {
        val ending = current ?: return
        current = null
        host.logEnd(ending.media.id, reason, detail, nowMs() - ending.startedAtMs)
        ending.media.close()
        host.release()
        if (reason == Bye.Reason.FINGERPRINT_MISMATCH) {
            // §2.5 says this one is not just a teardown: it is an event the owner is
            // told about, because it means something got between the two devices.
            host.audit(AuditEvent.Kind.FINGERPRINT_MISMATCH, ending.viewer, detail)
        }
        // Whenever the camera rather than the viewer ended it, the viewer is told why.
        if (reason != Bye.Reason.HANGUP) ending.viewer.sendBye(reason, detail)
        val seconds = (nowMs() - ending.startedAtMs) / 1000
        host.audit(AuditEvent.Kind.SESSION_CLOSED, ending.viewer, "${seconds}s · $detail")
    }
}
