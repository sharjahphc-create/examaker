package com.example.core.data

import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerEvent
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.JsonSerialization
import com.example.core.model.LiveServerEvent
import com.example.core.model.ObservableEvent
import com.example.core.model.ObservableEventType
import com.example.core.model.QuestionType
import com.example.core.model.SaveState
import com.example.core.model.SavedReceiptRecord
import com.example.core.model.ServerConnectionResult
import com.example.core.model.SessionExpiredException
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.network.ExamServerApi
import com.example.core.network.RoutingExamServerApi
import com.example.core.security.CryptoUnavailableException
import com.example.core.security.PayloadCrypto
import com.example.core.security.SafeLogger
import com.example.core.time.ExamClockSnapshot
import com.example.core.time.ServerClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.random.Random

data class RestoredSession(
    val endpoint: ExamServerEndpoint,
    val studentId: String,
    val studentName: String,
    val exam: ExamPackage,
    val submissionState: PersistedSubmissionState,
    val identityConfirmed: Boolean,
)

data class SyncStatusSnapshot(
    val overallSaveState: SaveState = SaveState.SAVED_ON_SERVER,
    val pendingEventCount: Int = 0,
    val isConnected: Boolean = true,
    val lastSyncErrorCode: String? = null,
    val backoffDelayMs: Long = 1000L,
)

/**
 * Coordinates local-first Room persistence, ordered answer event queueing,
 * OpenAPI batch sync with idempotent retries and jittered backoff, heartbeat/WSS resync,
 * submission state machine, fail-closed Keystore encryption, and post-submission cleanup.
 */
