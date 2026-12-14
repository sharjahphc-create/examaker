package com.example.core.network

import com.example.core.model.ExamServerEndpoint
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLPeerUnverifiedException
import javax.net.ssl.SSLSession
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

sealed interface CertificatePinResult {
    data class StubVerified(val note: String) : CertificatePinResult

    data class Verified(val spkiFingerprintHex: String) : CertificatePinResult

    data class Mismatch(
        val expectedFingerprint: String,
        val actualFingerprint: String,
    ) : CertificatePinResult
}

class CertificatePinMismatchException(
    val expectedFingerprint: String,
    val actualFingerprint: String,
) : SSLPeerUnverifiedException(
    "Server SPKI fingerprint mismatch (expected $expectedFingerprint, got $actualFingerprint)"
)

fun Throwable.isTlsCertificateError(): Boolean {
    val visited = HashSet<Throwable>()
    val queue = ArrayDeque<Throwable>()
    queue.add(this)
    while (queue.isNotEmpty() && visited.size < 24) {
        val current = queue.removeFirst()
        if (!visited.add(current)) continue
        if (current is CertificatePinMismatchException ||
            current is CertificateException ||
            current is SSLPeerUnverifiedException
        ) {
            return true
        }
        current.cause?.let { queue.add(it) }
        current.suppressed.forEach { queue.add(it) }
    }
    return false
}

/**
 * Verifies the exam server's TLS certificate SPKI SHA-256 fingerprint
 * (64 lowercase hex characters, compared case-insensitively per DECISIONS.md Q2).
 */
interface CertificatePinVerifier {
    fun verifyFingerprint(
        endpoint: ExamServerEndpoint,
        presentedFingerprint: String,
    ): CertificatePinResult
}

/**
 * Real X.509 SPKI SHA-256 pin verifier and TLS socket factory builder for OkHttp HTTPS/WSS.
 */
class SpkiCertificatePinVerifier : CertificatePinVerifier {
    override fun verifyFingerprint(
        endpoint: ExamServerEndpoint,
        presentedFingerprint: String,
    ): CertificatePinResult {
        val actual = normalizeHex(presentedFingerprint)
        val expected = endpoint.certFingerprint?.let(::normalizeHex)
        if (!expected.isNullOrBlank() && expected != actual) {
            return CertificatePinResult.Mismatch(
                expectedFingerprint = expected,
                actualFingerprint = actual,
            )
        }
        return CertificatePinResult.Verified(spkiFingerprintHex = actual)
    }

    data class PinnedTlsConfig(
        val sslSocketFactory: SSLSocketFactory,
        val trustManager: X509TrustManager,
        val hostnameVerifier: HostnameVerifier,
    )

    fun buildTlsConfig(
        endpoint: ExamServerEndpoint,
        onPresentedFingerprint: (String) -> Unit = {},
    ): PinnedTlsConfig {
        val expectedPin = endpoint.certFingerprint?.let(::normalizeHex)

        val trustManager = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) = Unit

            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {
                val leaf = chain?.firstOrNull()
                    ?: throw CertificateException("Exam server presented an empty certificate chain.")

                leaf.checkValidity()

                val actualSpkiHex = computeSpkiSha256Hex(leaf)
                onPresentedFingerprint(actualSpkiHex)

                if (!expectedPin.isNullOrBlank() && expectedPin != actualSpkiHex) {
                    throw CertificatePinMismatchException(
                        expectedFingerprint = expectedPin,
                        actualFingerprint = actualSpkiHex,
                    )
                }
            }

            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }

        val sslContext = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf(trustManager), SecureRandom())
        }

        val hostnameVerifier = HostnameVerifier { hostname, session ->
            verifyHostOrPinnedCert(
                hostname = hostname,
                endpoint = endpoint,
                expectedPin = expectedPin,
                session = session,
            )
        }

        return PinnedTlsConfig(
            sslSocketFactory = sslContext.socketFactory,
            trustManager = trustManager,
            hostnameVerifier = hostnameVerifier,
        )
    }

    private fun verifyHostOrPinnedCert(
        hostname: String,
        endpoint: ExamServerEndpoint,
        expectedPin: String?,
        session: SSLSession,
    ): Boolean {
        if (HttpsURLConnection.getDefaultHostnameVerifier().verify(hostname, session)) {
            return true
        }
        // Classroom LAN servers frequently serve self-signed certs on raw LAN IPs; when the exact
        // certificate SPKI has been checked (or is being captured for Q3 verification-code confirmation),
        // bind to the target endpoint host.
        if (!hostname.equals(endpoint.host, ignoreCase = true)) {
            return false
        }
        val leaf = runCatching {
            session.peerCertificates.firstOrNull() as? X509Certificate
        }.getOrNull() ?: return false
        val actualSpki = computeSpkiSha256Hex(leaf)
        return expectedPin == null || expectedPin == actualSpki
    }

    companion object {
        fun normalizeHex(raw: String): String =
            raw.trim().removePrefix("SHA256:").removePrefix("sha256:").lowercase()

        fun computeSpkiSha256Hex(cert: X509Certificate): String {
            val spkiBytes = cert.publicKey.encoded
                ?: throw CertificateException("Server certificate is missing encoded SPKI public key.")
            val digest = MessageDigest.getInstance("SHA-256").digest(spkiBytes)
            return digest.joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * Simulator stub implementation retained strictly for in-app FakeExamServer testing.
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
            note = "FakeExamServer simulator stub SPKI check."
        )
    }
}
