package com.homecam.app.viewer

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ClipCacheTest {

    @get:Rule val folder = TemporaryFolder()

    private val cache by lazy { ClipCache(folder.root, maxBytes = 300) }

    private fun clip(id: String, bytes: Int, playedAtMs: Long): File =
        cache.file(id).apply { writeBytes(ByteArray(bytes)); setLastModified(playedAtMs) }

    @Test
    fun `the least recently played clips go first, and never the one just fetched`() {
        clip("old", 100, playedAtMs = 1_000)
        clip("recent", 150, playedAtMs = 3_000)
        clip("older", 100, playedAtMs = 2_000)
        val fetched = clip("fetched", 120, playedAtMs = 500)

        cache.trim(fetched)

        assertEquals(setOf("fetched.mp4", "recent.mp4"), folder.root.list()!!.toSet())
    }

    @Test
    fun `playing a clip again makes it the last to go`() {
        clip("first", 100, playedAtMs = 1_000)
        clip("second", 100, playedAtMs = 2_000)
        cache.hit("first", 100)

        cache.trim(clip("fetched", 150, playedAtMs = 3_000))

        assertEquals(setOf("fetched.mp4", "first.mp4"), folder.root.list()!!.toSet())
    }

    @Test
    fun `a clip of the wrong size is not a hit`() {
        clip("short", 90, playedAtMs = 1_000)
        assertNull(cache.hit("short", 100))
        assertEquals("short.mp4", cache.hit("short", 0)?.name)
    }

    @Test
    fun `an id that names another place is refused`() {
        for (id in listOf("../settings", "a/b", "", "..")) {
            assertThrows(IllegalArgumentException::class.java) { cache.file(id) }
        }
    }
}
