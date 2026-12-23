package com.homecam.core

import com.homecam.core.signaling.DeviceLabel
import org.junit.Assert.assertEquals
import org.junit.Test

class DeviceLabelTest {

    @Test
    fun `an ordinary name is kept as it is`() {
        assertEquals("Zoë's Pixel 9 📱", DeviceLabel.clean("Zoë's Pixel 9 📱"))
    }

    @Test
    fun `a name cannot break a line or reverse the text after it`() {
        assertEquals("Phone  revoked 10:42", DeviceLabel.clean("Phone\r\nrevoked\u202E 10:42\u0000"))
    }

    @Test
    fun `a long name is cut without splitting a character in two`() {
        assertEquals("a".repeat(60), DeviceLabel.clean("a".repeat(500)))
        assertEquals("a".repeat(59), DeviceLabel.clean("a".repeat(59) + "📱"))
    }

    @Test
    fun `a name with nothing printable in it says so`() {
        assertEquals(DeviceLabel.UNNAMED, DeviceLabel.clean(" \n\u200B "))
    }
}