class ExamRepository(
    private val dao: ExamDao,
    private val serverApi: ExamServerApi,
    private val crypto: PayloadCrypto,
    val serverClock: ServerClock = ServerClock(),
    private val timeProviderMs: () -> Long = { System.currentTimeMillis() },
    private val jitterFactorProvider: () -> Double = { Random.nextDouble(-0.20, 0.20) },
) {
    companion object {
        const val DEFAULT_HEARTBEAT_INTERVAL_MS = 10_000L
        const val RECEIPT_RETENTION_MS = 7L * 24L * 60L * 60L * 1000L
    }

    private val sequenceMutex = Mutex()
    private val flushMutex = Mutex()
    private val submitMutex = Mutex()

    private var cachedSessionToken: String? = null
    private var cachedNextSeq: Long = 1L
    private var consecutiveFailures: Int = 0

    @Volatile
    private var questionTypesById: Map<String, QuestionType> = emptyMap()

    private val _isConnected = MutableStateFlow(true)
    private val _isSyncing = MutableStateFlow(false)
    private val _submissionState = MutableStateFlow(PersistedSubmissionState.NOT_SUBMITTED)
    private val _lastErrorCode = MutableStateFlow<String?>(null)
    private val _confirmedReceipt = MutableStateFlow<SubmissionReceipt?>(null)
    val confirmedReceipt: StateFlow<SubmissionReceipt?> = _confirmedReceipt.asStateFlow()

    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired: StateFlow<Boolean> = _sessionExpired.asStateFlow()

    val answersFlow: Flow<Map<String, Pair<AnswerPayload, SaveState>>> =
        dao.observeAnswers().map { entities ->
            entities.mapNotNull { entity ->
                val decrypted = runCatching { crypto.decrypt(entity.encryptedPayload) }.getOrNull()
                    ?: return@mapNotNull null
                val payload = JsonSerialization.fromJson<AnswerPayload>(decrypted) ?: return@mapNotNull null
                val state = runCatching { SaveState.valueOf(entity.saveState) }
                    .getOrDefault(SaveState.SAVED_ON_DEVICE)
                entity.questionId to (payload to state)
            }.toMap()
        }

    val savedReceiptsFlow: Flow<List<SavedReceiptRecord>> =
        dao.observeSavedReceipts(timeProviderMs()).map { entities ->
            entities.mapNotNull { entity ->
                val decrypted = runCatching { crypto.decrypt(entity.encryptedReceiptJson) }.getOrNull()
                    ?: return@mapNotNull null
                val receipt = JsonSerialization.fromJson<SubmissionReceipt>(decrypted)
                    ?: return@mapNotNull null
                SavedReceiptRecord(
                    receipt = receipt,
                    savedAtMs = entity.savedAtMs,
                    expiresAtMs = entity.expiresAtMs,
                    markedSavedByStudent = entity.markedSavedByStudent,
                )
            }
        }

    val syncStatusFlow: Flow<SyncStatusSnapshot> = combine(
        dao.observeUnacknowledgedEvents(),
        _isConnected,
        _isSyncing,
        _submissionState,
        _lastErrorCode,
    ) { pendingEvents, isConnected, isSyncing, submissionState, errorCode ->
        val overall = when (submissionState) {
            PersistedSubmissionState.SUBMITTED -> SaveState.SUBMITTED
            PersistedSubmissionState.SUBMITTING -> SaveState.SUBMITTING
            PersistedSubmissionState.SUBMISSION_PENDING -> SaveState.SUBMISSION_PENDING
            PersistedSubmissionState.NOT_SUBMITTED -> when {
                isSyncing -> SaveState.SYNCING
                !isConnected -> SaveState.NOT_CONNECTED
                pendingEvents.isNotEmpty() -> SaveState.SAVED_ON_DEVICE
                else -> SaveState.SAVED_ON_SERVER
            }
        }
        SyncStatusSnapshot(
            overallSaveState = overall,
            pendingEventCount = pendingEvents.size,
            isConnected = isConnected,
            lastSyncErrorCode = errorCode,
            backoffDelayMs = computeBackoffMs(consecutiveFailures, applyJitter = false),
        )
    }

    suspend fun connectToServer(
        endpoint: ExamServerEndpoint,
        clientApiVersion: Int,
    ): ServerConnectionResult = serverApi.connectAndCheckVersion(endpoint, clientApiVersion)

    suspend fun login(
        endpoint: ExamServerEndpoint,
        studentId: String,
        pin: String,
    ): StudentLoginResult = serverApi.login(endpoint, studentId, pin)

    suspend fun confirmIdentityAndLoadExam(
        endpoint: ExamServerEndpoint,
        loginMatch: StudentLoginResult.RosterMatch,
        confirmed: Boolean,
    ): Result<ExamPackage?> {
        val acked = try {
            serverApi.confirmIdentity(loginMatch.sessionToken, confirmed)
        } catch (e: SessionExpiredException) {
            _sessionExpired.value = true
            return Result.failure(e)
        }
        if (!acked) {
            return Result.failure(IllegalStateException("ERR-NET-CONFIRM"))
        }
        if (!confirmed) {
            cachedSessionToken = null
            dao.wipeExamDataAfterSubmission()
            return Result.success(null)
        }

        // Fail closed before fetching/storing exam if Android Keystore is unavailable (DECISIONS.md §6.2)
        if (!crypto.isKeystoreReady()) {
            return Result.failure(CryptoUnavailableException("ERR-CRYPTO-KEYSTORE"))
        }

        val examResult = serverApi.fetchExam(loginMatch.sessionToken)
        val exam = examResult.getOrElse {
            if (it is SessionExpiredException) _sessionExpired.value = true
            return Result.failure(it)
        }

        val encryptedToken: String
        val encryptedExam: String
        try {
            encryptedToken = crypto.encrypt(loginMatch.sessionToken)
            encryptedExam = crypto.encrypt(JsonSerialization.toJson(exam))
        } catch (e: CryptoUnavailableException) {
            return Result.failure(e)
        }

        val existingSession = dao.getSession()
        val preservedSeq = if (existingSession?.examId == exam.examId) {
            existingSession.nextSequenceNumber
        } else {
            1L
        }

        cachedSessionToken = loginMatch.sessionToken
        questionTypesById = exam.questions.associate { it.id to it.type }
        sequenceMutex.withLock {
            cachedNextSeq = preservedSeq
        }
        _sessionExpired.value = false
        _submissionState.value = PersistedSubmissionState.NOT_SUBMITTED
        _confirmedReceipt.value = null
        _isConnected.value = true

        val snapshot = serverClock.syncFromServer(
            serverTimeMs = exam.serverTimeMs,
            deadlineEpochMs = exam.deadlineEpochMs,
            extensionMinutes = exam.extensionMinutes,
            examStatus = exam.examStatus,
        )

        dao.upsertSession(
            SessionStateEntity(
                id = 1,
                endpointJson = JsonSerialization.toJson(endpoint),
                studentId = loginMatch.studentId,
                studentName = loginMatch.displayName,
                encryptedSessionToken = encryptedToken,
                examId = exam.examId,
                sessionId = exam.sessionId,
                encryptedExamJson = encryptedExam,
                serverTimeAtSyncMs = snapshot.serverNowMs,
                elapsedAtSyncMs = serverClock.currentAnchorElapsedMs(),
                serverOffsetMs = snapshot.serverOffsetMs,
                deadlineEpochMs = exam.deadlineEpochMs,
                extensionMinutes = exam.extensionMinutes,
                examStatus = exam.examStatus.name,
                submissionState = PersistedSubmissionState.NOT_SUBMITTED.name,
                idempotencyKey = existingSession?.idempotencyKey,
                nextSequenceNumber = preservedSeq,
                identityConfirmed = true,
            )
        )
        return Result.success(exam)
    }

    suspend fun restoreSessionIfPresent(): Result<RestoredSession?> {
        dao.pruneExpiredReceipts(timeProviderMs())
        dao.resetInFlightEventsToPending()
        val session = dao.getSession() ?: return Result.success(null)
        if (!session.identityConfirmed) return Result.success(null)

        val endpoint = JsonSerialization.fromJson<ExamServerEndpoint>(session.endpointJson)
            ?: return Result.success(null)

        val examJson = try {
            crypto.decrypt(session.encryptedExamJson)
        } catch (e: CryptoUnavailableException) {
            return Result.failure(e)
        } ?: return Result.success(null)

        val exam = JsonSerialization.fromJson<ExamPackage>(examJson) ?: return Result.success(null)
        val token = try {
            crypto.decrypt(session.encryptedSessionToken)
        } catch (e: CryptoUnavailableException) {
            return Result.failure(e)
        } ?: return Result.success(null)

        cachedSessionToken = token
        questionTypesById = exam.questions.associate { it.id to it.type }
        sequenceMutex.withLock {
            cachedNextSeq = session.nextSequenceNumber
        }
        val persistedSub = runCatching {
            PersistedSubmissionState.valueOf(session.submissionState)
        }.getOrDefault(PersistedSubmissionState.NOT_SUBMITTED)
        _submissionState.value = persistedSub

        if (serverApi is RoutingExamServerApi) {
            val answeredCount = countNonEmptyLocalAnswers()
            serverApi.configureRestoredSession(
                endpoint = endpoint,
                studentId = session.studentId,
                studentName = session.studentName,
                exam = exam,
                lastKnownSequence = (session.nextSequenceNumber - 1L).coerceAtLeast(0L),
                answeredCount = answeredCount,
            )
        }

        serverClock.restoreFromPersistence(
            serverTimeAtSyncMs = session.serverTimeAtSyncMs,
            elapsedAtSyncMs = session.elapsedAtSyncMs,
            serverOffsetMs = session.serverOffsetMs,
            deadlineEpochMs = session.deadlineEpochMs,
            extensionMinutes = session.extensionMinutes,
            examStatus = runCatching { ExamStatus.valueOf(session.examStatus) }
                .getOrDefault(ExamStatus.ACTIVE),
        )

        return Result.success(
            RestoredSession(
                endpoint = endpoint,
                studentId = session.studentId,
                studentName = session.studentName,
                exam = exam,
                submissionState = persistedSub,
                identityConfirmed = session.identityConfirmed,
            )
        )
    }

    /**
     * Saves answer locally in Room FIRST inside an atomic transaction alongside
     * the queued AnswerEvent. Fails closed if Keystore encryption fails.
     */
    suspend fun saveAnswerLocally(
        examId: String,
        sessionId: String,
        questionId: String,
        payload: AnswerPayload,
    ): Result<AnswerEvent> {
        val now = timeProviderMs()
        val payloadJson = JsonSerialization.toJson(payload)
        val encrypted = try {
            crypto.encrypt(payloadJson)
        } catch (e: CryptoUnavailableException) {
            return Result.failure(e)
        }
        val eventId = UUID.randomUUID().toString()

        val seq = sequenceMutex.withLock {
            val current = cachedNextSeq
            cachedNextSeq = current + 1L
            current
        }

        val answerEntity = LocalAnswerEntity(
            questionId = questionId,
            examId = examId,
            sessionId = sessionId,
            encryptedPayload = encrypted,
            latestSequenceNumber = seq,
            updatedAtMs = now,
            saveState = SaveState.SAVED_ON_DEVICE.name,
        )
        val queuedEntity = QueuedEventEntity(
            eventId = eventId,
            examId = examId,
            sessionId = sessionId,
            questionId = questionId,
            encryptedPayload = encrypted,
            sequenceNumber = seq,
            clientTimestampMs = now,
            schemaVersion = AnswerEvent.CURRENT_SCHEMA_VERSION,
            status = QueuedEventStatus.PENDING.name,
            retryCount = 0,
            lastAttemptMs = 0L,
        )
        dao.saveAnswerAndEnqueueEvent(answerEntity, queuedEntity, seq + 1L)
        if (serverApi is RoutingExamServerApi) {
            serverApi.updateAnswerSummary(seq, countNonEmptyLocalAnswers())
        }

        return Result.success(
            AnswerEvent(
                eventId = eventId,
                examId = examId,
                sessionId = sessionId,
                questionId = questionId,
                payloadJson = payloadJson,
                sequenceNumber = seq,
                clientTimestampMs = now,
                schemaVersion = AnswerEvent.CURRENT_SCHEMA_VERSION,
                questionType = questionTypesById[questionId],
            )
        )
    }

    /**
     * Emits an explicit cleared event (DECISIONS.md Q9) rather than relying on empty strings.
     */
    suspend fun clearAnswerLocally(
        examId: String,
        sessionId: String,
        questionId: String,
    ): Result<AnswerEvent> = saveAnswerLocally(
        examId = examId,
        sessionId = sessionId,
        questionId = questionId,
        payload = AnswerPayload(isCleared = true),
    )

    /**
     * Sends queued events strictly in ascending [QueuedEventEntity.sequenceNumber] order.
     * Retries reuse the same [QueuedEventEntity.eventId] so the server stays idempotent.
     */
    suspend fun flushQueue(): Boolean = flushMutex.withLock {
        val token = cachedSessionToken ?: return@withLock false
        val pending = dao.getUnacknowledgedEvents()
        if (pending.isEmpty()) {
            _isConnected.value = true
            _lastErrorCode.value = null
            return@withLock true
        }

        _isSyncing.value = true
        try {
            val eventsToSend = mutableListOf<Pair<QueuedEventEntity, AnswerEvent>>()
            val attemptMs = timeProviderMs()

            for (entity in pending) {
                val payloadJson = runCatching { crypto.decrypt(entity.encryptedPayload) }.getOrNull()
                if (payloadJson == null) {
                    SafeLogger.warn("Unable to decrypt queued answer event")
                    continue
                }
                dao.updateEventStatus(
                    eventId = entity.eventId,
                    status = QueuedEventStatus.IN_FLIGHT.name,
                    retryCount = entity.retryCount,
                    attemptMs = attemptMs,
                )
                dao.updateAnswerSaveState(
                    questionId = entity.questionId,
                    saveState = SaveState.SYNCING.name,
                    maxSeq = entity.sequenceNumber,
                )
                eventsToSend.add(
                    entity to AnswerEvent(
                        eventId = entity.eventId,
                        examId = entity.examId,
                        sessionId = entity.sessionId,
                        questionId = entity.questionId,
                        payloadJson = payloadJson,
                        sequenceNumber = entity.sequenceNumber,
                        clientTimestampMs = entity.clientTimestampMs,
                        schemaVersion = entity.schemaVersion,
                        questionType = questionTypesById[entity.questionId],
                    )
                )
            }

            if (eventsToSend.isEmpty()) return@withLock true

            val result = serverApi.submitAnswerBatch(token, eventsToSend.map { it.second })
            if (result.isSuccess) {
                val ackById = result.getOrThrow().associateBy { it.eventId }
                var sawSequenceGap = false
                var sawError = false

                for ((entity, _) in eventsToSend) {
                    val ack = ackById[entity.eventId]
                    when (ack?.status) {
                        AnswerAckStatus.ACCEPTED, AnswerAckStatus.DUPLICATE -> {
                            dao.updateEventStatus(
                                eventId = entity.eventId,
                                status = QueuedEventStatus.ACKNOWLEDGED.name,
                                retryCount = entity.retryCount,
                                attemptMs = attemptMs,
                            )
                            dao.updateAnswerSaveState(
                                questionId = entity.questionId,
                                saveState = SaveState.SAVED_ON_SERVER.name,
                                maxSeq = entity.sequenceNumber,
                            )
                        }
                        AnswerAckStatus.SEQUENCE_GAP -> {
                            sawSequenceGap = true
                            dao.updateEventStatus(
                                eventId = entity.eventId,
                                status = QueuedEventStatus.PENDING.name,
                                retryCount = entity.retryCount + 1,
                                attemptMs = attemptMs,
                            )
                            dao.updateAnswerSaveState(
                                questionId = entity.questionId,
                                saveState = SaveState.SAVED_ON_DEVICE.name,
                                maxSeq = entity.sequenceNumber,
                            )
                        }
                        AnswerAckStatus.REJECTED, AnswerAckStatus.LATE_REJECTED -> {
                            sawError = true
                            _lastErrorCode.value = "ERR-SYNC-${ack.status.name}"
                            dao.updateEventStatus(
                                eventId = entity.eventId,
                                status = QueuedEventStatus.ACKNOWLEDGED.name,
                                retryCount = entity.retryCount,
                                attemptMs = attemptMs,
                            )
                        }
                        null -> {
                            sawError = true
                            dao.updateEventStatus(
                                eventId = entity.eventId,
                                status = QueuedEventStatus.PENDING.name,
                                retryCount = entity.retryCount + 1,
                                attemptMs = attemptMs,
                            )
                        }
                    }
                }

                consecutiveFailures = 0
                _isConnected.value = true
                if (!sawError && !sawSequenceGap) {
                    _lastErrorCode.value = null
                }
                if (sawSequenceGap) {
                    resyncAfterReconnect(flushPendingAfter = false)
                    return@withLock false
                }
                !sawError
            } else {
                val err = result.exceptionOrNull()
                if (err is SessionExpiredException) {
                    _sessionExpired.value = true
                }
                consecutiveFailures += 1
                _isConnected.value = false
                _lastErrorCode.value = if (err is SessionExpiredException) {
                    err.supportCode
                } else {
                    "ERR-SYNC-OFFLINE"
                }
                for ((entity, _) in eventsToSend) {
                    dao.updateEventStatus(
                        eventId = entity.eventId,
                        status = QueuedEventStatus.PENDING.name,
                        retryCount = entity.retryCount + 1,
                        attemptMs = attemptMs,
                    )
                    dao.updateAnswerSaveState(
                        questionId = entity.questionId,
                        saveState = SaveState.NOT_CONNECTED.name,
                        maxSeq = entity.sequenceNumber,
                    )
                }
                false
            }
        } finally {
            _isSyncing.value = false
        }
    }

    suspend fun sendHeartbeat(): Result<ExamClockSnapshot> {
        val token = cachedSessionToken ?: return Result.failure(IllegalStateException("No active session"))
        val wasDisconnected = !_isConnected.value
        val result = serverApi.sendHeartbeat(token)
        return result.fold(
            onSuccess = { hb ->
                consecutiveFailures = 0
                _isConnected.value = true
                _lastErrorCode.value = null
                val snapshot = serverClock.syncFromServer(
                    serverTimeMs = hb.serverTimeMs,
                    deadlineEpochMs = hb.deadlineEpochMs,
                    extensionMinutes = hb.extensionMinutes,
                    examStatus = hb.examStatus,
                )
                dao.updateTiming(
                    serverTimeAtSyncMs = snapshot.serverNowMs,
                    elapsedAtSyncMs = serverClock.currentAnchorElapsedMs(),
                    serverOffsetMs = snapshot.serverOffsetMs,
                    deadlineEpochMs = hb.deadlineEpochMs,
                    extensionMinutes = hb.extensionMinutes,
                    examStatus = hb.examStatus.name,
                )
                if (wasDisconnected) {
                    resyncAfterReconnect()
                }
                Result.success(snapshot)
            },
            onFailure = { err ->
                if (err is SessionExpiredException) {
                    _sessionExpired.value = true
                }
                consecutiveFailures += 1
                _isConnected.value = false
                _lastErrorCode.value = if (err is SessionExpiredException) err.supportCode else "ERR-HB-OFFLINE"
                dao.replaceAnswerSaveState(SaveState.SAVED_ON_DEVICE.name, SaveState.NOT_CONNECTED.name)
                Result.failure(err)
            },
        )
    }

    suspend fun applyLiveTimingUpdate(
        serverTimeMs: Long,
        deadlineEpochMs: Long,
        examStatus: ExamStatus,
    ): ExamClockSnapshot {
        val currentExt = serverClock.currentSnapshot().extensionMinutes
        val snapshot = serverClock.syncFromServer(
            serverTimeMs = serverTimeMs,
            deadlineEpochMs = deadlineEpochMs,
            extensionMinutes = currentExt,
            examStatus = examStatus,
        )
        dao.updateTiming(
            serverTimeAtSyncMs = snapshot.serverNowMs,
            elapsedAtSyncMs = serverClock.currentAnchorElapsedMs(),
            serverOffsetMs = snapshot.serverOffsetMs,
            deadlineEpochMs = deadlineEpochMs,
            extensionMinutes = currentExt,
            examStatus = examStatus.name,
        )
        return snapshot
    }

    suspend fun resyncAfterReconnect(flushPendingAfter: Boolean = true): Result<ExamClockSnapshot> {
        val token = cachedSessionToken ?: return Result.failure(IllegalStateException("No active session"))
        val lastSeq = sequenceMutex.withLock { cachedNextSeq - 1L }
        val resync = serverApi.resyncState(token, lastSeq)
        return resync.fold(
            onSuccess = { response ->
                val unacked = dao.getUnacknowledgedEvents()
                val now = timeProviderMs()
                for (event in unacked) {
                    val ackedById = event.eventId in response.acknowledgedEventIds
                    val ackedBySeq = event.sequenceNumber <= response.highestSequenceAcked
                    if (ackedById || ackedBySeq) {
                        dao.updateEventStatus(
                            eventId = event.eventId,
                            status = QueuedEventStatus.ACKNOWLEDGED.name,
                            retryCount = event.retryCount,
                            attemptMs = now,
                        )
                        dao.updateAnswerSaveState(
                            questionId = event.questionId,
                            saveState = SaveState.SAVED_ON_SERVER.name,
                            maxSeq = event.sequenceNumber,
                        )
                    }
                }
                val snapshot = serverClock.syncFromServer(
                    serverTimeMs = response.heartbeat.serverTimeMs,
                    deadlineEpochMs = response.heartbeat.deadlineEpochMs,
                    extensionMinutes = response.heartbeat.extensionMinutes,
                    examStatus = response.heartbeat.examStatus,
                )
                dao.updateTiming(
                    serverTimeAtSyncMs = snapshot.serverNowMs,
                    elapsedAtSyncMs = serverClock.currentAnchorElapsedMs(),
                    serverOffsetMs = snapshot.serverOffsetMs,
                    deadlineEpochMs = response.heartbeat.deadlineEpochMs,
                    extensionMinutes = response.heartbeat.extensionMinutes,
                    examStatus = response.heartbeat.examStatus.name,
                )
                _isConnected.value = true

                if (response.submission is SubmissionResult.Confirmed) {
                    val confirmed = response.submission
                    _confirmedReceipt.value = confirmed.receipt
                    _submissionState.value = PersistedSubmissionState.SUBMITTED
                    persistReceiptSafely(confirmed.receipt)
                    dao.wipeExamDataAfterSubmission()
                    cachedSessionToken = null
                } else if (flushPendingAfter) {
                    flushQueue()
                }
                Result.success(snapshot)
            },
            onFailure = { err ->
                if (err is SessionExpiredException) {
                    _sessionExpired.value = true
                }
                _isConnected.value = false
                Result.failure(err)
            },
        )
    }

    /**
     * Submits the exam using a durable idempotencyKey.
     * Transitions to [PersistedSubmissionState.SUBMISSION_PENDING] on any network drop
     * or signature verification failure, never [PersistedSubmissionState.SUBMITTED]
     * until a verified receipt arrives.
     * Deletes all exam questions, answers, and queue rows immediately on confirmation,
     * retaining only the encrypted receipt for up to 7 days (DECISIONS.md Q12).
     */
    suspend fun submitExam(serverFinalized: Boolean = false): SubmissionResult = submitMutex.withLock {
        val token = cachedSessionToken
            ?: return@withLock SubmissionResult.ServerRejected("ERR-NO-SESSION", "No active exam session.")
        val session = dao.getSession()
            ?: return@withLock SubmissionResult.ServerRejected("ERR-NO-SESSION", "No active exam session.")

        val idempotencyKey = session.idempotencyKey ?: UUID.randomUUID().toString()
        _submissionState.value = PersistedSubmissionState.SUBMITTING
        dao.updateSubmissionState(PersistedSubmissionState.SUBMITTING.name, idempotencyKey)

        // Flush any remaining local answer events before finalizing submission
        val flushed = flushQueue()
        val remainingUnacked = dao.getUnacknowledgedEvents()
        if (!flushed || remainingUnacked.isNotEmpty()) {
            _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
            dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            return@withLock SubmissionResult.PendingConnection("ERR-SUB-QUEUE")
        }

        val finalSeq = sequenceMutex.withLock { cachedNextSeq - 1L }
        val result = serverApi.submitExam(
            sessionToken = token,
            request = SubmissionRequest(
                examId = session.examId,
                sessionId = session.sessionId,
                idempotencyKey = idempotencyKey,
                finalSequenceNumber = finalSeq,
                serverFinalized = serverFinalized,
            ),
        )

        when (result) {
            is SubmissionResult.Confirmed -> {
                _confirmedReceipt.value = result.receipt
                _submissionState.value = PersistedSubmissionState.SUBMITTED
                persistReceiptSafely(result.receipt)
                dao.wipeExamDataAfterSubmission()
                cachedSessionToken = null
            }

            is SubmissionResult.PendingConnection -> {
                _isConnected.value = false
                _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
                dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            }

            is SubmissionResult.VerificationFailed -> {
                _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
                dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            }

            is SubmissionResult.ServerRejected -> {
                if (result.supportCode == "ERR-AUTH-EXPIRED") {
                    _sessionExpired.value = true
                }
                _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
                dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            }
        }
        result
    }

    fun observeLiveEvents(): Flow<LiveServerEvent> {
        val token = cachedSessionToken ?: return emptyFlow()
        return serverApi.observeLiveEvents(token)
    }

    suspend fun fetchAssetBytes(assetId: String): Result<ByteArray> {
        val token = cachedSessionToken ?: return Result.failure(IllegalStateException("No active session"))
        return serverApi.fetchAssetBytes(token, assetId)
    }

    suspend fun clearExpiredSessionTokenOnly() {
        cachedSessionToken = null
        _sessionExpired.value = false
        val session = dao.getSession() ?: return
        dao.upsertSession(
            session.copy(
                encryptedSessionToken = "",
                identityConfirmed = false,
            )
        )
    }

    private suspend fun countNonEmptyLocalAnswers(): Int =
        dao.getAnswersSnapshot().count { entity ->
            val json = runCatching { crypto.decrypt(entity.encryptedPayload) }.getOrNull() ?: return@count false
            val payload = JsonSerialization.fromJson<AnswerPayload>(json) ?: return@count false
            !payload.isEmpty()
        }

    private suspend fun persistReceiptSafely(receipt: SubmissionReceipt) {
        val now = timeProviderMs()
        runCatching {
            val encrypted = crypto.encrypt(JsonSerialization.toJson(receipt))
            dao.upsertSavedReceipt(
                SavedReceiptEntity(
                    receiptId = receipt.receiptId,
                    examId = receipt.examId,
                    encryptedReceiptJson = encrypted,
                    savedAtMs = now,
                    expiresAtMs = now + RECEIPT_RETENTION_MS,
                    markedSavedByStudent = false,
                )
            )
        }
    }

    suspend fun markReceiptSaved(receiptId: String) {
        dao.markReceiptSaved(receiptId)
    }

    suspend fun deleteSavedReceipt(receiptId: String) {
        dao.deleteSavedReceipt(receiptId)
    }

    suspend fun reportObservableEvent(type: ObservableEventType, detail: String? = null) {
        val token = cachedSessionToken ?: return
        val event = ObservableEvent(
            eventId = UUID.randomUUID().toString(),
            type = type,
            clientTimestampMs = timeProviderMs(),
            detail = detail,
        )
        serverApi.reportObservableEvent(token, event)
    }

    suspend fun clearAfterDismissingReceipt() {
        _confirmedReceipt.value = null
        _submissionState.value = PersistedSubmissionState.NOT_SUBMITTED
        cachedSessionToken = null
        dao.wipeExamDataAfterSubmission()
    }

    /**
     * Exponential backoff: 1s doubling to 30s ceiling with +/-20% jitter (DECISIONS.md Q8).
     */
    fun computeBackoffMs(failures: Int, applyJitter: Boolean = true): Long {
        val base = if (failures <= 0) {
            1000L
        } else {
            val shift = min(failures - 1, 5)
            min(30_000L, 1000L * (1L shl shift))
        }
        if (!applyJitter) return base
        val jitter = jitterFactorProvider().coerceIn(-0.20, 0.20)
        return (base * (1.0 + jitter)).roundToLong().coerceIn(800L, 36_000L)
    }
}
