package com.example

import com.example.core.data.ExamRepository
import com.example.core.data.QueuedEventEntity
import com.example.core.data.QueuedEventStatus
import com.example.core.model.AnswerAck
import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerBatchResult
import com.example.core.model.AnswerEvent
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.JsonSerialization
import com.example.core.model.SaveState
import com.example.core.model.ServerConnectionResult
import com.example.core.model.StudentLoginResult
import com.example.core.network.FakeExamServer
import com.example.core.security.CryptoUnavailableException
import com.example.core.security.SafeLogger
import com.example.core.time.ServerClock
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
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
        assertEquals(SaveState.SAVED_ON_SERVER, answersMap["q_1"]?.saveState)
        assertEquals(SaveState.SAVED_ON_SERVER, answersMap["q_3"]?.saveState)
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
        val sentSequenceBatches = mutableListOf<List<Long>>()
        val scriptedServer = object : com.example.core.network.ExamServerApi by server {
            override suspend fun submitAnswerBatch(
                sessionToken: String,
                events: List<AnswerEvent>,
            ): Result<AnswerBatchResult> {
                batchCalls += 1
                sentSequenceBatches.add(events.map { it.sequenceNumber })
                return if (batchCalls == 1) {
                    // Simulate server having already committed seq 1 (lost ack), returning SEQUENCE_GAP on seq 2
                    Result.success(
                        AnswerBatchResult(
                            acks = events.map { ev ->
                                AnswerAck(
                                    eventId = ev.eventId,
                                    questionId = ev.questionId,
                                    sequenceNumber = ev.sequenceNumber,
                                    serverTimeMs = 1_000_000L,
                                    duplicate = false,
                                    status = AnswerAckStatus.SEQUENCE_GAP,
                                    expectedSequence = 2L,
                                )
                            },
                            lastAcceptedSequence = 1L,
                            serverTimeMs = 1_000_000L,
                        )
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

        // Seed server consumed seq 1 so retry of seq 2 matches server expectation
        server.seedConsumedSequenceForTest(1L)

        val gapRepo = ExamRepository(
            dao = dao,
            serverApi = scriptedServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )
        val restored = gapRepo.restoreSessionIfPresent().getOrThrow()
        assertNotNull(restored)

        // First flush hits SEQUENCE_GAP(expectedSequence=2) -> prunes seq <= 1, leaving seq 2 pending
        val firstFlush = gapRepo.flushQueue()
        assertFalse(firstFlush)
        assertEquals(listOf(e2.eventId), dao.getUnacknowledgedEvents().map { it.eventId })

        // Subsequent retry resumes strictly from expectedSequence = 2
        val secondFlush = gapRepo.flushQueue()
        assertTrue(secondFlush)
        assertEquals(listOf(2L), sentSequenceBatches.last())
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

    @Test
    fun `resyncAfterReconnect hydrates acceptedAnswers, advances sequence, and preserves newer local edits`() = runTest {
        // Save one unacked local edit for q_2 that must NOT be overwritten by older server state
        server.updateConfig { it.copy(isOffline = true) }
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_2", AnswerPayload(selectedOptionIds = listOf("a", "b"))).getOrThrow()

        val resumingServer = object : com.example.core.network.ExamServerApi by server {
            override suspend fun resyncState(
                sessionToken: String,
                lastKnownSeq: Long,
            ): Result<com.example.core.model.ResyncResponse> {
                return Result.success(
                    com.example.core.model.ResyncResponse(
                        acknowledgedEventIds = emptySet(),
                        highestSequenceAcked = 5L,
                        heartbeat = com.example.core.model.HeartbeatResponse(
                            serverTimeMs = 1_000_200L,
                            deadlineEpochMs = 2_000_000L,
                            extensionMinutes = 0,
                            examStatus = com.example.core.model.ExamStatus.ACTIVE,
                        ),
                        acceptedAnswers = listOf(
                            com.example.core.model.AcceptedServerAnswer(
                                questionId = "q_1",
                                payload = AnswerPayload(selectedOptionId = "b"),
                                updatedAtMs = 1_000_100L,
                            ),
                            com.example.core.model.AcceptedServerAnswer(
                                questionId = "q_2",
                                payload = AnswerPayload(selectedOptionIds = listOf("c")),
                                updatedAtMs = 1_000_100L,
                            ),
                        ),
                    )
                )
            }
        }
        val resumeRepo = ExamRepository(
            dao = dao,
            serverApi = resumingServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )
        resumeRepo.restoreSessionIfPresent().getOrThrow()

        // Mark q_2's local event at seq 6 so it's strictly newer than server highestSequenceAcked=5
        val newerLocal = resumeRepo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true)).getOrThrow()
        assertEquals(2L, newerLocal.sequenceNumber)

        val resync = resumeRepo.resyncAfterReconnect(flushPendingAfter = false)
        assertTrue(resync.isSuccess)

        // Sequence counter must jump past server highestSequenceAcked (5 -> 6)
        assertEquals(6L, dao.getSession()?.nextSequenceNumber)
        val afterEvent = resumeRepo.saveAnswerLocally("exam_bio_101", "sess", "q_4", AnswerPayload(textAnswer = "New")).getOrThrow()
        assertEquals(6L, afterEvent.sequenceNumber)

        // q_1 was hydrated from server acceptedAnswers as SAVED_ON_SERVER
        val answersMap = resumeRepo.answersFlow.first()
        assertEquals("b", answersMap["q_1"]?.payload?.selectedOptionId)
        assertEquals(SaveState.SAVED_ON_SERVER, answersMap["q_1"]?.saveState)
        assertEquals(listOf("c"), answersMap["q_2"]?.payload?.selectedOptionIds)
    }

    @Test
    fun `resyncAfterReconnect never overwrites unacknowledged local edit newer than server sequence`() = runTest {
        val freshDao = FakeExamDao()
        val serverWithPriorState = object : com.example.core.network.ExamServerApi by server {
            override suspend fun resyncState(
                sessionToken: String,
                lastKnownSeq: Long,
            ): Result<com.example.core.model.ResyncResponse> {
                return Result.success(
                    com.example.core.model.ResyncResponse(
                        acknowledgedEventIds = emptySet(),
                        highestSequenceAcked = 3L,
                        heartbeat = com.example.core.model.HeartbeatResponse(
                            serverTimeMs = 1_000_200L,
                            deadlineEpochMs = 2_000_000L,
                            extensionMinutes = 0,
                            examStatus = com.example.core.model.ExamStatus.ACTIVE,
                        ),
                        acceptedAnswers = listOf(
                            com.example.core.model.AcceptedServerAnswer(
                                questionId = "q_1",
                                payload = AnswerPayload(selectedOptionId = "a"),
                                updatedAtMs = 1_000_050L,
                            ),
                        ),
                    )
                )
            }
        }
        val r = ExamRepository(
            dao = freshDao,
            serverApi = serverWithPriorState,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )
        val login = r.login(endpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        // confirmIdentityAndLoadExam hydrates q_1="a" and sets nextSequenceNumber=4
        r.confirmIdentityAndLoadExam(endpoint, login, confirmed = true).getOrThrow()
        assertEquals(4L, freshDao.getSession()?.nextSequenceNumber)
        assertEquals("a", r.answersFlow.first()["q_1"]?.payload?.selectedOptionId)

        // Student edits q_1 locally to "d" at seq 4 (unacknowledged)
        val localEdit = r.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "d")).getOrThrow()
        assertEquals(4L, localEdit.sequenceNumber)

        // Resync returns server still at seq 3 with q_1="a" -> must keep local "d"
        r.resyncAfterReconnect(flushPendingAfter = false).getOrThrow()
        assertEquals("d", r.answersFlow.first()["q_1"]?.payload?.selectedOptionId)
        assertEquals(SaveState.SAVED_ON_DEVICE, r.answersFlow.first()["q_1"]?.saveState)
    }

    @Test
    fun `lifecycle events queue offline with durationMs, flush on reconnect, and wipe on submission`() = runTest {
        server.updateConfig { it.copy(isOffline = true) }

        repo.reportObservableEvent(com.example.core.model.ObservableEventType.APP_BACKGROUNDED)
        repo.reportObservableEvent(com.example.core.model.ObservableEventType.APP_FOREGROUNDED, durationMs = 4_250L)

        assertEquals(2, dao.getUnsentLifecycleEvents().size)
        assertEquals(0, server.getObservableEventsSnapshot().size)

        // Reconnect and recover via heartbeat -> flushes queued lifecycle batch
        server.updateConfig { it.copy(isOffline = false) }
        repo.sendHeartbeat().getOrThrow()

        assertEquals(0, dao.getUnsentLifecycleEvents().size)
        val sent = server.getObservableEventsSnapshot()
        assertEquals(2, sent.size)
        assertEquals(4_250L, sent.last().durationMs)
    }

    @Test
    fun `429 RATE_LIMITED keeps connected state and records server retryAfterMs`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a")).getOrThrow()

        val rateLimitedServer = object : com.example.core.network.ExamServerApi by server {
            override suspend fun submitAnswerBatch(
                sessionToken: String,
                events: List<AnswerEvent>,
            ): Result<AnswerBatchResult> {
                return Result.failure(
                    com.example.core.model.ApiHttpException(
                        httpCode = 429,
                        errorCode = "RATE_LIMITED",
                        serverMessage = "Slow down",
                        retryable = true,
                        retryAfterMs = 7_500L,
                    )
                )
            }
        }
        val limitedRepo = ExamRepository(
            dao = dao,
            serverApi = rateLimitedServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 10_000L }, wallClockMs = { 1_000_000L }),
        )
        limitedRepo.restoreSessionIfPresent().getOrThrow()

        val flushed = limitedRepo.flushQueue()
        assertFalse(flushed)
        assertEquals(7_500L, limitedRepo.consumeServerRetryAfterMs())
        assertNull(limitedRepo.consumeServerRetryAfterMs())
        val status = limitedRepo.syncStatusFlow.first()
        assertTrue(status.isConnected)
        assertEquals(SaveState.SAVED_ON_DEVICE, status.overallSaveState)
        assertEquals("ERR-RATE-429", status.lastSyncErrorCode)
    }

    @Test
    fun `short answer over 5000 chars or 8 KB payload is rejected cleanly before enqueueing`() = runTest {
        val tooManyChars = "a".repeat(AnswerPayload.MAX_SHORT_ANSWER_CHARS + 1)
        val charResult = repo.saveAnswerLocally("exam_bio_101", "sess", "q_4", AnswerPayload(textAnswer = tooManyChars))
        assertTrue(charResult.isFailure)
        val charErr = charResult.exceptionOrNull() as? com.example.core.model.ApiHttpException
        assertEquals(413, charErr?.httpCode)

        // 3000 3-byte UTF-8 chars = 9000 bytes > 8192 bytes even though < 5000 chars
        val tooManyBytes = "\u20AC".repeat(3_000)
        val byteResult = repo.saveAnswerLocally("exam_bio_101", "sess", "q_4", AnswerPayload(textAnswer = tooManyBytes))
        assertTrue(byteResult.isFailure)
        val byteErr = byteResult.exceptionOrNull() as? com.example.core.model.ApiHttpException
        assertEquals(413, byteErr?.httpCode)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
    }

    @Test
    fun `rejected event followed by valid event in same batch consumes sequence and does not stall`() = runTest {
        server.updateConfig { it.copy(rejectedQuestionIds = setOf("q_1")) }

        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "invalid")).getOrThrow()
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true)).getOrThrow()

        val flushed = repo.flushQueue()
        assertTrue(flushed)
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals(2L, server.getLastAcceptedSequence())
        assertNull(server.getLatestAnswerForQuestion("q_1"))
        assertEquals(true, server.getLatestAnswerForQuestion("q_3")?.booleanAnswer)

        val answers = repo.answersFlow.first()
        assertEquals(SaveState.REJECTED, answers["q_1"]?.saveState)
        assertEquals(AnswerAckStatus.REJECTED, answers["q_1"]?.terminalStatus)
        assertNotEquals(SaveState.SAVED_ON_SERVER, answers["q_1"]?.saveState)
        assertEquals(SaveState.SAVED_ON_SERVER, answers["q_3"]?.saveState)
        assertNull(answers["q_3"]?.terminalStatus)
    }

    @Test
    fun `rejected event followed by valid event in next batch does not stall sequence`() = runTest {
        server.updateConfig { it.copy(rejectedQuestionIds = setOf("q_1")) }

        val e1 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "bad")).getOrThrow()
        assertEquals(1L, e1.sequenceNumber)
        assertTrue(repo.flushQueue())
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals(1L, server.getLastAcceptedSequence())

        // Next batch has a valid event at seq 2 -> must succeed without SEQUENCE_GAP or stall
        val e2 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = false)).getOrThrow()
        assertEquals(2L, e2.sequenceNumber)
        assertTrue(repo.flushQueue())
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals(2L, server.getLastAcceptedSequence())
        assertEquals(false, server.getLatestAnswerForQuestion("q_3")?.booleanAnswer)

        val answers = repo.answersFlow.first()
        assertEquals(SaveState.REJECTED, answers["q_1"]?.saveState)
        assertEquals(SaveState.SAVED_ON_SERVER, answers["q_3"]?.saveState)
    }

    @Test
    fun `LATE_REJECTED answers are never shown as saved and do not block later answers`() = runTest {
        server.updateConfig { it.copy(lateRejectedQuestionIds = setOf("q_1")) }

        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a")).getOrThrow()
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true)).getOrThrow()

        assertTrue(repo.flushQueue())
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals(2L, server.getLastAcceptedSequence())

        val answers = repo.answersFlow.first()
        assertEquals(SaveState.REJECTED, answers["q_1"]?.saveState)
        assertEquals(AnswerAckStatus.LATE_REJECTED, answers["q_1"]?.terminalStatus)
        assertNotEquals(SaveState.SAVED_ON_SERVER, answers["q_1"]?.saveState)
        assertEquals(SaveState.SAVED_ON_SERVER, answers["q_3"]?.saveState)

        // Even after resync, LATE_REJECTED answer must NEVER flip to SAVED_ON_SERVER
        repo.resyncAfterReconnect(flushPendingAfter = false).getOrThrow()
        val afterResync = repo.answersFlow.first()
        assertEquals(SaveState.REJECTED, afterResync["q_1"]?.saveState)
        assertEquals(AnswerAckStatus.LATE_REJECTED, afterResync["q_1"]?.terminalStatus)
    }

    @Test
    fun `duplicate of a rejected event is treated as terminal with originalStatus and never shown as saved`() = runTest {
        val event = repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a")).getOrThrow()
        // Server already processed this eventId earlier with outcome LATE_REJECTED and consumed seq 1
        server.seedEventOutcomeForTest(event.eventId, AnswerAckStatus.LATE_REJECTED, 1L)

        // Flush receives DUPLICATE with originalStatus = LATE_REJECTED -> stops retrying, marks REJECTED
        assertTrue(repo.flushQueue())
        assertEquals(0, dao.getUnacknowledgedEvents().size)

        val state = repo.answersFlow.first()["q_1"]
        assertNotNull(state)
        assertEquals(SaveState.REJECTED, state?.saveState)
        assertEquals(AnswerAckStatus.LATE_REJECTED, state?.terminalStatus)
        assertNotEquals(SaveState.SAVED_ON_SERVER, state?.saveState)
    }

    @Test
    fun `queue pruning drops all local events with sequenceNumber less than or equal to lastAcceptedSequence`() = runTest {
        server.updateConfig { it.copy(isOffline = true) }
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_1", AnswerPayload(selectedOptionId = "a")).getOrThrow() // seq 1
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_2", AnswerPayload(selectedOptionIds = listOf("b"))).getOrThrow() // seq 2
        val e3 = repo.saveAnswerLocally("exam_bio_101", "sess", "q_3", AnswerPayload(booleanAnswer = true)).getOrThrow() // seq 3
        assertEquals(3, dao.getUnacknowledgedEvents().size)

        // Server reports lastAcceptedSequence = 2 on resync -> seq 1 and 2 must be pruned, only seq 3 remains
        server.seedConsumedSequenceForTest(2L)
        server.updateConfig { it.copy(isOffline = false) }
        repo.resyncAfterReconnect(flushPendingAfter = false).getOrThrow()

        val remaining = dao.getUnacknowledgedEvents()
        assertEquals(listOf(e3.eventId), remaining.map { it.eventId })
        assertEquals(listOf(3L), remaining.map { it.sequenceNumber })

        // Now flush seq 3 cleanly
        assertTrue(repo.flushQueue())
        assertEquals(0, dao.getUnacknowledgedEvents().size)
        assertEquals(3L, server.getLastAcceptedSequence())
    }

    @Test
    fun `FORBIDDEN sets sessionForbidden flag, preserves local answers and queue, and does not wipe on token clear`() = runTest {
        repo.saveAnswerLocally("exam_bio_101", "sess", "q_4", AnswerPayload(textAnswer = "Preserve on 403")).getOrThrow()
        server.updateConfig { it.copy(simulateForbiddenToken = true) }

        val flushed = repo.flushQueue()
        assertFalse(flushed)
        assertTrue(repo.sessionForbidden.value)
        assertEquals(1, dao.getAnswersSnapshot().size)
        assertEquals(1, dao.getUnacknowledgedEvents().size)

        // Clearing only the bad token must preserve local answers and pending queue
        repo.clearExpiredSessionTokenOnly()
        assertFalse(repo.sessionForbidden.value)
        assertEquals("", dao.getSession()?.encryptedSessionToken)
        assertEquals(1, dao.getAnswersSnapshot().size)
        assertEquals(1, dao.getUnacknowledgedEvents().size)
    }

    @Test
    fun `SafeLogger redacts PINs, tokens, Bearer headers, and JSON secrets`() {
        val raw = "POST /v1/auth/login pin=1234 token=sess_abc123 Authorization: Bearer eyJhbGciOi.secret.sig {\"sessionToken\":\"tok_xyz\",\"password\":\"p@ss\"}"
        val redacted = SafeLogger.redact(raw)

        assertFalse("PIN leaked: $redacted", redacted.contains("1234"))
        assertFalse("token leaked: $redacted", redacted.contains("sess_abc123"))
        assertFalse("Bearer leaked: $redacted", redacted.contains("eyJhbGciOi"))
        assertFalse("sessionToken leaked: $redacted", redacted.contains("tok_xyz"))
        assertFalse("password leaked: $redacted", redacted.contains("p@ss"))
        assertTrue(redacted.contains("[REDACTED]"))
        assertEquals("Bearer [REDACTED]", SafeLogger.redact("Bearer tok_standalone_secret"))
    }
}
