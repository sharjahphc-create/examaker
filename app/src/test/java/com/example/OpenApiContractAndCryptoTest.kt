package com.example

import com.example.core.model.AnswerPayload
import com.example.core.model.CanonicalAnswerHash
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.QuestionType
import com.example.core.model.ReceiptVerificationStatus
import com.example.core.model.SubmissionReceipt
import com.example.core.network.CertificatePinResult
import com.example.core.network.SpkiCertificatePinVerifier
import com.example.core.network.VerificationCodeGenerator
import com.example.core.security.Ed25519Verifier
import com.example.core.security.ReceiptSignatureVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Verifies exact OpenAPI `0.1.0-draft` known-answer test vectors (`x-test-vectors`),
 * canonical wire serialization, Ed25519 receipt signature verification, and SPKI pinning.
 */
class OpenApiContractAndCryptoTest {

    @Test
    fun `openapi x-test-vectors verificationCode matches CZPR-PZS3`() {
        val code = VerificationCodeGenerator.compute(
            joinCode = "K7M2QX",
            spkiFingerprintHex = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
        )
        assertEquals("CZPR-PZS3", code)
    }

    @Test
    fun `openapi x-test-vectors answersHash matches bd67a9 and omits cleared answers`() {
        assertEquals(
            """{"selected":"b","type":"SINGLE_CHOICE"}""",
            CanonicalAnswerHash.toCanonicalWireJson(
                QuestionType.SINGLE_CHOICE,
                AnswerPayload(selectedOptionId = "b"),
            ),
        )
        assertEquals(
            """{"text":"Cairo","type":"SHORT_ANSWER"}""",
            CanonicalAnswerHash.toCanonicalWireJson(
                QuestionType.SHORT_ANSWER,
                AnswerPayload(textAnswer = "Cairo"),
            ),
        )
        assertEquals(
            """{"selected":["a","c"],"type":"MULTIPLE_SELECT"}""",
            CanonicalAnswerHash.toCanonicalWireJson(
                QuestionType.MULTIPLE_SELECT,
                AnswerPayload(selectedOptionIds = listOf("a", "c")),
            ),
        )
        assertEquals(
            """{"type":"TRUE_FALSE","value":true}""",
            CanonicalAnswerHash.toCanonicalWireJson(
                QuestionType.TRUE_FALSE,
                AnswerPayload(booleanAnswer = true),
            ),
        )
        assertEquals(
            """{"cleared":true,"type":"SHORT_ANSWER"}""",
            CanonicalAnswerHash.toCanonicalWireJson(
                QuestionType.SHORT_ANSWER,
                AnswerPayload(isCleared = true),
            ),
        )

        val hash = CanonicalAnswerHash.computeAnswersSha256Hex(
            linkedMapOf(
                "q2" to (QuestionType.SHORT_ANSWER to AnswerPayload(textAnswer = "Cairo")),
                "q3_cleared" to (QuestionType.TRUE_FALSE to AnswerPayload(isCleared = true)),
                "q1" to (QuestionType.SINGLE_CHOICE to AnswerPayload(selectedOptionId = "b")),
            )
        )
        assertEquals(
            "bd67a918c3bcea577b42da08ea5c096d51d7f1394aec5fc04589b0a7e0be3b49",
            hash,
        )
    }

    @Test
    fun `openapi x-test-vectors Ed25519 receipt signature verifies and rejects tampering`() {
        val publicKey = "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg"
        val receipt = SubmissionReceipt(
            receiptId = "rcpt_0001",
            submissionId = "sub_0001",
            examId = "exam_math_q1",
            sessionId = "ses_0001",
            studentId = "S1001",
            studentName = "Sara Ahmed",
            examTitle = "Math Quiz 1",
            submittedAtServerMs = 1765526400000L,
            answeredCount = 2,
            totalQuestions = 2,
            answersSha256Hex = "bd67a918c3bcea577b42da08ea5c096d51d7f1394aec5fc04589b0a7e0be3b49",
            signature = "6o1CMjAOnnFCP6x4oge7wU35qjwh-iOrDFdlpPiZkrEjMBEJAVF9IQlTKn2QPQBdmG2ghvRvHImihmVC8zFfDA",
            verificationShortCode = "CZPR-PZS3",
            serverFinalized = false,
            verificationStatus = ReceiptVerificationStatus.VERIFIED_ED25519,
        )

        assertTrue(ReceiptSignatureVerifier.verifyReceipt(receipt, publicKey))

        // Tamper timestamp
        assertFalse(
            ReceiptSignatureVerifier.verifyReceipt(
                receipt.copy(submittedAtServerMs = 1765526400001L),
                publicKey,
            )
        )
        // Tamper answers hash
        assertFalse(
            ReceiptSignatureVerifier.verifyReceipt(
                receipt.copy(answersSha256Hex = "0".repeat(64)),
                publicKey,
            )
        )
        // Tamper signature byte
        assertFalse(
            ReceiptSignatureVerifier.verifyReceipt(
                receipt.copy(signature = "7o1CMjAOnnFCP6x4oge7wU35qjwh-iOrDFdlpPiZkrEjMBEJAVF9IQlTKn2QPQBdmG2ghvRvHImihmVC8zFfDA"),
                publicKey,
            )
        )
        // Wrong public key
        assertFalse(
            Ed25519Verifier.verifyBase64Url(
                publicKeyBase64Url = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA",
                messageUtf8 = "exammaker-receipt-v1".toByteArray(),
                signatureBase64Url = receipt.signature,
            )
        )
    }

    @Test
    fun `spki certificate verifier normalizes SHA256 prefix and rejects mismatched pins`() {
        val verifier = SpkiCertificatePinVerifier()
        val expected = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90"
        val endpoint = ExamServerEndpoint(
            host = "192.168.1.20",
            port = 8443,
            joinCode = "K7M2QX",
            certFingerprint = expected,
            joinedViaQr = true,
        )

        val verified = verifier.verifyFingerprint(endpoint, "SHA256:${expected.uppercase()}")
        assertEquals(CertificatePinResult.Verified(expected), verified)

        val mismatch = verifier.verifyFingerprint(endpoint, "f".repeat(64))
        assertTrue(mismatch is CertificatePinResult.Mismatch)
    }
}
