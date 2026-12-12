package com.example

import com.example.core.data.ExamRepository
import com.example.core.data.PersistedSubmissionState
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ReceiptVerificationStatus
import com.example.core.model.SaveState
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.network.FakeExamServer
import com.example.core.time.ServerClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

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
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )

        val login = repo.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        token = login.sessionToken
        repo.confirmIdentityAndLoadExam(endpoint, login, confirmed = true).getOrThrow()
    }

    @Test
    fun `network drop during submit transitions to pending, then confirms with unverified simulator receipt and retains only encrypted receipt`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b")).getOrThrow()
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

        val receipt = repo.confirmedReceipt.value
        assertNotNull(receipt)
        assertEquals(ReceiptVerificationStatus.UNVERIFIED_SIMULATOR, receipt?.verificationStatus)
        assertEquals(64, receipt?.answersSha256Hex?.length)
        assertTrue(receipt?.submissionId?.isNotBlank() == true)

        // Exam data must be wiped from local storage after confirmed submission (Q12)
        assertEquals(0, dao.getAnswersSnapshot().size)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertNull(dao.getSession())

        // Encrypted receipt-only retention survives for My Receipts list
        val retainedReceipts = repo.savedReceiptsFlow.first()
        assertEquals(1, retainedReceipts.size)
        assertEquals(receipt?.receiptId, retainedReceipts.first().receipt.receiptId)

        repo.markReceiptSaved(receipt!!.receiptId)
        assertTrue(repo.savedReceiptsFlow.first().first().markedSavedByStudent)

        repo.deleteSavedReceipt(receipt.receiptId)
        assertEquals(0, repo.savedReceiptsFlow.first().size)
    }

    @Test
    fun `server-ended exam finalizes submission cleanly with serverFinalized flag`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true)).getOrThrow()
        val confirmed = repo.submitExam(serverFinalized = true) as SubmissionResult.Confirmed
        assertTrue(confirmed.receipt.serverFinalized)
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

    @Test
    fun `invalid Ed25519 signature keeps submission pending and never wipes exam data`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b")).getOrThrow()

        val badSigServer = object : com.example.core.network.ExamServerApi by server {
            override suspend fun submitExam(
                sessionToken: String,
                request: SubmissionRequest,
            ): SubmissionResult = SubmissionResult.VerificationFailed(
                supportCode = "ERR-RECEIPT-SIG",
                message = "Receipt signature check failed.",
            )
        }
        val strictRepo = ExamRepository(
            dao = dao,
            serverApi = badSigServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )
        strictRepo.restoreSessionIfPresent().getOrThrow()

        val result = strictRepo.submitExam()
        assertTrue(result is SubmissionResult.VerificationFailed)
        assertEquals(SaveState.SUBMISSION_PENDING, strictRepo.syncStatusFlow.first().overallSaveState)
        assertNull(strictRepo.confirmedReceipt.value)
        assertEquals(1, dao.getAnswersSnapshot().size)
        assertNotNull(dao.getSession())
    }

    @Test
    fun `retrying a SUBMISSION_PENDING exam polls GET submission first and confirms without re-posting when server already committed`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b")).getOrThrow()
        // Drop first submit so repo enters SUBMISSION_PENDING with a saved idempotency key
        server.updateConfig { it.copy(dropOnSubmit = true) }
        val pending = repo.submitExam()
        assertTrue(pending is SubmissionResult.PendingConnection)
        val savedKey = dao.getSession()?.idempotencyKey!!
        val submitCallsBeforeRetry = server.submitExamCallCount

        // Simulate the server having actually committed that submission before the response dropped
        server.updateConfig { it.copy(dropOnSubmit = false) }
        val serverCommitted = server.submitExam(
            token,
            SubmissionRequest(
                examId = "exam_bio_101",
                sessionId = dao.getSession()!!.sessionId,
                idempotencyKey = savedKey,
                finalSequenceNumber = 1L,
            ),
        )
        assertTrue(serverCommitted is SubmissionResult.Confirmed)
        val submitCallsAfterServerCommit = server.submitExamCallCount

        // Student taps Retry submission -> repository polls GET /v1/submission first and gets Confirmed without calling POST again
        val recovered = repo.submitExam()
        assertTrue(recovered is SubmissionResult.Confirmed)
        assertEquals(1, server.pollSubmissionCallCount)
        assertEquals(submitCallsAfterServerCommit, server.submitExamCallCount)
        assertTrue(submitCallsAfterServerCommit > submitCallsBeforeRetry)
    }
}
