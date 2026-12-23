package com.homecam.app.data

import com.homecam.proto.AuditEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class AuditLogTest {

    @get:Rule val folder = TemporaryFolder()

    private val dao = InMemoryAuditDao()
    private val marker by lazy { File(folder.root, "head") }
    private val log by lazy { AuditLog(dao, marker) }

    private fun record(times: Int = 1) = runBlocking {
        repeat(times) { log.record(AuditEvent.Kind.CONNECTION_REJECTED, sourceIp = "10.0.0.9") }
    }

    private fun valid() = runBlocking { log.verify().valid }

    @Test
    fun `entries written after the tail was cut off do not hide that it was`() {
        record(4)
        dao.rows.removeAt(3)
        assertFalse(valid())

        record(3)

        assertFalse("the next entry covered the missing one", valid())
    }

    @Test
    fun `entries written after the whole log was emptied do not hide it`() {
        record(4)
        dao.rows.clear()

        record(5)

        assertFalse(valid())
    }

    @Test
    fun `a crash between the row and its marker is not tampering`() {
        record(2)
        val stale = marker.readBytes()
        record()
        marker.writeBytes(stale)
        assertTrue(valid())

        record()

        assertTrue(valid())
    }

    private class InMemoryAuditDao : AuditDao {
        val rows = mutableListOf<AuditEntity>()
        override suspend fun insert(entry: AuditEntity) { rows += entry }
        override suspend fun last() = rows.maxByOrNull { it.seq }
        override suspend fun all() = rows.sortedBy { it.seq }
        override fun observeRecent(limit: Int): Flow<List<AuditEntity>> = emptyFlow()
        override suspend fun between(sinceMs: Long, untilMs: Long, limit: Int) = rows.toList()
        override suspend fun between(sinceMs: Long, untilMs: Long, kinds: List<Int>, limit: Int) = rows.toList()
        override suspend fun countOf(fingerprint: String, kind: Int, exceptDetail: String, sinceMs: Long) = 0
    }
}
