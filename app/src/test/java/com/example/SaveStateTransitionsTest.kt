package com.example

import com.example.core.data.ExamRepository
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.SaveState
import com.example.core.model.StudentLoginResult
import com.example.core.network.FakeExamServer
import com.example.core.security.PayloadCrypto
import com.example.core.time.ServerClock
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class SaveStateTestCrypto : PayloadCrypto {
    override val isHardwareKeystoreBacked: Boolean = false
    override fun encrypt(plaintext: String): String = "ENC:$plaintext"
    override fun decrypt(ciphertext: String): String? =
        if (ciphertext.startsWith("ENC:")) ciphertext.removePrefix("ENC:") else null
}

class SaveStateTransitionsTest {

    private lateinit var dao: FakeExamDao
    private lateinit var server: FakeExamServer
    private lateinit var repo: ExamRepository
    private val endpoint = ExamServerEndpoint("192.168.1.40", 8443, "BIO-101", FakeExamServer.EXPECTED_FINGERPRINT, true)

    @Before
    fun setup() = runTest {
        dao = FakeExamDao()
        server = FakeExamServer()
        server.updateConfig { it.copy(artificialDelayMs = 0L) }
        repo = ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = SaveStateTestCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )

        val login = repo.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        repo.confirmIdentityAndLoadExam(endpoint, login, confirmed = true)
    }

    @Test
    fun `save state transitions through saved on device, syncing, not connected, saved on server, submitting, submission pending, and submitted`() = runTest {
        // 1. Initial connected idle state
        assertEquals(SaveState.SAVED_ON_SERVER, repo.syncStatusFlow.first().overallSaveState)

        // 2. Save locally first -> SAVED_ON_DEVICE
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b"))
        assertEquals(SaveState.SAVED_ON_DEVICE, repo.syncStatusFlow.first().overallSaveState)

        // 3. Offline flush -> NOT_CONNECTED
        server.updateConfig { it.copy(isOffline = true) }
        repo.flushQueue()
        assertEquals(SaveState.NOT_CONNECTED, repo.syncStatusFlow.first().overallSaveState)

        // 4. Online flush with delay -> observe SYNCING then SAVED_ON_SERVER
        server.updateConfig { it.copy(isOffline = false, artificialDelayMs = 250L) }
        val flushJob = async { repo.flushQueue() }
        delay(50L)
        assertEquals(SaveState.SYNCING, repo.syncStatusFlow.first().overallSaveState)
        assertTrue(flushJob.await())
        assertEquals(SaveState.SAVED_ON_SERVER, repo.syncStatusFlow.first().overallSaveState)

        // 5. Submit with delay + dropOnSubmit -> observe SUBMITTING then SUBMISSION_PENDING
        server.updateConfig { it.copy(dropOnSubmit = true, artificialDelayMs = 250L) }
        val pendingSubmitJob = async { repo.submitExam() }
        delay(50L)
        assertEquals(SaveState.SUBMITTING, repo.syncStatusFlow.first().overallSaveState)
        pendingSubmitJob.await()
        assertEquals(SaveState.SUBMISSION_PENDING, repo.syncStatusFlow.first().overallSaveState)

        // 6. Submit succeeds -> SUBMITTED
        server.updateConfig { it.copy(dropOnSubmit = false, artificialDelayMs = 0L) }
        repo.submitExam()
        assertEquals(SaveState.SUBMITTED, repo.syncStatusFlow.first().overallSaveState)
    }
}
