package com.homecam.core

import com.google.protobuf.ByteString
import com.homecam.core.crypto.AlertBody
import com.homecam.core.crypto.AlertCrypto
import com.homecam.core.crypto.AlertLimits
import com.homecam.core.crypto.AlertPadding
import com.homecam.core.crypto.AlertSignature
import com.homecam.core.crypto.AlertVerdict
import com.homecam.core.crypto.IdentityKey
import com.homecam.core.crypto.IdentitySigner
import com.homecam.core.crypto.JvmIdentitySigner
import com.homecam.core.crypto.PinnedCamera
import com.homecam.proto.AlertPayload
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.ProviderException
import java.util.Base64

class AlertSignatureTest {

    private val camera = JvmIdentitySigner.generate()
    private val viewer = AlertCrypto.generateAgreementKeyPair()
    private val viewerSpki = viewer.public.encoded

    private val neverSigned = PinnedCamera(camera.identity, signs = false)
    private val signs = PinnedCamera(camera.identity, signs = true)

    private fun alert(thumbnail: Int = 0) = AlertPayload.newBuilder()
        .setAtMs(1_700_000_000_000L)
        .setCameraAlias("Front door")
        .setCameraFingerprint(camera.identity.shortFingerprint)
        .addLabels("person")
        .setUrgent(true)
        .apply { if (thumbnail > 0) setThumbnailJpeg(ByteString.copyFrom(ByteArray(thumbnail) { it.toByte() })) }
        .build()

    private fun signed(by: IdentitySigner = camera, recipient: ByteArray = viewerSpki) =
        AlertSignature.sign(alert(), by, recipient)

    private fun judge(opened: ByteArray, camera: PinnedCamera?, recipient: ByteArray = viewerSpki) =
        AlertSignature.read(opened).judge(recipient, camera)

    private fun refusal(verdict: AlertVerdict) = (verdict as AlertVerdict.Refused).reason

    @Test
    fun `an alert the camera signed is shown, whether or not it has signed before`() {
        val bytes = AlertPadding.pad(signed()).toByteArray()
        for (pinned in listOf(neverSigned, signs)) {
            val verdict = judge(bytes, pinned) as AlertVerdict.Shown
            assertTrue(verdict.signed)
            assertEquals(alert(), verdict.payload)
        }
    }

    @Test
    fun `an unsigned alert is shown until its camera has signed one`() {
        val bytes = AlertPadding.pad(alert()).toByteArray()
        val shown = judge(bytes, neverSigned) as AlertVerdict.Shown
        assertFalse(shown.signed)
        assertEquals("Front door", shown.payload.cameraAlias)
        assertEquals(AlertVerdict.Reason.UNSIGNED, refusal(judge(bytes, signs)))
    }

    @Test
    fun `an alert signed by another key is refused even from a camera that never signed`() {
        val bytes = signed(by = JvmIdentitySigner.generate()).toByteArray()
        assertEquals(AlertVerdict.Reason.BAD_SIGNATURE, refusal(judge(bytes, neverSigned)))
    }

    @Test
    fun `an alert naming a camera this phone has not paired with is refused`() {
        assertEquals(AlertVerdict.Reason.UNKNOWN_CAMERA, refusal(judge(alert().toByteArray(), null)))
        assertEquals(AlertVerdict.Reason.UNKNOWN_CAMERA, refusal(judge(signed().toByteArray(), null)))
    }

    @Test
    fun `a signature made for one viewer does not hold for another`() {
        val other = AlertCrypto.generateAgreementKeyPair().public.encoded
        assertEquals(AlertVerdict.Reason.BAD_SIGNATURE, refusal(judge(signed().toByteArray(), signs, other)))
    }

    @Test
    fun `changing what an alert says breaks its signature`() {
        val edited = signed().toBuilder().setAtMs(1_800_000_000_000L).build().toByteArray()
        assertEquals(AlertVerdict.Reason.BAD_SIGNATURE, refusal(judge(edited, signs)))
    }

    @Test
    fun `fields added after the signature are not believed`() {
        val extra = AlertPayload.newBuilder().addLabels("fire").setCameraAlias("Back door").build()
        val verdict = judge(signed().toByteArray() + extra.toByteArray(), signs) as AlertVerdict.Shown
        assertEquals(alert(), verdict.payload)
    }

    @Test
    fun `a payload that does not parse is refused rather than thrown`() {
        for (junk in listOf(byteArrayOf(-1, -1, -1), signed().toByteArray().copyOf(30), byteArrayOf(0x72, 0x7F))) {
            assertEquals(AlertVerdict.Reason.UNREADABLE, refusal(judge(junk, neverSigned)))
        }
    }

    @Test
    fun `a viewer that does not know about signatures reads the same alert`() {
        val parsed = AlertPayload.parseFrom(AlertPadding.pad(signed()).toByteArray())
        assertEquals("Front door", parsed.cameraAlias)
        assertEquals(listOf("person"), parsed.labelsList)
        assertTrue(parsed.urgent)
    }

    @Test
    fun `the signature is the last field but the padding, whatever the payload carries`() {
        val numbers = AlertPayload::class.java.fields.filter { it.name.endsWith("_FIELD_NUMBER") }.map { it.getInt(null) }
        val after = numbers.filter { it > AlertPayload.SIGNATURE_FIELD_NUMBER }
        assertEquals(listOf(AlertPayload.PADDING_FIELD_NUMBER), after)
    }

    private fun open(body: ByteArray): ByteArray =
        AlertCrypto.open(viewer.private, viewerSpki, Base64.getDecoder().decode(body))!!

    @Test
    fun `a posted body opens to a signed alert`() {
        val verdict = judge(open(AlertBody.seal(alert(), camera, viewerSpki)!!), signs) as AlertVerdict.Shown
        assertTrue(verdict.signed)
        assertEquals(alert(), verdict.payload)
    }

    @Test
    fun `a full-size thumbnail still fits beside the signature`() {
        val body = AlertBody.seal(alert(thumbnail = AlertLimits.MAX_THUMBNAIL_BYTES), camera, viewerSpki)!!
        assertTrue(body.size <= AlertLimits.MAX_SEALED_BODY_BYTES)
        val verdict = judge(open(body), signs) as AlertVerdict.Shown
        assertEquals(AlertLimits.MAX_THUMBNAIL_BYTES, verdict.payload.thumbnailJpeg.size())
    }

    @Test
    fun `a thumbnail too big to post is dropped and the rest is signed again`() {
        val body = AlertBody.seal(alert(thumbnail = 5_000), camera, viewerSpki)!!
        assertTrue(body.size <= AlertLimits.MAX_SEALED_BODY_BYTES)
        val verdict = judge(open(body), signs) as AlertVerdict.Shown
        assertTrue(verdict.signed)
        assertEquals(alert(), verdict.payload)
    }

    @Test
    fun `a body that cannot be signed or sealed is null, never an unsigned one`() {
        val broken = object : IdentitySigner {
            override val identity: IdentityKey = camera.identity
            override fun sign(data: ByteArray): ByteArray = throw ProviderException("the key store is busy")
        }
        assertNull(AlertBody.seal(alert(), broken, viewerSpki))
        assertNull(AlertBody.seal(alert(), camera, ByteArray(10)))
        assertNotNull(AlertBody.seal(alert(), camera, viewerSpki))
    }
}
