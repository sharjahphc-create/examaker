package com.example.core.network

import com.example.core.model.ExamServerEndpoint

sealed interface CertificatePinResult {
    /**
     * Stub verification passed for Milestone 1.
     * Real TLS X.509 SPKI pinning over HTTPS/WSS will replace this in Milestone 2.
     */
    data class StubVerified(val note: String) : CertificatePinResult

    data class Mismatch(
        val expectedFingerprint: String,
        val actualFingerprint: String,
    ) : CertificatePinResult
}

/**
 * Defines the contract for verifying the exam server's TLS certificate SPKI SHA-256 fingerprint
 * (64 lowercase hex characters, compared case-insensitively per DECISIONS.md Q2).
 *
 * TODO(Milestone 2): Implement real TLS X509TrustManager / OkHttp CertificatePinner verification
 * over the HTTPS/WSS local network connection.
 */
interface CertificatePinVerifier {
    fun verifyFingerprint(
        endpoint: ExamServerEndpoint,
        presentedFingerprint: String,
    ): CertificatePinResult
}

/**
 * Milestone 1 stub implementation.
 * Compares the 64-hex SPKI fingerprint embedded in the QR payload (when present) against the
 * fingerprint presented by the server interface so mismatch warnings and UI flows can be tested.
 *
 * TODO(Milestone 2): Replace with real X.509 SPKI certificate pinning on TLS handshake.
 */
class TodoStubCertificatePinVerifier : CertificatePinVerifier {
    override fun verifyFingerprint(
        endpoint: ExamServerEndpoint,
        presentedFingerprint: String,
    ): CertificatePinResult {
        val expected = endpoint.certFingerprint?.trim()?.lowercase()
        val actual = presentedFingerprint.trim().lowercase()

        if (!expected.isNullOrBlank() && expected != actual) {
            return CertificatePinResult.Mismatch(
                expectedFingerprint = expected,
                actualFingerprint = actual,
            )
        }

        return CertificatePinResult.StubVerified(
            note = "TODO: Stub SPKI check only; real TLS pinning deferred to Milestone 2."
        )
    }
}
