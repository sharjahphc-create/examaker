package com.example

import com.example.core.data.ExamRepository
import com.example.core.data.PersistedSubmissionState
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.SaveState
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.network.FakeExamServer
import com.example.core.security.PayloadCrypto
import com.example.core.time.ServerClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class SubmitTestCrypto : PayloadCrypto {
    override val isHardwareKeystoreBacked: Boolean = false
    override fun encrypt(plaintext: String): String = "ENC:$plaintext"
    override fun decrypt(ciphertext: String): String? =
        if (ciphertext.startsWith("ENC:")) ciphertext.removePrefix("ENC:") else null
}

class SubmissionStateMachineTest {

    private lateinit var dao: FakeExamDao
    private lateinit var server: FakeExamServer
    private lateinit var repo: ExamRepository
    private val endpoint = ExamServerEndpoint("192.168.1.40", 8443, "BIO-101", FakeExamServer.EXPECTED_FINGERPRINT, true)
    private lateinit var token: String

    @Before
    fun setup() = runTest {
        dao = FakeExamDao()
        server = FakeExamServer()
        server.updateConfig { it.copy(artificialDelayMs = 0L) }
        repo = ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = SubmitTestCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )

        val login = repo.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        token = login.sessionToken
        repo.confirmIdentityAndLoadExam(endpoint, login, confirmed = true)
    }

    @Test
    fun `network drop during submit transitions to submission pending and never submitted`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b"))
        server.updateConfig { it.copy(dropOnSubmit = true) }

        val result = repo.submitExam()
        assertTrue(result is SubmissionResult.PendingConnection)

        val syncSnapshot = repo.syncStatusFlow.first()
        assertEquals(SaveState.SUBMISSION_PENDING, syncSnapshot.overallSaveState)
        assertNull(repo.confirmedReceipt.value)

        // Session and idempotency key must still be persisted so retry succeeds without duplicates
        val persisted = dao.getSession()
        assertNotNull(persisted)
        assertEquals(PersistedSubmissionState.SUBMISSION_PENDING.name, persisted?.submissionState)
        val firstIdempotencyKey = persisted?.idempotencyKey
        assertNotNull(firstIdempotencyKey)

        // Restore network and retry submission
        server.updateConfig { it.copy(dropOnSubmit = false) }
        val confirmed = repo.submitExam()
        assertTrue(confirmed is SubmissionResult.Confirmed)
        assertEquals(SaveState.SUBMITTED, repo.syncStatusFlow.first().overallSaveState)
        assertNotNull(repo.confirmedReceipt.value)

        // Exam data must be wiped from local storage after confirmed submission
        assertEquals(0, dao.getAnswersSnapshot().size)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertNull(dao.getSession())
    }

    @Test
    fun `duplicate submission with same idempotency key returns identical receipt`() = runTest {
        val req = SubmissionRequest(
            examId = "exam_bio_101",
            sessionId = "sess",
            idempotencyKey = "idem-fixed-key-1",
            finalSequenceNumber = 1L,
        )
        val first = server.submitExam(token, req) as SubmissionResult.Confirmed
        val second = server.submitExam(token, req) as SubmissionResult.Confirmed
        assertEquals(first.receipt.receiptId, second.receipt.receiptId)
        assertEquals(first.receipt.signature, second.receipt.signature)
    }
}
