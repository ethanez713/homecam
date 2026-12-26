package com.homecam.core.storage

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class FileRelocationTest {

    @get:Rule val folder = TemporaryFolder()

    private val from by lazy { folder.newFolder("sealed") }
    private val to by lazy { folder.newFolder("open") }
    private val move by lazy { FileRelocation(from, to) { it.startsWith("databases/") || it == "files/settings.pb" } }

    private fun File.put(name: String, text: String) = File(this, name).apply { parentFile!!.mkdirs(); writeText(text) }

    @Test
    fun `copying leaves the originals whole until they are removed`() {
        from.put("databases/homecam.db", "rows")
        from.put("files/settings.pb", "masks")
        from.put("files/alert-agreement.key", "private")

        move.copy()

        assertEquals("rows", File(to, "databases/homecam.db").readText())
        assertEquals("masks", File(from, "files/settings.pb").readText())
        assertFalse(File(to, "files/alert-agreement.key").exists())

        move.removeOriginals()

        assertFalse(File(from, "databases/homecam.db").exists())
        assertTrue(File(from, "files/alert-agreement.key").exists())
    }

    @Test
    fun `a copy cut short is replaced, its write-ahead log included`() {
        from.put("databases/homecam.db", "new rows")
        to.put("databases/homecam.db", "old rows")
        to.put("databases/homecam.db-wal", "a log of other rows")

        move.copy()

        assertEquals("new rows", File(to, "databases/homecam.db").readText())
        assertFalse(File(to, "databases/homecam.db-wal").exists())
    }
}
