package com.homecam.core.crypto

import java.math.BigInteger
import java.security.InvalidKeyException
import java.security.KeyFactory
import java.security.PublicKey
import java.security.interfaces.ECPublicKey
import java.security.spec.ECFieldFp
import java.security.spec.ECParameterSpec
import java.security.spec.X509EncodedKeySpec

/** The one curve this protocol speaks, for identity keys (D1) and alert agreement keys alike. */
object P256 {

    const val KEY_ALGORITHM = "EC"
    const val CURVE = "secp256r1"

    /**
     * Rejects a key whose point is not on P-256 itself rather than trusting the provider to
     * notice at `doPhase`: an invalid-curve point is how ECDH leaks a private key a few bits
     * at a time. Throws [java.security.GeneralSecurityException] so every caller's existing
     * failure path applies.
     */
    fun publicKeyFrom(spki: ByteArray): PublicKey {
        val key = KeyFactory.getInstance(KEY_ALGORITHM).generatePublic(X509EncodedKeySpec(spki))
        val ec = key as? ECPublicKey ?: throw InvalidKeyException("not an EC key")
        if (!onCurve(ec.w.affineX, ec.w.affineY, ec.params)) throw InvalidKeyException("point is not on the curve")
        return key
    }

    /** True when (x, y) is a finite point on the P-256 curve [params] describes. */
    internal fun onCurve(x: BigInteger, y: BigInteger, params: ECParameterSpec): Boolean {
        val curve = params.curve
        val field = curve.field as? ECFieldFp ?: return false
        if (field.p != P || curve.a != A || curve.b != B) return false
        if (x.signum() < 0 || y.signum() < 0 || x >= P || y >= P) return false
        // BigInteger.TWO is missing below API 33, and :core has no lint to say so.
        val left = y.modPow(BigInteger.valueOf(2), P)
        val right = (x.modPow(BigInteger.valueOf(3), P) + A * x + B).mod(P)
        return left == right
    }

    private val P = BigInteger("ffffffff00000001000000000000000000000000ffffffffffffffffffffffff", 16)
    private val A = P - BigInteger.valueOf(3)
    private val B = BigInteger("5ac635d8aa3a93e7b3ebbd55769886bc651d06b0cc53b0f63bce3c3e27d2604b", 16)
}
