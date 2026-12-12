package com.example

import com.example.core.security.Ed25519Verifier
import java.math.BigInteger
import java.security.MessageDigest

/**
 * Test-only reference copy of the previous hand-written RFC 8032 verifier, kept strictly under
 * `src/test` for cross-checking BouncyCastle lightweight API outputs in unit tests.
 */
internal object ReferenceEd25519Verifier {

    private val P: BigInteger = BigInteger.ONE.shiftLeft(255).subtract(BigInteger.valueOf(19))
    private val L: BigInteger = BigInteger.ONE.shiftLeft(252).add(
        BigInteger("27742317777372353535851937790883648493")
    )
    private val D: BigInteger = BigInteger.valueOf(-121665)
        .multiply(BigInteger.valueOf(121666).modInverse(P))
        .mod(P)
    private val TWO: BigInteger = BigInteger.valueOf(2)
    private val SQRT_MINUS_ONE: BigInteger = TWO.modPow(
        P.subtract(BigInteger.ONE).divide(BigInteger.valueOf(4)),
        P,
    )
    private val MODP_EXP: BigInteger = P.subtract(BigInteger.valueOf(5)).divide(BigInteger.valueOf(8))

    private val BX: BigInteger = BigInteger(
        "15112221349535400772501151409588531511454012693041857206046113283949847762202"
    )
    private val BY: BigInteger = BigInteger(
        "46316835694926478169428394003475163141307993866256225615783033603165251855960"
    )

    private data class ExtPoint(
        val x: BigInteger,
        val y: BigInteger,
        val z: BigInteger,
        val t: BigInteger,
    )

    private val IDENTITY = ExtPoint(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)
    private val BASE_POINT = ExtPoint(BX, BY, BigInteger.ONE, BX.multiply(BY).mod(P))

    fun verifyBase64Url(
        publicKeyBase64Url: String,
        messageUtf8: ByteArray,
        signatureBase64Url: String,
    ): Boolean {
        val pubBytes = Ed25519Verifier.decodeBase64UrlNoPadding(publicKeyBase64Url) ?: return false
        val sigBytes = Ed25519Verifier.decodeBase64UrlNoPadding(signatureBase64Url) ?: return false
        return verifyRaw(pubBytes, messageUtf8, sigBytes)
    }

    fun verifyRaw(
        publicKey32: ByteArray,
        message: ByteArray,
        signature64: ByteArray,
    ): Boolean {
        if (publicKey32.size != 32 || signature64.size != 64) return false

        val aPoint = decodePoint(publicKey32) ?: return false
        val rBytes = signature64.copyOfRange(0, 32)
        val sBytes = signature64.copyOfRange(32, 64)

        val rPoint = decodePoint(rBytes) ?: return false
        val sScalar = decodeLittleEndian(sBytes)
        if (sScalar >= L) return false

        val hDigest = MessageDigest.getInstance("SHA-512").run {
            update(rBytes)
            update(publicKey32)
            update(message)
            digest()
        }
        val kScalar = decodeLittleEndian(hDigest).mod(L)

        val lhs = mul8(scalarMul(BASE_POINT, sScalar))
        val rhs = mul8(pointAdd(rPoint, scalarMul(aPoint, kScalar)))
        return pointEquals(lhs, rhs)
    }

    private fun decodeLittleEndian(bytes: ByteArray): BigInteger {
        val bigEndian = ByteArray(bytes.size) { idx -> bytes[bytes.size - 1 - idx] }
        return BigInteger(1, bigEndian)
    }

    private fun decodePoint(bytes: ByteArray): ExtPoint? {
        if (bytes.size != 32) return null
        val copy = bytes.copyOf()
        val xSign = (copy[31].toInt() ushr 7) and 1
        copy[31] = (copy[31].toInt() and 0x7F).toByte()
        val y = decodeLittleEndian(copy)
        if (y >= P) return null

        val y2 = y.multiply(y).mod(P)
        val u = y2.subtract(BigInteger.ONE).mod(P)
        val v = D.multiply(y2).add(BigInteger.ONE).mod(P)
        val v3 = v.pow(3).mod(P)
        val v7 = v3.multiply(v3).multiply(v).mod(P)
        val uv7 = u.multiply(v7).mod(P)

        var x = u.multiply(v3).multiply(uv7.modPow(MODP_EXP, P)).mod(P)
        val vx2 = v.multiply(x).multiply(x).mod(P)
        if (vx2 != u) {
            if (vx2 == P.subtract(u).mod(P)) {
                x = x.multiply(SQRT_MINUS_ONE).mod(P)
            } else {
                return null
            }
        }

        if (x == BigInteger.ZERO && xSign == 1) return null
        if (x.testBit(0) != (xSign == 1)) {
            x = P.subtract(x).mod(P)
        }
        return ExtPoint(x, y, BigInteger.ONE, x.multiply(y).mod(P))
    }

    private fun pointAdd(p: ExtPoint, q: ExtPoint): ExtPoint {
        val a = p.y.subtract(p.x).multiply(q.y.subtract(q.x)).mod(P)
        val b = p.y.add(p.x).multiply(q.y.add(q.x)).mod(P)
        val c = TWO.multiply(D).multiply(p.t).multiply(q.t).mod(P)
        val d = TWO.multiply(p.z).multiply(q.z).mod(P)
        val e = b.subtract(a).mod(P)
        val f = d.subtract(c).mod(P)
        val g = d.add(c).mod(P)
        val h = b.add(a).mod(P)
        return ExtPoint(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P),
        )
    }

    private fun pointDouble(p: ExtPoint): ExtPoint {
        val a = p.x.multiply(p.x).mod(P)
        val b = p.y.multiply(p.y).mod(P)
        val c = TWO.multiply(p.z.multiply(p.z)).mod(P)
        val h = a.add(b).mod(P)
        val xy = p.x.add(p.y).mod(P)
        val e = h.subtract(xy.multiply(xy)).mod(P)
        val g = a.subtract(b).mod(P)
        val f = c.add(g).mod(P)
        return ExtPoint(
            x = e.multiply(f).mod(P),
            y = g.multiply(h).mod(P),
            z = f.multiply(g).mod(P),
            t = e.multiply(h).mod(P),
        )
    }

    private fun mul8(p: ExtPoint): ExtPoint = pointDouble(pointDouble(pointDouble(p)))

    private fun scalarMul(point: ExtPoint, scalar: BigInteger): ExtPoint {
        var r = IDENTITY
        var q = point
        var k = scalar
        while (k > BigInteger.ZERO) {
            if (k.testBit(0)) {
                r = pointAdd(r, q)
            }
            q = pointDouble(q)
            k = k.shiftRight(1)
        }
        return r
    }

    private fun pointEquals(p: ExtPoint, q: ExtPoint): Boolean {
        val xMatch = p.x.multiply(q.z).mod(P) == q.x.multiply(p.z).mod(P)
        val yMatch = p.y.multiply(q.z).mod(P) == q.y.multiply(p.z).mod(P)
        return xMatch && yMatch
    }
}
