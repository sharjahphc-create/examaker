package com.example.core.data

import com.example.core.model.AnswerEvent
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.JsonSerialization
import com.example.core.model.ObservableEvent
import com.example.core.model.ObservableEventType
import com.example.core.model.SaveState
import com.example.core.model.ServerConnectionResult
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.network.ExamServerApi
import com.example.core.security.PayloadCrypto
import com.example.core.security.SafeLogger
import com.example.core.time.ExamClockSnapshot
import com.example.core.time.ServerClock
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID
import kotlin.math.min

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
 * idempotent retries, heartbeat/resync, submission state machine, and post-submission cleanup.
 */
class ExamRepository(
    private val dao: ExamDao,
    private val serverApi: ExamServerApi,
    private val crypto: PayloadCrypto,
    val serverClock: ServerClock = ServerClock(),
    private val timeProviderMs: () -> Long = { System.currentTimeMillis() },
) {
    private val sequenceMutex = Mutex()
    private val flushMutex = Mutex()
    private val submitMutex = Mutex()

    private var cachedSessionToken: String? = null
    private var cachedNextSeq: Long = 1L
    private var consecutiveFailures: Int = 0

    private val _isConnected = MutableStateFlow(true)
    private val _isSyncing = MutableStateFlow(false)
    private val _submissionState = MutableStateFlow(PersistedSubmissionState.NOT_SUBMITTED)
    private val _lastErrorCode = MutableStateFlow<String?>(null)
    private val _confirmedReceipt = MutableStateFlow<SubmissionReceipt?>(null)
    val confirmedReceipt: StateFlow<SubmissionReceipt?> = _confirmedReceipt.asStateFlow()

    val answersFlow: Flow<Map<String, Pair<AnswerPayload, SaveState>>> =
        dao.observeAnswers().combine(MutableStateFlow(Unit)) { entities, _ ->
            entities.mapNotNull { entity ->
                val decrypted = crypto.decrypt(entity.encryptedPayload) ?: return@mapNotNull null
                val payload = JsonSerialization.fromJson<AnswerPayload>(decrypted) ?: return@mapNotNull null
                val state = runCatching { SaveState.valueOf(entity.saveState) }
                    .getOrDefault(SaveState.SAVED_ON_DEVICE)
                entity.questionId to (payload to state)
            }.toMap()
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
                !isConnected && pendingEvents.isNotEmpty() -> SaveState.NOT_CONNECTED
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
            backoffDelayMs = computeBackoffMs(consecutiveFailures),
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
        val acked = serverApi.confirmIdentity(loginMatch.sessionToken, confirmed)
        if (!acked) {
            return Result.failure(IllegalStateException("ERR-NET-CONFIRM"))
        }
        if (!confirmed) {
            cachedSessionToken = null
            dao.wipeExamDataAfterSubmission()
            return Result.success(null)
        }

        val examResult = serverApi.fetchExam(loginMatch.sessionToken)
        val exam = examResult.getOrElse { return Result.failure(it) }

        cachedSessionToken = loginMatch.sessionToken
        sequenceMutex.withLock {
            cachedNextSeq = 1L
        }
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
                encryptedSessionToken = crypto.encrypt(loginMatch.sessionToken),
                examId = exam.examId,
                sessionId = exam.sessionId,
                encryptedExamJson = crypto.encrypt(JsonSerialization.toJson(exam)),
                serverTimeAtSyncMs = snapshot.serverNowMs,
                elapsedAtSyncMs = serverClock.currentAnchorElapsedMs(),
                serverOffsetMs = snapshot.serverOffsetMs,
                deadlineEpochMs = exam.deadlineEpochMs,
                extensionMinutes = exam.extensionMinutes,
                examStatus = exam.examStatus.name,
                submissionState = PersistedSubmissionState.NOT_SUBMITTED.name,
                idempotencyKey = null,
                nextSequenceNumber = 1L,
                identityConfirmed = true,
            )
        )
        return Result.success(exam)
    }

    suspend fun restoreSessionIfPresent(): RestoredSession? {
        dao.resetInFlightEventsToPending()
        val session = dao.getSession() ?: return null
        if (!session.identityConfirmed) return null

        val endpoint = JsonSerialization.fromJson<ExamServerEndpoint>(session.endpointJson) ?: return null
        val examJson = crypto.decrypt(session.encryptedExamJson) ?: return null
        val exam = JsonSerialization.fromJson<ExamPackage>(examJson) ?: return null
        val token = crypto.decrypt(session.encryptedSessionToken) ?: return null

        cachedSessionToken = token
        sequenceMutex.withLock {
            cachedNextSeq = session.nextSequenceNumber
        }
        val persistedSub = runCatching {
            PersistedSubmissionState.valueOf(session.submissionState)
        }.getOrDefault(PersistedSubmissionState.NOT_SUBMITTED)
        _submissionState.value = persistedSub

        serverClock.restoreFromPersistence(
            serverTimeAtSyncMs = session.serverTimeAtSyncMs,
            elapsedAtSyncMs = session.elapsedAtSyncMs,
            serverOffsetMs = session.serverOffsetMs,
            deadlineEpochMs = session.deadlineEpochMs,
            extensionMinutes = session.extensionMinutes,
            examStatus = runCatching { ExamStatus.valueOf(session.examStatus) }
                .getOrDefault(ExamStatus.ACTIVE),
        )

        return RestoredSession(
            endpoint = endpoint,
            studentId = session.studentId,
            studentName = session.studentName,
            exam = exam,
            submissionState = persistedSub,
            identityConfirmed = session.identityConfirmed,
        )
    }

    /**
     * Saves answer locally in Room FIRST inside an atomic transaction alongside
     * the queued AnswerEvent, so process death or offline disconnect never loses work.
     */
    suspend fun saveAnswerLocally(
        examId: String,
        sessionId: String,
        questionId: String,
        payload: AnswerPayload,
    ): AnswerEvent {
        val now = timeProviderMs()
        val payloadJson = JsonSerialization.toJson(payload)
        val encrypted = crypto.encrypt(payloadJson)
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

        return AnswerEvent(
            eventId = eventId,
            examId = examId,
            sessionId = sessionId,
            questionId = questionId,
            payloadJson = payloadJson,
            sequenceNumber = seq,
            clientTimestampMs = now,
            schemaVersion = AnswerEvent.CURRENT_SCHEMA_VERSION,
        )
    }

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
            for (entity in pending) {
                val payloadJson = crypto.decrypt(entity.encryptedPayload)
                if (payloadJson == null) {
                    SafeLogger.warn("Failed to decrypt queued event ${entity.eventId}")
                    continue
                }
                val attemptMs = timeProviderMs()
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

                val event = AnswerEvent(
                    eventId = entity.eventId,
                    examId = entity.examId,
                    sessionId = entity.sessionId,
                    questionId = entity.questionId,
                    payloadJson = payloadJson,
                    sequenceNumber = entity.sequenceNumber,
                    clientTimestampMs = entity.clientTimestampMs,
                    schemaVersion = entity.schemaVersion,
                )

                val result = serverApi.submitAnswerEvent(token, event)
                if (result.isSuccess) {
                    consecutiveFailures = 0
                    _isConnected.value = true
                    _lastErrorCode.value = null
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
                } else {
                    consecutiveFailures += 1
                    _isConnected.value = false
                    _lastErrorCode.value = "ERR-SYNC-OFFLINE"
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
                    return@withLock false
                }
            }
            true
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
                consecutiveFailures += 1
                _isConnected.value = false
                _lastErrorCode.value = "ERR-HB-OFFLINE"
                dao.replaceAnswerSaveState(SaveState.SAVED_ON_DEVICE.name, SaveState.NOT_CONNECTED.name)
                Result.failure(err)
            },
        )
    }

    suspend fun resyncAfterReconnect(): Result<ExamClockSnapshot> {
        val token = cachedSessionToken ?: return Result.failure(IllegalStateException("No active session"))
        val lastSeq = sequenceMutex.withLock { cachedNextSeq - 1L }
        val resync = serverApi.resyncState(token, lastSeq)
        return resync.fold(
            onSuccess = { response ->
                val unacked = dao.getUnacknowledgedEvents()
                val now = timeProviderMs()
                for (event in unacked) {
                    if (event.eventId in response.acknowledgedEventIds) {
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
                flushQueue()
                Result.success(snapshot)
            },
            onFailure = { err ->
                _isConnected.value = false
                Result.failure(err)
            },
        )
    }

    /**
     * Submits the exam using a durable idempotencyKey.
     * Transitions to [PersistedSubmissionState.SUBMISSION_PENDING] on any network drop,
     * never [PersistedSubmissionState.SUBMITTED] until a signed receipt arrives.
     * Deletes all exam content, answers, and queue rows after confirmed submission.
     */
    suspend fun submitExam(): SubmissionResult = submitMutex.withLock {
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
            ),
        )

        when (result) {
            is SubmissionResult.Confirmed -> {
                _confirmedReceipt.value = result.receipt
                _submissionState.value = PersistedSubmissionState.SUBMITTED
                // Requirement 10: Delete exam data from the device after confirmed submission
                dao.wipeExamDataAfterSubmission()
                cachedSessionToken = null
            }

            is SubmissionResult.PendingConnection -> {
                _isConnected.value = false
                _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
                dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            }

            is SubmissionResult.ServerRejected -> {
                _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
                dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            }
        }
        result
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

    fun computeBackoffMs(failures: Int): Long {
        if (failures <= 0) return 1000L
        val shift = min(failures - 1, 5)
        return min(30_000L, 1000L * (1L shl shift))
    }
}
