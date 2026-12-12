package com.example

import com.example.core.model.AnswerPayload
import com.example.core.model.CanonicalAnswerHash
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.QuestionType
import com.example.core.model.ReceiptVerificationStatus
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionResult
import com.example.core.network.CertificatePinResult
import com.example.core.network.HttpExamServerApi
import com.example.core.network.SpkiCertificatePinVerifier
import com.example.core.network.VerificationCodeGenerator
import com.example.core.security.Ed25519Verifier
import com.example.core.security.ReceiptSignatureVerifier
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.Security

/**
 * Verifies exact OpenAPI `0.2.0-draft` (`api/openapi.yaml`) known-answer test vectors
 * (`x-test-vectors`), canonical wire serialization, RFC 8032 Section 7.1 Ed25519 vectors
 * using BouncyCastle's lightweight API (without JCA provider registration), malformed-input
 * resilience, and SPKI certificate pinning.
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

        val providersBefore = Security.getProviders().map { "${it.name}:${it}:${it.javaClass.name}" }
        assertTrue(ReceiptSignatureVerifier.verifyReceipt(receipt, publicKey))
        // Cross-check against test-only reference implementation
        val canonical = ReceiptSignatureVerifier.buildCanonicalSignedString(
            receiptId = receipt.receiptId,
            examId = receipt.examId,
            studentId = receipt.studentId,
            submissionId = receipt.submissionId,
            serverTimestampMs = receipt.submittedAtServerMs,
            answersSha256Hex = receipt.answersSha256Hex,
        )
        assertTrue(
            ReferenceEd25519Verifier.verifyBase64Url(
                publicKeyBase64Url = publicKey,
                messageUtf8 = canonical.toByteArray(Charsets.UTF_8),
                signatureBase64Url = receipt.signature,
            )
        )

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
        // Lightweight API must never register or modify any global JCA provider
        // (Compare before/after rather than asserting global absence because Robolectric's
        // Android runtime registers its own BC provider when sharing a Gradle test worker JVM.)
        val providersAfter = Security.getProviders().map { "${it.name}:${it}:${it.javaClass.name}" }
        assertEquals(
            "Ed25519Verifier must not register or modify JCA Security providers",
            providersBefore,
            providersAfter,
        )
    }

    @Test
    fun `RFC 8032 Section 7_1 Ed25519 test vectors pass and tampered inputs fail`() {
        data class RfcVector(
            val name: String,
            val publicKeyHex: String,
            val messageHex: String,
            val signatureHex: String,
        )

        val vectors = listOf(
            RfcVector(
                name = "TEST 1 (empty message)",
                publicKeyHex = "d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a",
                messageHex = "",
                signatureHex = "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                    "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b",
            ),
            RfcVector(
                name = "TEST 2 (1-byte message 0x72)",
                publicKeyHex = "3d4017c3e843895a92b70aa74d1b7ebc9c982ccf2ec4968cc0cd55f12af4660c",
                messageHex = "72",
                signatureHex = "92a009a9f0d4cab8720e820b5f642540a2b27b5416503f8fb3762223ebdb69da" +
                    "085ac1e43e15996e458f3613d0f11d8c387b2eaeb4302aeeb00d291612bb0c00",
            ),
            RfcVector(
                name = "TEST 3 (2-byte message 0xaf82)",
                publicKeyHex = "fc51cd8e6218a1a38da47ed00230f0580816ed13ba3303ac5deb911548908025",
                messageHex = "af82",
                signatureHex = "6291d657deec24024827e69c3abe01a30ce548a284743a445e3680d7db5ac3ac" +
                    "18ff9b538d16f290ae67f760984dc6594a7c15e9716ed28dc027beceea1ec40a",
            ),
            RfcVector(
                name = "TEST SHA(abc) (64-byte message)",
                publicKeyHex = "ec172b93ad5e563bf4932c70e1245034c35467ef2efd4d64ebf819683467e2bf",
                messageHex = "ddaf35a193617abacc417349ae20413112e6fa4e89a97ea20a9eeee64b55d39a" +
                    "2192992a274fc1a836ba3c23a3feebbd454d4423643ce80e2a9ac94fa54ca49f",
                signatureHex = "dc2a4459e7369633a52b1bf277839a00201009a3efbf3ecb69bea2186c26b589" +
                    "09351fc9ac90b3ecfdfbc7c66431e0303dca179c138ac17ad9bef1177331a704",
            ),
        )

        for (v in vectors) {
            val pk = hexToBytes(v.publicKeyHex)
            val msg = hexToBytes(v.messageHex)
            val sig = hexToBytes(v.signatureHex)

            assertTrue("Expected BouncyCastle verification to pass for ${v.name}", Ed25519Verifier.verifyRaw(pk, msg, sig))
            assertTrue("Expected reference verifier to agree for ${v.name}", ReferenceEd25519Verifier.verifyRaw(pk, msg, sig))

            // Tampered signature must fail
            val badSig = sig.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            assertFalse("Tampered signature must fail for ${v.name}", Ed25519Verifier.verifyRaw(pk, msg, badSig))

            // Tampered message must fail
            val badMsg = if (msg.isEmpty()) byteArrayOf(0x00) else msg.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            assertFalse("Tampered message must fail for ${v.name}", Ed25519Verifier.verifyRaw(pk, badMsg, sig))

            // Tampered public key must fail
            val badPk = pk.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
            assertFalse("Tampered key must fail for ${v.name}", Ed25519Verifier.verifyRaw(badPk, msg, sig))
        }
    }

    @Test
    fun `Ed25519 verifier rejects wrong-length and malformed inputs without crashing`() {
        val validPk = hexToBytes("d75a980182b10ab7d54bfed3c964073a0ee172f3daa62325af021a68f707511a")
        val validSig = hexToBytes(
            "e5564300c360ac729086e2cc806e828a84877f1eb8e5d974d873e06522490155" +
                "5fb8821590a33bacc61e39701cf9b46bd25bf5f0595bbe24655141438e7a100b"
        )

        // Wrong key lengths
        for (len in listOf(0, 1, 16, 31, 33, 64)) {
            assertFalse(Ed25519Verifier.verifyRaw(ByteArray(len), ByteArray(0), validSig))
        }
        // Wrong signature lengths
        for (len in listOf(0, 1, 32, 63, 65, 128)) {
            assertFalse(Ed25519Verifier.verifyRaw(validPk, ByteArray(0), ByteArray(len)))
        }
        // Malformed / empty base64url strings
        assertFalse(Ed25519Verifier.verifyBase64Url("", "msg".toByteArray(), "abc"))
        assertFalse(Ed25519Verifier.verifyBase64Url("not!valid@base64", "msg".toByteArray(), "abc"))
        assertFalse(Ed25519Verifier.verifyBase64Url("A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg", "msg".toByteArray(), "!!!"))
        assertFalse(Ed25519Verifier.verifyBase64Url("short", "msg".toByteArray(), "short"))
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

    @Test
    fun `HttpExamServerApi verifies receipt when server omits default receiptVersion and signatureAlgorithm`() {
        val publicKey = "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg"
        val endpoint = ExamServerEndpoint(
            host = "192.168.1.20",
            port = 8443,
            joinCode = "K7M2QX",
            certFingerprint = "a1b2c3d4e5f60718293a4b5c6d7e8f90a1b2c3d4e5f60718293a4b5c6d7e8f90",
            joinedViaQr = true,
            receiptPublicKeyBase64Url = publicKey,
        )
        // Examaker-Server encodes with encodeDefaults=false, omitting receiptVersion and signatureAlgorithm
        val wireJsonMissingDefaults = """
            {
              "state": "SUBMITTED",
              "receipt": {
                "receiptId": "rcpt_0001",
                "examId": "exam_math_q1",
                "studentId": "S1001",
                "submissionId": "sub_0001",
                "serverTimestampMs": 1765526400000,
                "answersSha256Hex": "bd67a918c3bcea577b42da08ea5c096d51d7f1394aec5fc04589b0a7e0be3b49",
                "serverFinalized": false,
                "signature": "6o1CMjAOnnFCP6x4oge7wU35qjwh-iOrDFdlpPiZkrEjMBEJAVF9IQlTKn2QPQBdmG2ghvRvHImihmVC8zFfDA"
              }
            }
        """.trimIndent()

        val result = HttpExamServerApi().mapSubmissionJson(wireJsonMissingDefaults, endpoint)
        assertTrue("Expected Confirmed but got $result", result is SubmissionResult.Confirmed)
        val confirmed = result as SubmissionResult.Confirmed
        assertEquals(ReceiptVerificationStatus.VERIFIED_ED25519, confirmed.receipt.verificationStatus)
        assertEquals("rcpt_0001", confirmed.receipt.receiptId)

        // Explicit unsupported algorithm must still fail closed with VerificationFailed
        val badAlgoJson = wireJsonMissingDefaults.replace(
            "\"serverFinalized\": false,",
            "\"serverFinalized\": false, \"signatureAlgorithm\": \"RSA\",",
        )
        val failed = HttpExamServerApi().mapSubmissionJson(badAlgoJson, endpoint)
        assertTrue(failed is SubmissionResult.VerificationFailed)
    }

    private fun hexToBytes(hex: String): ByteArray {
        if (hex.isEmpty()) return ByteArray(0)
        return ByteArray(hex.length / 2) { i ->
            hex.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }
}
