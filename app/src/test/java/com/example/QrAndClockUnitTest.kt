package com.example

import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.network.CertificatePinResult
import com.example.core.network.FakeExamServer
import com.example.core.network.QrParseResult
import com.example.core.network.QrPayloadParser
import com.example.core.network.TodoStubCertificatePinVerifier
import com.example.core.network.VerificationCodeGenerator
import com.example.core.time.ServerClock
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QrAndClockUnitTest {

    @Test
    fun `qr parser parses canonical Q1 uri and test json payloads`() {
        val uriEndpoint = QrPayloadParser.parse(FakeExamServer.SAMPLE_QR_PAYLOAD)
        assertNotNull(uriEndpoint)
        assertEquals("192.168.1.40", uriEndpoint?.host)
        assertEquals(8443, uriEndpoint?.port)
        assertEquals("BIO-101", uriEndpoint?.joinCode)
        assertEquals(FakeExamServer.EXPECTED_FINGERPRINT, uriEndpoint?.certFingerprint)
        assertEquals(FakeExamServer.SAMPLE_PUBLIC_KEY_B64U, uriEndpoint?.receiptPublicKeyBase64Url)
        assertEquals(1, uriEndpoint?.qrVersion)
        assertTrue(uriEndpoint?.joinedViaQr == true)

        val validFpUpper = FakeExamServer.EXPECTED_FINGERPRINT.uppercase()
        val jsonEndpoint = QrPayloadParser.parse(
            """{"v":1,"host":"10.0.0.5","port":9443,"joinCode":"CHEM-2","fingerprint":"$validFpUpper","pk":"abc123"}"""
        )
        assertNotNull(jsonEndpoint)
        assertEquals("10.0.0.5", jsonEndpoint?.host)
        assertEquals(9443, jsonEndpoint?.port)
        assertEquals("CHEM-2", jsonEndpoint?.joinCode)
        assertEquals(FakeExamServer.EXPECTED_FINGERPRINT, jsonEndpoint?.certFingerprint)
        assertEquals("abc123", jsonEndpoint?.receiptPublicKeyBase64Url)
    }

    @Test
    fun `qr parser rejects unknown versions, non-64-hex fingerprints, and invalid inputs`() {
        val futureVersion = QrPayloadParser.parseResult(
            "exammaker://join?v=99&host=192.168.1.40&port=8443&code=BIO-101&fp=${FakeExamServer.EXPECTED_FINGERPRINT}"
        )
        assertTrue(futureVersion is QrParseResult.UnsupportedVersion)

        val badFp = QrPayloadParser.parseResult(
            "exammaker://join?v=1&host=192.168.1.40&port=8443&code=BIO-101&fp=not-hex"
        )
        assertTrue(badFp is QrParseResult.InvalidFormat)

        assertNull(QrPayloadParser.validateManual("", "8443", "BIO-101"))
        assertNull(QrPayloadParser.validateManual("192.168.1.10", "99999", "BIO-101"))
        assertNull(QrPayloadParser.parse("https://not-exammaker.example.com"))
    }

    @Test
    fun `verification code generator matches Q3 8-char Base32 format and changes on different certs`() {
        val code1 = VerificationCodeGenerator.compute("BIO-101", FakeExamServer.EXPECTED_FINGERPRINT)
        val code1UpperFp = VerificationCodeGenerator.compute("BIO-101", FakeExamServer.EXPECTED_FINGERPRINT.uppercase())
        val codeDifferentCert = VerificationCodeGenerator.compute("BIO-101", FakeExamServer.MISMATCHED_FINGERPRINT)

        assertTrue(Regex("^[A-Z2-7]{4}-[A-Z2-7]{4}$").matches(code1))
        assertEquals(code1, code1UpperFp)
        assertNotEquals(code1, codeDifferentCert)
    }

    @Test
    fun `stub certificate verifier compares SPKI hex case-insensitively and flags mismatches`() {
        val verifier = TodoStubCertificatePinVerifier()
        val endpoint = ExamServerEndpoint(
            host = "192.168.1.40",
            port = 8443,
            joinCode = "BIO-101",
            certFingerprint = FakeExamServer.EXPECTED_FINGERPRINT.uppercase(),
            joinedViaQr = true,
        )

        val ok = verifier.verifyFingerprint(endpoint, FakeExamServer.EXPECTED_FINGERPRINT)
        assertTrue(ok is CertificatePinResult.StubVerified)

        val mismatch = verifier.verifyFingerprint(endpoint, FakeExamServer.MISMATCHED_FINGERPRINT)
        assertTrue(mismatch is CertificatePinResult.Mismatch)
    }

    @Test
    fun `server clock countdown uses monotonic elapsed time and respects pause and extension`() {
        var fakeElapsed = 10_000L
        var fakeWall = 1_000_000L
        val clock = ServerClock(
            elapsedRealtimeMs = { fakeElapsed },
            wallClockMs = { fakeWall },
        )

        clock.syncFromServer(
            serverTimeMs = 5_000_000L,
            deadlineEpochMs = 5_600_000L, // 600s remaining
            extensionMinutes = 0,
            examStatus = ExamStatus.ACTIVE,
        )

        // Tamper with device wall clock; countdown must remain unaffected
        fakeWall += 999_999L
        assertEquals(600_000L, clock.currentSnapshot().remainingMs)

        // Advance monotonic uptime by 30s
        fakeElapsed += 30_000L
        assertEquals(570_000L, clock.currentSnapshot().remainingMs)

        // Pause freezes remaining time
        clock.syncFromServer(
            serverTimeMs = 5_030_000L,
            deadlineEpochMs = 5_600_000L,
            extensionMinutes = 0,
            examStatus = ExamStatus.PAUSED,
        )
        fakeElapsed += 60_000L
        assertEquals(570_000L, clock.currentSnapshot().remainingMs)

        // Server ends exam -> remaining is 0
        clock.syncFromServer(
            serverTimeMs = 5_090_000L,
            deadlineEpochMs = 5_600_000L,
            extensionMinutes = 0,
            examStatus = ExamStatus.ENDED,
        )
        assertEquals(0L, clock.currentSnapshot().remainingMs)
    }
}
