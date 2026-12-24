package com.homecam.core.crypto

import com.google.protobuf.ByteString
import com.google.protobuf.CodedInputStream
import com.google.protobuf.InvalidProtocolBufferException
import com.google.protobuf.WireFormat
import com.homecam.proto.AlertPayload

/** A camera this phone has paired with, and whether an alert it signed has ever arrived here. */
class PinnedCamera(val key: IdentityKey, val signs: Boolean)

sealed interface AlertVerdict {
    class Shown(val payload: AlertPayload, val signed: Boolean) : AlertVerdict
    class Refused(val reason: Reason) : AlertVerdict

    enum class Reason(val wire: String) {
        UNREADABLE("unreadable"),
        UNKNOWN_CAMERA("unknown_camera"),
        UNSIGNED("unsigned"),
        BAD_SIGNATURE("bad_signature"),
    }
}

/**
 * The camera's proof that it wrote an alert (`docs/DECISIONS.md` D22). Sealing says who may read
 * an alert; it needs only the viewer's public key, so it says nothing about who wrote it.
 *
 * The signature covers the payload's bytes as sent rather than its fields, so a viewer checks an
 * alert from a newer camera without knowing every field in it.
 */
object AlertSignature {

    private val DOMAIN = "homecam-alert-signature-v1".toByteArray()

    fun sign(payload: AlertPayload, camera: IdentitySigner, recipientSpki: ByteArray): AlertPayload {
        val bare = payload.toBuilder().clearSignature().clearPadding().build()
        val signature = camera.sign(covered(recipientSpki, bare.toByteArray()))
        return bare.toBuilder().setSignature(ByteString.copyFrom(signature)).build()
    }

    /** Splits an opened alert at its signature. Only what precedes the signature is ever parsed. */
    fun read(opened: ByteArray): ReadAlert = try {
        val (signedBytes, signature) = split(opened)
        ReadAlert(AlertPayload.parseFrom(signedBytes), signedBytes, signature)
    } catch (e: InvalidProtocolBufferException) {
        ReadAlert(null, opened, null)
    }

    private fun split(opened: ByteArray): Pair<ByteArray, ByteArray?> {
        val input = CodedInputStream.newInstance(opened)
        while (true) {
            val start = input.totalBytesRead
            val tag = input.readTag()
            if (tag == 0) return opened to null
            if (tag == SIGNATURE_TAG) return opened.copyOf(start) to input.readByteArray()
            input.skipField(tag)
        }
    }

    /** Bound to the recipient, so one viewer cannot reseal its alert to another. */
    internal fun covered(recipientSpki: ByteArray, signedBytes: ByteArray): ByteArray =
        Canonical.encode(DOMAIN, recipientSpki, signedBytes)

    private const val LENGTH_DELIMITED = WireFormat.WIRETYPE_LENGTH_DELIMITED
    private const val SIGNATURE_TAG = (AlertPayload.SIGNATURE_FIELD_NUMBER shl 3) or LENGTH_DELIMITED
}

class ReadAlert internal constructor(
    private val payload: AlertPayload?,
    private val signedBytes: ByteArray,
    private val signature: ByteArray?,
) {
    /** The camera the alert says it is from, for looking up what to [judge] it against. */
    val claimedCamera: String get() = payload?.cameraFingerprint.orEmpty()

    /** [camera] is the paired camera [claimedCamera] names, or null when there is none. */
    fun judge(recipientSpki: ByteArray, camera: PinnedCamera?): AlertVerdict = when {
        payload == null -> refused(AlertVerdict.Reason.UNREADABLE)
        camera == null -> refused(AlertVerdict.Reason.UNKNOWN_CAMERA)
        signature != null ->
            if (camera.key.verify(AlertSignature.covered(recipientSpki, signedBytes), signature)) {
                AlertVerdict.Shown(payload, signed = true)
            } else {
                refused(AlertVerdict.Reason.BAD_SIGNATURE)
            }
        // A camera whose build predates signing must still be heard.
        camera.signs -> refused(AlertVerdict.Reason.UNSIGNED)
        else -> AlertVerdict.Shown(payload, signed = false)
    }

    private fun refused(reason: AlertVerdict.Reason) = AlertVerdict.Refused(reason)
}
