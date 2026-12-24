package com.homecam.app.camera

import org.junit.Assert.assertEquals
import org.junit.Test

class CameraNotificationsTest {

    @Test
    fun `the status names whoever is watching`() {
        assertEquals("● LIVE — Pocket phone is watching", CameraNotifications.statusBody(false, "Pocket phone"))
        assertEquals("Watching. No one is connected.", CameraNotifications.statusBody(false, null))
    }

    @Test
    fun `privacy mode wins over a viewer whose session is still ending`() {
        assertEquals("Privacy mode", CameraNotifications.statusBody(true, "Pocket phone"))
        assertEquals("Privacy mode", CameraNotifications.statusBody(true, null))
    }
}
