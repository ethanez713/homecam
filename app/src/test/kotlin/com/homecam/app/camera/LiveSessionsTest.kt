package com.homecam.app.camera

import com.homecam.app.media.LiveMedia
import com.homecam.proto.AuditEvent
import com.homecam.proto.Bye
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class LiveSessionsTest {

    private val done = mutableListOf<String>()

    private inner class Viewer(override val fingerprint: String) : LiveViewer {
        override val label = "phone $fingerprint"
        override val sourceIp = "192.0.2.7"
        override var connected = true
        override fun sendBye(reason: Bye.Reason, detail: String) { done += "$fingerprint bye $reason" }
    }

    private inner class Media(
        override val id: String,
        val tearDown: (Bye.Reason, String) -> Unit,
    ) : LiveMedia {
        override fun close() { done += "$id closed" }
    }

    private inner class Host : LiveSessions.Host<Viewer, Media> {
        var private = false
        var allowed = true
        var gate = CompletableDeferred(Unit)
        override fun refusePrivate() = check(!private) { "privacy mode" }
        override suspend fun admit(viewer: Viewer): Boolean {
            gate.await()
            if (allowed) done += "${viewer.fingerprint} opened"
            return allowed
        }
        override fun start(session: LiveSessions.Session<Viewer, Media>) { done += "${session.media.id} started" }
        override fun logEnd(mediaId: String, reason: Bye.Reason, detail: String, durationMs: Long) {
            done += "$mediaId ended $reason after $durationMs"
        }
        override fun release() { done += "released" }
        override suspend fun audit(kind: AuditEvent.Kind, viewer: Viewer, detail: String) {
            done += "${viewer.fingerprint} $kind $detail"
        }
    }

    private val host = Host()
    private var now = 0L
    private var built = 0
    private val sessions = LiveSessions(host, CoroutineScope(Dispatchers.Unconfined)) { now }
    private val a = Viewer("A")
    private val b = Viewer("B")

    private suspend fun open(viewer: Viewer?) =
        sessions.open({ viewer }) { _, tearDown -> Media("m${++built}", tearDown) }

    private fun take(): List<String> = done.toList().also { done.clear() }

    @Test
    fun `the newest viewer wins and the one before is told why`() = runBlocking {
        open(a)
        now = 65_000
        take()
        open(b)
        assertEquals(
            listOf(
                "B opened", "m1 ended SESSION_REPLACED after 65000", "m1 closed", "released",
                "A bye SESSION_REPLACED", "A SESSION_CLOSED 65s · replaced by B", "m2 started",
            ),
            take(),
        )
        assertSame(b, sessions.current?.viewer)
    }

    @Test
    fun `asking again on the same connection starts over without a goodbye`() = runBlocking {
        open(a)
        take()
        open(a)
        val steps = take()
        assertTrue("A SESSION_CLOSED 0s · new lens set" in steps)
        assertTrue(steps.none { "bye" in it })
        assertEquals("m2", sessions.current?.media?.id)
    }

    @Test
    fun `a refused viewer leaves whoever is watching alone`() = runBlocking {
        open(a)
        take()
        host.allowed = false
        assertThrows(IllegalStateException::class.java) { runBlocking { open(b) } }
        host.allowed = true
        host.private = true
        assertThrows(IllegalStateException::class.java) { runBlocking { open(b) } }
        host.private = false
        assertThrows(IllegalStateException::class.java) { runBlocking { open(null) } }
        assertEquals(emptyList<String>(), take())
        assertSame(a, sessions.current?.viewer)
    }

    @Test
    fun `a viewer that vanished during setup is closed and never started`() = runBlocking {
        a.connected = false
        assertThrows(IllegalStateException::class.java) { runBlocking { open(a) } }
        assertNull(sessions.current)
        val steps = take()
        assertTrue("A SESSION_CLOSED 0s · viewer gone during setup" in steps)
        assertTrue(steps.none { "started" in it })
    }

    @Test
    fun `media that fails ends its own session and not the one that replaced it`() = runBlocking {
        val first = open(a).media
        val second = open(b).media
        take()
        first.tearDown(Bye.Reason.NO_FRAME, "ice failed")
        assertEquals(emptyList<String>(), take())
        second.tearDown(Bye.Reason.NO_FRAME, "ice failed")
        assertNull(sessions.current)
        assertEquals("B SESSION_CLOSED 0s · ice failed", take().last())
    }

    @Test
    fun `a closed connection ends only the session that was opened on it`() = runBlocking {
        val sameViewerNewConnection = Viewer("A")
        open(sameViewerNewConnection)
        sessions.onConnectionClosed(a, Bye.Reason.HANGUP)
        assertSame(sameViewerNewConnection, sessions.current?.viewer)
        sessions.onConnectionClosed(sameViewerNewConnection, Bye.Reason.HANGUP)
        assertNull(sessions.current)
    }

    @Test
    fun `a fingerprint mismatch gets its own audit row before the closing one`() = runBlocking {
        open(a).media.tearDown(Bye.Reason.FINGERPRINT_MISMATCH, "dtls")
        assertEquals(
            listOf("A FINGERPRINT_MISMATCH dtls", "A bye FINGERPRINT_MISMATCH", "A SESSION_CLOSED 0s · dtls"),
            take().takeLast(3),
        )
    }

    @Test
    fun `an end that arrives while a session is opening waits and then ends it`() = runBlocking {
        host.gate = CompletableDeferred()
        val opening = async { open(a) }
        yield()
        val ending = async { sessions.end(Bye.Reason.CAMERA_DISABLED, "privacy mode") }
        yield()
        assertEquals(emptyList<String>(), take())
        host.gate.complete(Unit)
        opening.await()
        ending.await()
        assertNull(sessions.current)
        assertEquals("A SESSION_CLOSED 0s · privacy mode", take().last())
    }

    @Test
    fun `ending when nobody is watching does nothing`() = runBlocking {
        sessions.end(Bye.Reason.CAMERA_DISABLED, "camera stopped")
        assertEquals(emptyList<String>(), take())
    }
}
