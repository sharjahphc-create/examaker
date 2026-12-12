package com.example

import com.example.core.data.ExamRepository
import com.example.core.data.QueuedEventEntity
import com.example.core.data.QueuedEventStatus
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.JsonSerialization
import com.example.core.model.SaveState
import com.example.core.model.StudentLoginResult
import com.example.core.network.FakeExamServer
import com.example.core.security.PayloadCrypto
import com.example.core.time.ServerClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

private class TestPassThroughCrypto : PayloadCrypto {
    override val isHardwareKeystoreBacked: Boolean = false
    override fun encrypt(plaintext: String): String = "ENC:$plaintext"
    override fun decrypt(ciphertext: String): String? =
        if (ciphertext.startsWith("ENC:")) ciphertext.removePrefix("ENC:") else null
}

class AnswerQueueAndSyncTest {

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
            crypto = TestPassThroughCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )

        val login = repo.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        repo.confirmIdentityAndLoadExam(endpoint, login, confirmed = true)
    }

    @Test
    fun `offline answer changes persist locally first and flush in sequence order on reconnect`() = runTest {
        server.updateConfig { it.copy(isOffline = true) }

        val e1 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a"))
        val e2 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b"))
        val e3 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true))

        assertEquals(1L, e1.sequenceNumber)
        assertEquals(2L, e2.sequenceNumber)
        assertEquals(3L, e3.sequenceNumber)

        val unackedBefore = dao.getUnacknowledgedEvents()
        assertEquals(3, unackedBefore.size)

        val flushOffline = repo.flushQueue()
        assertFalse(flushOffline)
        assertEquals(3, dao.getUnacknowledgedEvents().size)
        assertEquals(0, server.getAcceptedEventCount())

        // Reconnect and flush
        server.updateConfig { it.copy(isOffline = false) }
        val flushOnline = repo.flushQueue()
        assertTrue(flushOnline)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals(3, server.getAcceptedEventCount())

        // Server must keep latest answer by sequenceNumber ("b", not "a")
        assertEquals("b", server.getLatestAnswerForQuestion("q_1")?.selectedOptionId)
        assertEquals(true, server.getLatestAnswerForQuestion("q_3")?.booleanAnswer)

        val answersMap = repo.answersFlow.first()
        assertEquals(SaveState.SAVED_ON_SERVER, answersMap["q_1"]?.second)
        assertEquals(SaveState.SAVED_ON_SERVER, answersMap["q_3"]?.second)
    }

    @Test
    fun `duplicate retries never create duplicate server events`() = runTest {
        server.updateConfig { it.copy(simulateDuplicateAcks = true) }

        val event = repo.saveAnswerLocally("exam_bio_101", "sess", "q_2", AnswerPayload(selectedOptionIds = listOf("a", "c")))
        assertTrue(repo.flushQueue())
        assertEquals(1, server.getAcceptedEventCount())

        // Simulate retry of the exact same eventId after a lost ack before restart
        dao.insertEvent(
            QueuedEventEntity(
                eventId = event.eventId,
                examId = event.examId,
                sessionId = event.sessionId,
                questionId = event.questionId,
                encryptedPayload = "ENC:${JsonSerialization.toJson(AnswerPayload(selectedOptionIds = listOf("a", "c")))}",
                sequenceNumber = event.sequenceNumber,
                clientTimestampMs = event.clientTimestampMs,
                status = QueuedEventStatus.PENDING.name,
            )
        )
        dao.updateEventStatus(event.eventId, QueuedEventStatus.PENDING.name, 1, 100L)

        assertTrue(repo.flushQueue())
        // Accepted count on server must remain 1 (idempotent by eventId)
        assertEquals(1, server.getAcceptedEventCount())
    }

    @Test
    fun `app restart recovers session and pending events without losing answers`() = runTest {
        server.updateConfig { it.copy(isOffline = true) }
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_4", AnswerPayload(textAnswer = "Bicarbonate buffer"))
        repo.flushQueue()

        // Simulate process death & new repository instance reading the persisted DAO
        val restartedRepo = ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = TestPassThroughCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 20_000L }, wallClockMs = { 1_010_000L }),
        )
        val restored = restartedRepo.restoreSessionIfPresent()
        assertNotNull(restored)
        assertEquals("Sara Ahmed", restored?.studentName)

        // Next sequence continues monotonically without collision
        val nextEvent = restartedRepo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = false))
        assertEquals(2L, nextEvent.sequenceNumber)

        server.updateConfig { it.copy(isOffline = false) }
        val resync = restartedRepo.resyncAfterReconnect()
        assertTrue(resync.isSuccess)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals("Bicarbonate buffer", server.getLatestAnswerForQuestion("q_4")?.textAnswer)
        assertEquals(false, server.getLatestAnswerForQuestion("q_3")?.booleanAnswer)
    }
}
