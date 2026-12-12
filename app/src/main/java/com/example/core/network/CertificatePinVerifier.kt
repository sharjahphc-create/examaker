package com.example.core.network

import com.example.core.model.ExamServerEndpoint

sealed interface CertificatePinResult {
    /**
     * Stub verification passed for Milestone 1.
     * Real TLS X.509 pinning will replace this in a later milestone.
     */
    data class StubVerified(val note: String) : CertificatePinResult

    data class Mismatch(
        val expectedFingerprint: String,
        val actualFingerprint: String,
    ) : CertificatePinResult
}

/**
 * Defines the contract for verifying the exam server's TLS certificate fingerprint.
 *
 * TODO(Milestone 2): Implement real TLS TrustManager / OkHttp CertificatePinner verification
 * over the local network connection.
 */
interface CertificatePinVerifier {
    fun verifyFingerprint(
        endpoint: ExamServerEndpoint,
        presentedFingerprint: String,
    ): CertificatePinResult
}

/**
 * Milestone 1 stub implementation.
 * Compares the fingerprint embedded in the QR payload (when present) against the fingerprint
 * presented by the server interface so mismatch warnings and UI flows can be exercised.
 *
 * TODO(Milestone 2): Replace with real X.509 certificate pinning on TLS handshake.
 */
class TodoStubCertificatePinVerifier : CertificatePinVerifier {
    override fun verifyFingerprint(
        endpoint: ExamServerEndpoint,
        presentedFingerprint: String,
    ): CertificatePinResult {
        val expected = endpoint.certFingerprint?.trim()?.uppercase()
        val actual = presentedFingerprint.trim().uppercase()

        if (!expected.isNullOrBlank() && expected != actual) {
            return CertificatePinResult.Mismatch(
                expectedFingerprint = expected,
                actualFingerprint = actual,
            )
        }

        return CertificatePinResult.StubVerified(
            note = "TODO: Stub fingerprint check only; real TLS pinning deferred to next milestone."
        )
    }
}
