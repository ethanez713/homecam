package com.homecam.app.data

import android.util.Log
import com.google.protobuf.ByteString
import com.homecam.core.audit.AuditChain
import com.homecam.core.crypto.Canonical
import com.homecam.core.storage.PrivateFile
import com.homecam.proto.AuditEvent
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.nio.ByteBuffer

/**
 * The append-only access log (§2.7). Every write goes through [mutex]: two concurrent
 * appends would each read the same tail hash and produce a fork, which verification
 * would then report as tampering.
 */
class AuditLog(
    private val dao: AuditDao,
    /**
     * Where the tail marker lives. A hash chain proves nothing about entries that were
     * never there — deleting the *last* row leaves a chain that verifies perfectly, and
     * the last row is exactly what somebody who just got refused would delete. So the
     * head is also written outside the database, and a log shorter than its own marker is
     * truncation rather than a short history.
     *
     * Null disables the marker, which is only right in tests that construct a log with no
     * storage of their own.
     */
    headFile: File? = null,
    private val clock: () -> Long = System::currentTimeMillis,
) {

    private val mutex = Mutex()
    private val marker = headFile?.let(::PrivateFile)

    suspend fun record(
        kind: AuditEvent.Kind,
        viewerFingerprint: String = "",
        viewerLabel: String = "",
        sourceIp: String = "",
        detail: String = "",
    ): AuditEvent = mutex.withLock {
        val tail = appendAfter()
        val linked = AuditChain.link(
            tail.chainHash,
            AuditEvent.newBuilder()
                .setSeq(tail.seq + 1)
                .setAtMs(clock())
                .setKind(kind)
                .setViewerFingerprint(viewerFingerprint)
                .setViewerLabel(viewerLabel)
                .setSourceIp(sourceIp)
                .setDetail(detail)
                .build(),
        )
        dao.insert(linked.toEntity())
        writeHead(Head(linked.seq, linked.chainHash.toByteArray()))
        linked
    }

    /**
     * The last stored row, unless the marker remembers a later or a different one. A new entry
     * then follows what the marker remembers, which leaves a break in the chain for good
     * instead of closing over the rows that are missing.
     */
    private suspend fun appendAfter(): Head {
        val stored = dao.last()?.let { Head(it.seq, it.chainHash) } ?: Head(-1, AuditChain.GENESIS)
        val remembered = readHead() ?: return stored
        return if (remembered.seq >= stored.seq) remembered else stored
    }

    fun observeRecent(limit: Int = 200): Flow<List<AuditEvent>> =
        dao.observeRecent(limit).map { rows -> rows.map { it.toProto() } }

    /** The newest [limit] entries of the given [kinds], or of any kind when none is named. */
    suspend fun between(
        sinceMs: Long,
        untilMs: Long,
        limit: Int,
        kinds: Set<Int> = emptySet(),
    ): List<AuditEvent> {
        val rows = if (kinds.isEmpty()) dao.between(sinceMs, untilMs, limit)
        else dao.between(sinceMs, untilMs, kinds.toList(), limit)
        return rows.map { it.toProto() }
    }

    /** Connections, not counting the live views opened within them. */
    suspend fun sessionsIn(fingerprint: String, sinceMs: Long): Int =
        dao.countOf(fingerprint, AuditEvent.Kind.SESSION_OPENED.number, LIVE_VIDEO, sinceMs)

    /** Reads the whole log and re-derives every hash. Surfaced in the log UI (§2.7). */
    suspend fun verify(): AuditChain.Verification {
        val (rows, head) = mutex.withLock { dao.all() to readHead() }
        if (head != null) {
            val last = rows.lastOrNull()
            if (last == null || last.seq < head.seq) {
                return AuditChain.Verification(false, (last?.seq ?: -1L) + 1)
            }
            if (last.seq == head.seq && !last.chainHash.contentEquals(head.chainHash)) {
                return AuditChain.Verification(false, last.seq)
            }
        }
        return AuditChain.verify(rows.map { it.toProto() })
    }

    private fun writeHead(head: Head) {
        runCatching { marker?.write(Canonical.long(head.seq) + head.chainHash) }
            .onFailure { Log.w(TAG, "could not write the tail marker", it) }
    }

    private fun readHead(): Head? {
        val bytes = marker?.readOrNull()?.takeIf { it.size == Long.SIZE_BYTES + HASH_BYTES } ?: return null
        return Head(ByteBuffer.wrap(bytes).long, bytes.copyOfRange(Long.SIZE_BYTES, bytes.size))
    }

    private class Head(val seq: Long, val chainHash: ByteArray)

    companion object {
        /** The detail that tells a live view being opened from the connection it was opened on. */
        const val LIVE_VIDEO = "live video"

        private const val TAG = "AuditLog"
        const val HASH_BYTES = 32
    }
}

fun AuditEvent.toEntity() = AuditEntity(
    seq = seq,
    atMs = atMs,
    kind = kindValue,
    viewerFingerprint = viewerFingerprint,
    viewerLabel = viewerLabel,
    sourceIp = sourceIp,
    detail = detail,
    prevHash = prevHash.toByteArray(),
    chainHash = chainHash.toByteArray(),
)

fun AuditEntity.toProto(): AuditEvent = AuditEvent.newBuilder()
    .setSeq(seq)
    .setAtMs(atMs)
    .setKindValue(kind)
    .setViewerFingerprint(viewerFingerprint)
    .setViewerLabel(viewerLabel)
    .setSourceIp(sourceIp)
    .setDetail(detail)
    .setPrevHash(ByteString.copyFrom(prevHash))
    .setChainHash(ByteString.copyFrom(chainHash))
    .build()
