package com.example

import com.example.core.data.ExamRepository
import com.example.core.data.QueuedEventEntity
import com.example.core.data.QueuedEventStatus
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.JsonSerialization
import com.example.core.model.SaveState
import com.example.core.model.ServerConnectionResult
import com.example.core.model.StudentLoginResult
import com.example.core.network.FakeExamServer
import com.example.core.security.CryptoUnavailableException
import com.example.core.time.ServerClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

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
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
            jitterFactorProvider = { 0.0 },
        )

        val login = repo.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        repo.confirmIdentityAndLoadExam(endpoint, login, confirmed = true).getOrThrow()
    }

    @Test
    fun `offline answer changes persist locally first and flush in sequence order on reconnect`() = runTest {
        server.updateConfig { it.copy(isOffline = true) }

        val e1 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a")).getOrThrow()
        val e2 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b")).getOrThrow()
        val e3 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true)).getOrThrow()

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
    fun `clearing an answer emits explicit cleared event and empties server state`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "b")).getOrThrow()
        assertTrue(repo.flushQueue())
        assertEquals("b", server.getLatestAnswerForQuestion("q_1")?.selectedOptionId)

        val clearEvent = repo.clearAnswerLocally("exam_bio_101", "sess", "q_1").getOrThrow()
        assertTrue(clearEvent.payloadJson.contains("\"isCleared\":true"))
        assertTrue(repo.flushQueue())

        val latest = server.getLatestAnswerForQuestion("q_1")
        assertNotNull(latest)
        assertTrue(latest?.isCleared == true)
        assertTrue(latest?.isEmpty() == true)
    }

    @Test
    fun `duplicate retries never create duplicate server events`() = runTest {
        server.updateConfig { it.copy(simulateDuplicateAcks = true) }

        val event = repo.saveAnswerLocally("exam_bio_101", "sess", "q_2", AnswerPayload(selectedOptionIds = listOf("a", "c"))).getOrThrow()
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
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_4", AnswerPayload(textAnswer = "Bicarbonate buffer")).getOrThrow()
        repo.flushQueue()

        // Simulate process death & new repository instance reading the persisted DAO
        val restartedRepo = ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 20_000L }, wallClockMs = { 1_010_000L }),
        )
        val restored = restartedRepo.restoreSessionIfPresent().getOrThrow()
        assertNotNull(restored)
        assertEquals("Sara Ahmed", restored?.studentName)

        // Next sequence continues monotonically without collision
        val nextEvent = restartedRepo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = false)).getOrThrow()
        assertEquals(2L, nextEvent.sequenceNumber)

        server.updateConfig { it.copy(isOffline = false) }
        val resync = restartedRepo.resyncAfterReconnect()
        assertTrue(resync.isSuccess)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals("Bicarbonate buffer", server.getLatestAnswerForQuestion("q_4")?.textAnswer)
        assertEquals(false, server.getLatestAnswerForQuestion("q_3")?.booleanAnswer)
    }

    @Test
    fun `Q4 version check enforces integer compatibility bounds`() = runTest {
        val ok = repo.connectToServer(endpoint, FakeExamServer.CLIENT_API_VERSION)
        assertTrue(ok is ServerConnectionResult.Connected)

        server.updateConfig { it.copy(simulateIncompatibleVersion = true) }
        val tooOldClient = repo.connectToServer(endpoint, FakeExamServer.CLIENT_API_VERSION)
        assertTrue(tooOldClient is ServerConnectionResult.VersionIncompatible)
    }

    @Test
    fun `Q5 not me locks student id until cleared by teacher`() = runTest {
        val login = repo.login(endpoint, "S1002", "5678") as StudentLoginResult.RosterMatch
        val confirmed = repo.confirmIdentityAndLoadExam(endpoint, login, confirmed = false).getOrThrow()
        assertNull(confirmed)
        assertEquals(1, server.getNotMeAlertsCount())
        assertTrue(server.isStudentLocked("S1002"))

        val retryLogin = repo.login(endpoint, "S1002", "5678")
        assertTrue(retryLogin is StudentLoginResult.AccountLocked)
    }

    @Test
    fun `Q8 heartbeat default is 10s and backoff includes plus or minus 20 percent jitter with 30s ceiling`() = runTest {
        assertEquals(10_000L, ExamRepository.DEFAULT_HEARTBEAT_INTERVAL_MS)

        val minJitterRepo = ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = TestPayloadCrypto(),
            jitterFactorProvider = { -0.20 },
        )
        val maxJitterRepo = ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = TestPayloadCrypto(),
            jitterFactorProvider = { 0.20 },
        )

        assertEquals(800L, minJitterRepo.computeBackoffMs(1))
        assertEquals(1200L, maxJitterRepo.computeBackoffMs(1))
        assertEquals(24_000L, minJitterRepo.computeBackoffMs(10))
        assertEquals(36_000L, maxJitterRepo.computeBackoffMs(10))
    }

    @Test
    fun `keystore failure fails closed without storing unencrypted exam data`() = runTest {
        val isolatedDao = FakeExamDao()
        val failClosedRepo = ExamRepository(
            dao = isolatedDao,
            serverApi = server,
            crypto = TestPayloadCrypto(keystoreAvailable = false),
        )

        val login = failClosedRepo.login(endpoint, "S1003", "2468") as StudentLoginResult.RosterMatch
        val confirmResult = failClosedRepo.confirmIdentityAndLoadExam(endpoint, login, confirmed = true)
        assertTrue(confirmResult.exceptionOrNull() is CryptoUnavailableException)
        assertNull(isolatedDao.getSession())

        val saveResult = failClosedRepo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a"))
        assertTrue(saveResult.exceptionOrNull() is CryptoUnavailableException)
        assertTrue(isolatedDao.getAnswersSnapshot().isEmpty())
        assertTrue(isolatedDao.getUnacknowledgedEvents().isEmpty())
    }

    @Test
    fun `SEQUENCE_GAP reconciles via resyncState highestSequenceAcked without losing trailing events`() = runTest {
        val e1 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a")).getOrThrow()
        val e2 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true)).getOrThrow()

        var batchCalls = 0
        val scriptedServer = object : com.example.core.network.ExamServerApi by server {
            override suspend fun submitAnswerBatch(
                sessionToken: String,
                events: List<com.example.core.model.AnswerEvent>,
            ): Result<List<com.example.core.model.AnswerAck>> {
                batchCalls += 1
                return if (batchCalls == 1) {
                    // Simulate server having already committed seq 1 (lost ack), returning SEQUENCE_GAP on seq 2
                    Result.success(
                        events.map { ev ->
                            com.example.core.model.AnswerAck(
                                eventId = ev.eventId,
                                questionId = ev.questionId,
                                sequenceNumber = ev.sequenceNumber,
                                serverTimeMs = 1_000_000L,
                                duplicate = false,
                                status = com.example.core.model.AnswerAckStatus.SEQUENCE_GAP,
                                expectedSequence = 2L,
                            )
                        }
                    )
                } else {
                    server.submitAnswerBatch(sessionToken, events)
                }
            }

            override suspend fun resyncState(
                sessionToken: String,
                lastKnownSeq: Long,
            ): Result<com.example.core.model.ResyncResponse> {
                return Result.success(
                    com.example.core.model.ResyncResponse(
                        acknowledgedEventIds = emptySet(),
                        highestSequenceAcked = 1L,
                        heartbeat = com.example.core.model.HeartbeatResponse(
                            serverTimeMs = 1_000_100L,
                            deadlineEpochMs = 2_000_000L,
                            extensionMinutes = 0,
                            examStatus = com.example.core.model.ExamStatus.ACTIVE,
                        ),
                    )
                )
            }
        }

        val gapRepo = ExamRepository(
            dao = dao,
            serverApi = scriptedServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )
        val restored = gapRepo.restoreSessionIfPresent().getOrThrow()
        assertNotNull(restored)

        // First flush hits SEQUENCE_GAP -> resync marks seq 1 acknowledged, leaving seq 2 pending
        val firstFlush = gapRepo.flushQueue()
        assertFalse(firstFlush)
        assertEquals(listOf(e2.eventId), dao.getUnacknowledgedEvents().map { it.eventId })

        // Subsequent retry flushes seq 2 cleanly
        val secondFlush = gapRepo.flushQueue()
        assertTrue(secondFlush)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals(true, server.getLatestAnswerForQuestion("q_3")?.booleanAnswer)
        assertTrue(e1.eventId != e2.eventId)
    }

    @Test
    fun `401 session expiration sets sessionExpired flag and preserves local answers after token clear`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_4", AnswerPayload(textAnswer = "Keep my draft")).getOrThrow()

        val expiringServer = object : com.example.core.network.ExamServerApi by server {
            override suspend fun sendHeartbeat(sessionToken: String): Result<com.example.core.model.HeartbeatResponse> {
                return Result.failure(com.example.core.model.SessionExpiredException())
            }
        }
        val expiringRepo = ExamRepository(
            dao = dao,
            serverApi = expiringServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )
        expiringRepo.restoreSessionIfPresent().getOrThrow()

        val hb = expiringRepo.sendHeartbeat()
        assertTrue(hb.isFailure)
        assertTrue(expiringRepo.sessionExpired.value)

        expiringRepo.clearExpiredSessionTokenOnly()
        assertFalse(expiringRepo.sessionExpired.value)
        assertEquals("", dao.getSession()?.encryptedSessionToken)
        assertEquals(1, dao.getAnswersSnapshot().size)
        assertEquals(1, dao.getUnacknowledgedEvents().size)
    }
}
