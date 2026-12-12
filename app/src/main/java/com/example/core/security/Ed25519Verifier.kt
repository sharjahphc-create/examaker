package com.example.core.security

import com.example.core.model.SubmissionReceipt
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import org.bouncycastle.crypto.signers.Ed25519Signer

/**
 * RFC 8032 Ed25519 signature verifier backed by BouncyCastle's lightweight crypto API
 * (`Ed25519PublicKeyParameters` + `Ed25519Signer`).
 *
 * Uses the lightweight API directly without registering a JCA Security Provider, avoiding
 * Android Conscrypt / JCA provider conflicts across API 24+.
 */
object Ed25519Verifier {

    private const val PUBLIC_KEY_LENGTH = Ed25519PublicKeyParameters.KEY_SIZE // 32 bytes
    private const val SIGNATURE_LENGTH = 64

    fun verifyBase64Url(
        publicKeyBase64Url: String,
        messageUtf8: ByteArray,
        signatureBase64Url: String,
    ): Boolean {
        val pubBytes = decodeBase64UrlNoPadding(publicKeyBase64Url) ?: return false
        val sigBytes = decodeBase64UrlNoPadding(signatureBase64Url) ?: return false
        return verifyRaw(pubBytes, messageUtf8, sigBytes)
    }

    fun verifyRaw(
        publicKey32: ByteArray,
        message: ByteArray,
        signature64: ByteArray,
    ): Boolean {
        if (publicKey32.size != PUBLIC_KEY_LENGTH || signature64.size != SIGNATURE_LENGTH) {
            return false
        }
        return try {
            val publicKeyParams = Ed25519PublicKeyParameters(publicKey32, 0)
            val signer = Ed25519Signer()
            signer.init(false, publicKeyParams)
            signer.update(message, 0, message.size)
            signer.verifySignature(signature64)
        } catch (_: RuntimeException) {
            false
        }
    }

    fun decodeBase64UrlNoPadding(input: String): ByteArray? {
        val clean = input.trim()
        if (clean.isEmpty()) return null
        val out = ArrayList<Byte>((clean.length * 3) / 4)
        var acc = 0
        var bits = 0
        for (ch in clean) {
            if (ch == '=') continue
            val v = when (ch) {
                in 'A'..'Z' -> ch.code - 'A'.code
                in 'a'..'z' -> ch.code - 'a'.code + 26
                in '0'..'9' -> ch.code - '0'.code + 52
                '-', '+' -> 62
                '_', '/' -> 63
                else -> return null
            }
            acc = (acc shl 6) or v
            bits += 6
            if (bits >= 8) {
                bits -= 8
                out.add(((acc ushr bits) and 0xFF).toByte())
            }
        }
        return out.toByteArray()
    }
}

/**
 * Verifies signed receipts per DECISIONS.md Q11 and api/openapi.yaml Receipt schema:
 * 7 LF-separated UTF-8 lines with no trailing newline.
 */
object ReceiptSignatureVerifier {
    fun buildCanonicalSignedString(
        receiptId: String,
        examId: String,
        studentId: String,
        submissionId: String,
        serverTimestampMs: Long,
        answersSha256Hex: String,
    ): String = listOf(
        "exammaker-receipt-v1",
        receiptId,
        examId,
        studentId,
        submissionId,
        serverTimestampMs.toString(),
        answersSha256Hex,
    ).joinToString("\n")

    fun verifyReceipt(
        receipt: SubmissionReceipt,
        publicKeyBase64Url: String,
    ): Boolean {
        val signedString = buildCanonicalSignedString(
            receiptId = receipt.receiptId,
            examId = receipt.examId,
            studentId = receipt.studentId,
            submissionId = receipt.submissionId,
            serverTimestampMs = receipt.submittedAtServerMs,
            answersSha256Hex = receipt.answersSha256Hex,
        )
        return Ed25519Verifier.verifyBase64Url(
            publicKeyBase64Url = publicKeyBase64Url,
            messageUtf8 = signedString.toByteArray(Charsets.UTF_8),
            signatureBase64Url = receipt.signature,
        )
    }
}
