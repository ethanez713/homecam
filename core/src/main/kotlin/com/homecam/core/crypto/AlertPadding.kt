package com.homecam.core.crypto

import com.google.protobuf.ByteString
import com.google.protobuf.CodedOutputStream
import com.homecam.proto.AlertPayload

/**
 * The push provider sees the size of every sealed body. Padding the plaintext to one of a
 * few sizes means the size says "small, medium or large", not "this alert has a thumbnail
 * of 1,873 bytes".
 */
object AlertPadding {
    /** The largest is the most plaintext whose sealed, Base64'd body stays under [AlertLimits.MAX_SEALED_BODY_BYTES]. */
    private val BUCKETS = listOf(512, 1024, 2048, 2944)

    /** A payload padded to the smallest bucket that holds it, or unchanged when none does. */
    fun pad(payload: AlertPayload): AlertPayload {
        val bare = payload.toBuilder().clearPadding().build()
        return BUCKETS.firstNotNullOfOrNull { padTo(bare, it) } ?: bare
    }

    /**
     * Null when [bare] is too big for [target], or when no padding length reaches it exactly:
     * an empty field is not written at all, and the length prefix grows from one byte to two
     * at 128, so a few totals do not exist.
     */
    private fun padTo(bare: AlertPayload, target: Int): AlertPayload? {
        val room = target - bare.serializedSize - TAG_BYTES
        val fill = (1..MAX_LENGTH_PREFIX_BYTES)
            .map { prefix -> room - prefix }
            .firstOrNull { it > 0 && it + CodedOutputStream.computeUInt32SizeNoTag(it) == room }
            ?: return null
        return bare.toBuilder().setPadding(ByteString.copyFrom(ByteArray(fill))).build()
    }

    private const val TAG_BYTES = 1
    private const val MAX_LENGTH_PREFIX_BYTES = 2
}
