package com.homecam.app.data

import com.homecam.proto.RetentionPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class ClipStoreBeforeUnlockTest {

    @get:Rule val folder = TemporaryFolder()

    private val sealed by lazy { folder.newFolder("sealed") }
    private val open by lazy { folder.newFolder("open") }
    private val dao = InMemoryClipDao()
    private var unlocked = false
    private val store by lazy { ClipStore(dao, sealed, open) { unlocked } }

    private fun clip(id: String, dir: File, onDisk: Boolean = true): File = runBlocking {
        val file = File(dir, "$id.mp4")
        if (onDisk) file.writeText("video $id")
        dao.upsert(ClipEntity(id, file.absolutePath, System.currentTimeMillis(), 1000, file.length(), 1, 1, false, false, "", ""))
        file
    }

    private fun prune() = runBlocking { store.prune(RetentionPolicy.newBuilder().setMinFreeSpaceGb(1).build()) }

    @Test
    fun `a sealed clip that cannot be seen keeps its record`() = runBlocking {
        clip("sealed", sealed, onDisk = false)
        clip("gone", open, onDisk = false)

        prune()

        assertEquals(listOf("sealed"), dao.all().map { it.id })
        assertFalse(store.delete("sealed"))
        assertEquals(1, dao.all().size)
    }

    @Test
    fun `a sealed clip whose file is gone loses its record once the phone is unlocked`() {
        clip("gone", sealed, onDisk = false)
        unlocked = true
        prune()
        assertTrue(runBlocking { dao.all() }.isEmpty())
    }

    @Test
    fun `the first unlock moves waiting clips and later clips go straight to sealed storage`() = runBlocking {
        assertEquals(open, store.directory)
        val waiting = clip("a", open)
        File(waiting.path + ".jpg").writeText("thumb")
        assertNull(store.sealFinished())

        unlocked = true

        assertEquals(sealed, store.directory)
        assertEquals(ClipStore.Sealed(clips = 1, bytes = waiting.length(), failed = 0), store.sealFinished())
        assertEquals(File(sealed, "a.mp4").absolutePath, dao.byId("a")!!.path)
        assertEquals("video a", store.file("a")!!.readText())
        assertEquals("thumb", store.thumbnail("a")!!.readText())
        assertTrue(open.list()!!.isEmpty())
        assertNull(store.sealFinished())
    }

    @Test
    fun `one clip that cannot be moved does not stop the rest`() = runBlocking {
        clip("lost", open, onDisk = false)
        clip("b", open)
        unlocked = true

        val moved = store.sealFinished()!!

        assertEquals(1, moved.clips)
        assertEquals(1, moved.failed)
        assertTrue(File(sealed, "b.mp4").exists())
    }

    @Test
    fun `a clip deleted while it was being moved leaves no copy`() = runBlocking {
        clip("a", open)
        unlocked = true
        dao.beforeSetPath = { dao.delete("a") }

        store.sealFinished()

        assertTrue(sealed.list()!!.isEmpty())
        assertTrue(open.list()!!.isEmpty())
    }
}

private class InMemoryClipDao : ClipDao {
    private val rows = linkedMapOf<String, ClipEntity>()
    var beforeSetPath: suspend () -> Unit = {}

    override suspend fun upsert(clip: ClipEntity) { rows[clip.id] = clip }
    override fun observeAll(): Flow<List<ClipEntity>> = emptyFlow()
    override suspend fun all() = rows.values.toList()
    override suspend fun byId(id: String) = rows[id]
    override suspend fun between(sinceMs: Long, untilMs: Long, limit: Int) = all()
    override suspend fun labelsBetween(sinceMs: Long, untilMs: Long) = emptyList<ClipLabels>()
    override suspend fun delete(id: String) { rows.remove(id) }
    override suspend fun setPinned(id: String, pinned: Boolean) { rows[id] = rows.getValue(id).copy(pinned = pinned) }
    override suspend fun setPath(id: String, path: String): Int {
        beforeSetPath()
        rows[id] = rows[id]?.copy(path = path) ?: return 0
        return 1
    }
}
