package com.homecam.core.crypto

import com.homecam.proto.AlertPayload
import java.util.Base64

/** The message body the camera posts: signed, padded, sealed to one viewer and Base64'd. */
object AlertBody {

    /**
     * Drops the thumbnail when the whole payload is over the push provider's limit. Null when
     * nothing could be signed and sealed: the caller sends a content-free ping, because a viewer
     * that has seen this camera sign refuses an unsigned alert.
     */
    fun seal(payload: AlertPayload, camera: IdentitySigner, recipientSpki: ByteArray): ByteArray? =
        sequenceOf(payload, payload.toBuilder().clearThumbnailJpeg().build())
            .mapNotNull { runCatching { sealWhole(it, camera, recipientSpki) }.getOrNull() }
            .firstOrNull { it.size <= AlertLimits.MAX_SEALED_BODY_BYTES }

    private fun sealWhole(payload: AlertPayload, camera: IdentitySigner, recipientSpki: ByteArray): ByteArray {
        val signed = AlertPadding.pad(AlertSignature.sign(payload, camera, recipientSpki))
        return Base64.getEncoder().encode(AlertCrypto.seal(recipientSpki, signed.toByteArray()))
    }
}
