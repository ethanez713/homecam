package com.homecam.app.camera

import com.homecam.proto.DetectionReminder
import com.homecam.proto.SettingsSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class ResponseActionsTest {

    private var settings = SettingsSnapshot.newBuilder().setArmed(true)
        .setDetectionReminder(DetectionReminder.newBuilder().setEnabled(true).setIntervalMinutes(10))
        .build()
    private var privacy = false
    private var now = 1_000_000_000L
    private val done = mutableListOf<String>()
    private val viewer = Actor("AAAA-BBBB", "Pocket phone", "192.0.2.7")
    private val actions = ResponseActions(
        settings = { settings },
        soundSiren = { done += "sound $it" },
        stopSiren = { done += "stop" },
        refusePrivate = { check(!privacy) { "privacy mode" } },
        record = { detail, by -> done += "record $detail by ${by?.label}" },
        alert = { done += "alert $it" },
        log = { on, seconds -> done += "log $on $seconds" },
        remind = { done += "remind" },
        nowMs = { now },
    )

    @Test
    fun `sounding the siren is recorded against whoever did it and alerts everyone`() {
        actions.setSiren(true, 45, viewer)
        assertEquals(listOf("log true 45", "sound 45", "record siren by Pocket phone", "alert siren"), done)
    }

    @Test
    fun `a siren asked for without a length runs for thirty seconds`() {
        actions.setSiren(true, 0, viewer)
        assertEquals("sound 30", done[1])
    }

    @Test
    fun `privacy mode refuses the siren but never stopping it`() {
        privacy = true
        assertThrows(IllegalStateException::class.java) { actions.setSiren(true, 45, viewer) }
        assertEquals(emptyList<String>(), done)
        actions.setSiren(false, 0, viewer)
        assertEquals(listOf("log false 0", "stop"), done)
    }

    @Test
    fun `the reminder comes once per interval, and not while disarmed`() {
        actions.tick()
        now += 9 * 60_000
        actions.tick()
        assertEquals(1, done.size)
        now += 60_000
        actions.tick()
        assertEquals(2, done.size)
        settings = settings.toBuilder().setArmed(false).build()
        now += 60 * 60_000
        actions.tick()
        assertEquals(2, done.size)
    }
}
