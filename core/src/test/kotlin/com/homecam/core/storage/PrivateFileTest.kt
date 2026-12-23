package com.homecam.core.storage

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

class PrivateFileTest {

    @get:Rule val folder = TemporaryFolder()

    @Test
    fun `a write replaces the contents, for the owner alone`() {
        val path = File(folder.root, "sub/settings")
        val file = PrivateFile(path)
        assertNull(file.readOrNull())

        file.write(byteArrayOf(1, 2, 3))
        file.write(byteArrayOf(4))

        assertArrayEquals(byteArrayOf(4), file.readOrNull())
        assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(path.toPath())))
        assertEquals(listOf("settings"), path.parentFile!!.list()!!.toList())
    }

    @Test
    fun `a write that was cut off leaves the last complete contents`() {
        val path = File(folder.root, "settings")
        PrivateFile(path).write(byteArrayOf(1, 2, 3))
        File(folder.root, "settings.new").writeBytes(byteArrayOf(9))

        assertArrayEquals(byteArrayOf(1, 2, 3), PrivateFile(path).readOrNull())
    }
}
