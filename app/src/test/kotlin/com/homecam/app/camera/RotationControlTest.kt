package com.homecam.app.camera

import com.homecam.proto.Rotation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class RotationControlTest {

    private class Lens(override var front: Boolean) : TurnableLens {
        override var orientationDegrees = 0
            private set
        override fun setOrientation(degrees: Int) { orientationDegrees = degrees }
    }

    private class Sensor : AngleSensor {
        var onAngle: ((Int) -> Unit)? = null
        var wake: (() -> Unit)? = null
        override fun start(onAngle: (Int) -> Unit) { this.onAngle = onAngle }
        override fun stop() { onAngle = null }
        override fun wakeIn(delayMs: Long, action: () -> Unit) { wake = action }
        override fun cancelWake() { wake = null }
    }

    private val back = Lens(front = false)
    private val front = Lens(front = true)
    private var open = listOf(back, front)
    private var setting = automatic()
    private var now = 10_000L
    private val sensor = Sensor()
    private val log = mutableListOf<String>()
    private val rotation = RotationControl(
        setting = { setting },
        lenses = { open },
        sensor = sensor,
        log = { auto, degrees, source -> log += "$auto $degrees $source" },
        nowMs = { now },
    )

    private fun automatic() = Rotation.newBuilder().setAuto(true).build()
    private fun fixed(degrees: Int) = Rotation.newBuilder().setDegrees(degrees).build()

    private fun choose(next: Rotation) {
        setting = next
        rotation.onSetting(next)
    }

    /** Holds the phone at [angle] with the sensor silent after the first reading, until nothing is waiting. */
    private fun hold(angle: Int) {
        sensor.onAngle!!(angle)
        repeat(3) {
            val wake = sensor.wake ?: return
            sensor.wake = null
            now += 1_000
            wake()
        }
    }

    @Test
    fun `a quarter held for a second turns both lenses, the front one the other way`() {
        choose(automatic())
        sensor.onAngle!!(90)
        assertEquals("not before it is held", 0, back.orientationDegrees)
        hold(90)
        assertEquals(90, back.orientationDegrees)
        assertEquals(270, front.orientationDegrees)
        assertEquals(listOf("true 0 setting", "true 90 sensor"), log)
        assertNull("a settled quarter needs no further wake-up", sensor.wake)
    }

    @Test
    fun `a phone laid flat keeps the last quarter`() {
        choose(automatic())
        hold(90)
        sensor.onAngle!!(-1)
        assertEquals(90, back.orientationDegrees)
        assertNull(sensor.wake)
    }

    @Test
    fun `a set quarter turns every lens alike and stops listening`() {
        choose(automatic())
        choose(fixed(180))
        assertEquals(listOf(180, 180), open.map { it.orientationDegrees })
        assertNull(sensor.onAngle)
    }

    @Test
    fun `turning automatic back on applies the quarter last seen`() {
        choose(automatic())
        hold(90)
        choose(fixed(0))
        choose(automatic())
        assertEquals(90, back.orientationDegrees)
        assertEquals("true 90 setting", log.last())
    }

    @Test
    fun `a quarter set by hand is logged once, as set by hand`() {
        choose(automatic())
        log.clear()
        rotation.setByHand(270)
        assertNull(sensor.onAngle)
        choose(fixed(270))
        assertEquals(listOf("false 270 manual"), log)
        choose(fixed(90))
        assertEquals("false 90 setting", log.last())
    }

    @Test
    fun `a sensor reading that arrives after the switch to a set quarter changes nothing`() {
        choose(automatic())
        val late = sensor.onAngle!!
        choose(fixed(0))
        late(90)
        now += 5_000
        late(90)
        assertEquals(0, back.orientationDegrees)
        assertNull(sensor.wake)
    }

    @Test
    fun `a lens about to open is told its turn`() {
        assertEquals("nothing sensed yet", 0, rotation.degreesFor(front = true))
        choose(automatic())
        hold(90)
        assertEquals(90, rotation.degreesFor(front = false))
        assertEquals(270, rotation.degreesFor(front = true))
        choose(fixed(90))
        assertEquals("a set quarter is not mirrored", 90, rotation.degreesFor(front = true))
    }

    @Test
    fun `a primary that moves to the front lens is turned for it`() {
        choose(automatic())
        hold(90)
        open = listOf(back)
        back.front = true
        rotation.onPrimaryLensChanged()
        assertEquals(270, back.orientationDegrees)
        assertEquals("true 270 sensor", log.last())
    }

    @Test
    fun `nothing is logged before a lens is open`() {
        open = emptyList()
        choose(automatic())
        choose(fixed(90))
        assertTrue(log.isEmpty())
        assertFalse(sensor.onAngle != null)
    }
}
