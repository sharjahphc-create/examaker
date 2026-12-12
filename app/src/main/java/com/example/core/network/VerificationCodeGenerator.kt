package com.example.core.network

import java.security.MessageDigest

/**
 * Computes the typed-address verification code per DECISIONS.md Q3:
 * first 40 bits of SHA-256("exammaker-verify-v1" || joinCode || fp),
 * encoded as 8 Base32 characters formatted as XXXX-XXXX.
 */
object VerificationCodeGenerator {
    private const val BASE32_ALPHABET = "ABCDEFGHIJKLMNOPQRSTUVWXYZ234567"
    private const val DOMAIN_PREFIX = "exammaker-verify-v1"

    fun compute(joinCode: String, spkiFingerprintHex: String): String {
        val normalizedFp = spkiFingerprintHex.trim().lowercase()
        val input = "$DOMAIN_PREFIX${joinCode.trim()}$normalizedFp".toByteArray(Charsets.UTF_8)
        val digest = MessageDigest.getInstance("SHA-256").digest(input)

        // First 40 bits (5 bytes) -> 8 x 5-bit Base32 characters
        val first5 = ByteArray(5) { digest[it] }
        val chars = CharArray(8)
        var bitBuffer = 0
        var bitCount = 0
        var outIdx = 0
        for (byte in first5) {
            bitBuffer = (bitBuffer shl 8) or (byte.toInt() and 0xFF)
            bitCount += 8
            while (bitCount >= 5 && outIdx < 8) {
                bitCount -= 5
                val index = (bitBuffer ushr bitCount) and 0x1F
                chars[outIdx++] = BASE32_ALPHABET[index]
            }
        }
        val raw = String(chars)
        return "${raw.substring(0, 4)}-${raw.substring(4, 8)}"
    }
}
