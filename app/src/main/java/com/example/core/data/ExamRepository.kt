package com.example.core.data

import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerEvent
import com.example.core.model.AnswerPayload
import com.example.core.model.ApiHttpException
import com.example.core.model.CanonicalAnswerHash
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.HelpRequestKind
import com.example.core.model.HelpRequestRecord
import com.example.core.model.HelpRequestStatus
import com.example.core.model.HelpRequestSubmitResult
import com.example.core.model.JsonSerialization
import com.example.core.model.LiveServerEvent
import com.example.core.model.LocalAnswerState
import com.example.core.model.ObservableEvent
import com.example.core.model.ObservableEventType
import com.example.core.model.QuestionType
import com.example.core.model.SaveState
import com.example.core.model.SavedReceiptRecord
import com.example.core.model.ServerConnectionResult
import com.example.core.model.SessionExpiredException
import com.example.core.model.SessionForbiddenException
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.model.TeacherMessage
import com.example.core.model.TeacherMessageSeverity
import com.example.core.model.TlsCertificateValidationException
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
    private val helpMutex = Mutex()
    private val messagesMutex = Mutex()

    private var cachedSessionToken: String? = null
    private var cachedNextSeq: Long = 1L
    private var cachedLastShownMessageSeq: Long = 0L
    private var consecutiveFailures: Int = 0

    @Volatile
    private var questionTypesById: Map<String, QuestionType> = emptyMap()

    @Volatile
    private var serverRetryAfterMs: Long? = null

    @Volatile
    private var heartbeatRetryAfterMs: Long? = null

    @Volatile
    private var lifecycleCooldownUntilMs: Long = 0L

    @Volatile
    private var messagesCooldownUntilMs: Long = 0L

    @Volatile
    private var helpSyncCooldownUntilMs: Long = 0L

    fun consumeServerRetryAfterMs(): Long? {
        val value = serverRetryAfterMs
        serverRetryAfterMs = null
        return value
    }

    fun consumeHeartbeatRetryAfterMs(): Long? {
        val value = heartbeatRetryAfterMs
        heartbeatRetryAfterMs = null
        return value
    }

    private val _isConnected = MutableStateFlow(true)
    private val _isSyncing = MutableStateFlow(false)
    private val _submissionState = MutableStateFlow(PersistedSubmissionState.NOT_SUBMITTED)
    private val _lastErrorCode = MutableStateFlow<String?>(null)
    private val _confirmedReceipt = MutableStateFlow<SubmissionReceipt?>(null)
    val confirmedReceipt: StateFlow<SubmissionReceipt?> = _confirmedReceipt.asStateFlow()

    private val _sessionExpired = MutableStateFlow(false)
    val sessionExpired: StateFlow<Boolean> = _sessionExpired.asStateFlow()

    private val _sessionForbidden = MutableStateFlow(false)
    val sessionForbidden: StateFlow<Boolean> = _sessionForbidden.asStateFlow()

    private val _tlsPairingRequired = MutableStateFlow(false)
    val tlsPairingRequired: StateFlow<Boolean> = _tlsPairingRequired.asStateFlow()

    fun notifyTlsPairingRequired() {
        _tlsPairingRequired.value = true
    }

    suspend fun updateEndpointAfterQrRescan(newEndpoint: ExamServerEndpoint) {
        if (serverApi is RoutingExamServerApi) {
            serverApi.updateActiveEndpoint(newEndpoint)
        }
        val session = dao.getSession()
        if (session != null) {
            dao.upsertSession(
                session.copy(endpointJson = JsonSerialization.toJson(newEndpoint))
            )
        }
        _tlsPairingRequired.value = false
        _lastErrorCode.value = null
    }

    val answersFlow: Flow<Map<String, LocalAnswerState>> =
        dao.observeAnswers().map { entities ->
            entities.mapNotNull { entity ->
                val decrypted = runCatching { crypto.decrypt(entity.encryptedPayload) }.getOrNull()
                    ?: return@mapNotNull null
                val payload = JsonSerialization.fromJson<AnswerPayload>(decrypted) ?: return@mapNotNull null
                val terminalStatus = entity.terminalStatus?.let { raw ->
                    runCatching { AnswerAckStatus.valueOf(raw) }.getOrNull()
                }
                val parsedState = runCatching { SaveState.valueOf(entity.saveState) }
                    .getOrDefault(SaveState.SAVED_ON_DEVICE)
                // Honest save state invariant: REJECTED / LATE_REJECTED can never appear as SAVED_ON_SERVER
                val effectiveState = if (
                    terminalStatus == AnswerAckStatus.REJECTED ||
                    terminalStatus == AnswerAckStatus.LATE_REJECTED
                ) {
                    SaveState.REJECTED
                } else {
                    parsedState
                }
                entity.questionId to LocalAnswerState(
                    payload = payload,
                    saveState = effectiveState,
                    terminalStatus = terminalStatus,
                    terminalReason = entity.terminalReason,
                )
            }.toMap()
        }

    val flaggedQuestionIdsFlow: Flow<Set<String>> =
        dao.observeFlaggedQuestions().map { entities ->
            entities.filter { it.flagged }.map { it.questionId }.toSet()
        }

    val helpRequestFlow: Flow<HelpRequestRecord?> =
        dao.observeHelpRequest().map { entity ->
            entity?.toModel()
        }

    val teacherMessagesFlow: Flow<List<TeacherMessage>> =
        dao.observeTeacherMessages().map { entities ->
            entities.map { entity ->
                TeacherMessage(
                    messageSeq = entity.messageSeq,
                    text = entity.text,
                    severity = runCatching { TeacherMessageSeverity.valueOf(entity.severity) }
                        .getOrDefault(TeacherMessageSeverity.INFO),
                    sentAtMs = entity.sentAtMs,
                    bannerDismissed = entity.bannerDismissed,
                )
            }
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
        } catch (e: SessionForbiddenException) {
            _sessionForbidden.value = true
            return Result.failure(e)
        } catch (e: TlsCertificateValidationException) {
            _tlsPairingRequired.value = true
            return Result.failure(e)
        } catch (e: ApiHttpException) {
            return Result.failure(e)
        }
        if (!acked) {
            return Result.failure(IllegalStateException("ERR-NET-CONFIRM"))
        }
        if (!confirmed) {
            cachedSessionToken = null
            cachedLastShownMessageSeq = 0L
            dao.wipeExamDataAfterSubmission()
            return Result.success(null)
        }

        // Fail closed before fetching/storing exam if Android Keystore is unavailable (DECISIONS.md §6.2)
        if (!crypto.isKeystoreReady()) {
            return Result.failure(CryptoUnavailableException("ERR-CRYPTO-KEYSTORE"))
        }

        val examResult = serverApi.fetchExam(loginMatch.sessionToken)
        val exam = examResult.getOrElse {
            when (it) {
                is SessionExpiredException -> _sessionExpired.value = true
                is SessionForbiddenException -> _sessionForbidden.value = true
                is TlsCertificateValidationException -> _tlsPairingRequired.value = true
            }
            return Result.failure(it)
        }
        _tlsPairingRequired.value = false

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
        val isSameSession = existingSession?.sessionId == exam.sessionId
        val preservedLastShownMessageSeq = if (isSameSession) {
            existingSession.lastShownMessageSeq
        } else {
            dao.clearTeacherMessages()
            dao.clearHelpRequests()
            0L
        }
        if (existingSession != null && existingSession.examId != exam.examId) {
            dao.clearQuestionFlags()
        }

        cachedSessionToken = loginMatch.sessionToken
        cachedLastShownMessageSeq = preservedLastShownMessageSeq
        questionTypesById = exam.questions.associate { it.id to it.type }
        sequenceMutex.withLock {
            cachedNextSeq = preservedSeq
        }
        _sessionExpired.value = false
        _sessionForbidden.value = false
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
                lastShownMessageSeq = preservedLastShownMessageSeq,
            )
        )
        // Hydrate any server-accepted answers and lastAcceptedSequence (e.g. replacement device resume)
        runCatching { resyncAfterReconnect(flushPendingAfter = false) }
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
        cachedLastShownMessageSeq = session.lastShownMessageSeq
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
        if (payload.textAnswer != null && payload.textAnswer.length > AnswerPayload.MAX_SHORT_ANSWER_CHARS) {
            return Result.failure(
                ApiHttpException(
                    httpCode = 413,
                    errorCode = "PAYLOAD_TOO_LARGE",
                    serverMessage = "Short answer exceeds ${AnswerPayload.MAX_SHORT_ANSWER_CHARS} characters.",
                )
            )
        }
        val questionType = questionTypesById[questionId] ?: inferQuestionType(payload)
        val wireBytes = CanonicalAnswerHash.toCanonicalWireJson(questionType, payload)
            .toByteArray(Charsets.UTF_8).size
        if (wireBytes > AnswerPayload.MAX_PAYLOAD_BYTES) {
            return Result.failure(
                ApiHttpException(
                    httpCode = 413,
                    errorCode = "PAYLOAD_TOO_LARGE",
                    serverMessage = "Answer payload exceeds ${AnswerPayload.MAX_PAYLOAD_BYTES} bytes.",
                )
            )
        }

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
            terminalStatus = null,
            terminalReason = null,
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
     * Sends queued events strictly in ascending [QueuedEventEntity.sequenceNumber] order
     * (up to 50 events per OpenAPI 0.2.0-draft batch).
     *
     * Contract 0.2.0-draft rules:
     * - Stop retrying on ACCEPTED, REJECTED, LATE_REJECTED, or DUPLICATE.
     * - For DUPLICATE, apply originalStatus as the real outcome; only ACCEPTED may show "Saved on server".
     * - Resend only after SEQUENCE_GAP starting from expectedSequence.
     * - Drop from local queue every event with sequenceNumber <= lastAcceptedSequence.
     */
    suspend fun flushQueue(): Boolean = flushMutex.withLock {
        val token = cachedSessionToken ?: return@withLock false
        val initialPending = dao.getUnacknowledgedEvents()
        if (initialPending.isEmpty()) {
            _isConnected.value = true
            _lastErrorCode.value = null
            return@withLock true
        }

        _isSyncing.value = true
        try {
            while (true) {
                val pending = dao.getUnacknowledgedEvents().take(50)
                if (pending.isEmpty()) {
                    _isConnected.value = true
                    return@withLock true
                }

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
                    val batchResult = result.getOrThrow()
                    val ackById = batchResult.acks.associateBy { it.eventId }
                    var sawSequenceGap = false
                    var sawMissingAck = false
                    var sawTerminalRejection = false
                    var needsResync = false
                    var minExpectedSeq: Long? = null

                    for ((entity, _) in eventsToSend) {
                        val ack = ackById[entity.eventId]
                        when (ack?.status) {
                            AnswerAckStatus.ACCEPTED -> {
                                dao.deleteEvent(entity.eventId)
                                dao.updateAnswerTerminalState(
                                    questionId = entity.questionId,
                                    saveState = SaveState.SAVED_ON_SERVER.name,
                                    terminalStatus = null,
                                    terminalReason = null,
                                    maxSeq = entity.sequenceNumber,
                                )
                            }

                            AnswerAckStatus.REJECTED, AnswerAckStatus.LATE_REJECTED -> {
                                sawTerminalRejection = true
                                _lastErrorCode.value = "ERR-SYNC-${ack.status.name}"
                                dao.deleteEvent(entity.eventId)
                                dao.updateAnswerTerminalState(
                                    questionId = entity.questionId,
                                    saveState = SaveState.REJECTED.name,
                                    terminalStatus = ack.status.name,
                                    terminalReason = ack.reason,
                                    maxSeq = entity.sequenceNumber,
                                )
                            }

                            AnswerAckStatus.DUPLICATE -> {
                                // Stop retrying DUPLICATE; use originalStatus when present as the real outcome.
                                dao.deleteEvent(entity.eventId)
                                when (ack.originalStatus) {
                                    AnswerAckStatus.ACCEPTED -> {
                                        dao.updateAnswerTerminalState(
                                            questionId = entity.questionId,
                                            saveState = SaveState.SAVED_ON_SERVER.name,
                                            terminalStatus = null,
                                            terminalReason = null,
                                            maxSeq = entity.sequenceNumber,
                                        )
                                    }

                                    AnswerAckStatus.REJECTED, AnswerAckStatus.LATE_REJECTED -> {
                                        sawTerminalRejection = true
                                        _lastErrorCode.value = "ERR-SYNC-${ack.originalStatus.name}"
                                        dao.updateAnswerTerminalState(
                                            questionId = entity.questionId,
                                            saveState = SaveState.REJECTED.name,
                                            terminalStatus = ack.originalStatus.name,
                                            terminalReason = ack.reason,
                                            maxSeq = entity.sequenceNumber,
                                        )
                                    }

                                    else -> {
                                        // Unknown original outcome: never claim "Saved on server"; reconcile via resync.
                                        needsResync = true
                                        dao.updateAnswerSaveState(
                                            questionId = entity.questionId,
                                            saveState = SaveState.SAVED_ON_DEVICE.name,
                                            maxSeq = entity.sequenceNumber,
                                        )
                                    }
                                }
                            }

                            AnswerAckStatus.SEQUENCE_GAP -> {
                                sawSequenceGap = true
                                ack.expectedSequence?.let { exp ->
                                    minExpectedSeq = minExpectedSeq?.let { min(it, exp) } ?: exp
                                }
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

                            null -> {
                                sawMissingAck = true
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
                        }
                    }

                    // Drop every queued event with sequenceNumber <= lastAcceptedSequence (or < expectedSequence)
                    var consumedSeq = batchResult.lastAcceptedSequence
                    minExpectedSeq?.let { exp ->
                        if (exp > 1L) {
                            consumedSeq = maxOf(consumedSeq, exp - 1L)
                        }
                    }
                    if (consumedSeq > 0L) {
                        dao.pruneEventsUpToSequence(consumedSeq)
                        sequenceMutex.withLock {
                            val targetNext = consumedSeq + 1L
                            if (targetNext > cachedNextSeq) {
                                cachedNextSeq = targetNext
                                dao.updateNextSequence(cachedNextSeq)
                            }
                        }
                    }

                    consecutiveFailures = 0
                    _isConnected.value = true
                    if (!sawTerminalRejection && !sawSequenceGap && !sawMissingAck) {
                        _lastErrorCode.value = null
                    }
                    if (sawSequenceGap) {
                        resyncAfterReconnect(flushPendingAfter = false)
                        return@withLock false
                    }
                    if (needsResync) {
                        resyncAfterReconnect(flushPendingAfter = false)
                    }
                    if (sawMissingAck) {
                        return@withLock false
                    }
                    // Continue loop if more than 50 events were queued; otherwise done
                    if (dao.getUnacknowledgedEvents().isEmpty()) {
                        return@withLock true
                    }
                } else {
                    val err = result.exceptionOrNull()
                    return@withLock when {
                        err is SessionExpiredException -> {
                            _sessionExpired.value = true
                            consecutiveFailures += 1
                            _isConnected.value = false
                            _lastErrorCode.value = err.supportCode
                            resetEventsAfterFailure(eventsToSend, SaveState.NOT_CONNECTED, attemptMs)
                            false
                        }
                        err is SessionForbiddenException -> {
                            _sessionForbidden.value = true
                            consecutiveFailures += 1
                            _isConnected.value = false
                            _lastErrorCode.value = err.supportCode
                            resetEventsAfterFailure(eventsToSend, SaveState.NOT_CONNECTED, attemptMs)
                            false
                        }
                        err is TlsCertificateValidationException -> {
                            _tlsPairingRequired.value = true
                            consecutiveFailures += 1
                            _isConnected.value = false
                            _lastErrorCode.value = err.supportCode
                            resetEventsAfterFailure(eventsToSend, SaveState.NOT_CONNECTED, attemptMs)
                            false
                        }
                        err is ApiHttpException && err.httpCode == 429 -> {
                            consecutiveFailures += 1
                            serverRetryAfterMs = err.retryAfterMs
                            _isConnected.value = true
                            _lastErrorCode.value = "ERR-RATE-429"
                            resetEventsAfterFailure(eventsToSend, SaveState.SAVED_ON_DEVICE, attemptMs)
                            false
                        }
                        err is ApiHttpException && err.httpCode == 409 -> {
                            consecutiveFailures += 1
                            _isConnected.value = true
                            _lastErrorCode.value = err.errorCode
                            resetEventsAfterFailure(eventsToSend, SaveState.SAVED_ON_DEVICE, attemptMs)
                            resyncAfterReconnect(flushPendingAfter = false)
                            false
                        }
                        err is ApiHttpException && (err.httpCode == 413 || err.httpCode == 422) -> {
                            _isConnected.value = true
                            _lastErrorCode.value = err.errorCode
                            resetEventsAfterFailure(eventsToSend, SaveState.SAVED_ON_DEVICE, attemptMs)
                            true
                        }
                        else -> {
                            consecutiveFailures += 1
                            _isConnected.value = false
                            _lastErrorCode.value = "ERR-SYNC-OFFLINE"
                            resetEventsAfterFailure(eventsToSend, SaveState.NOT_CONNECTED, attemptMs)
                            false
                        }
                    }
                }
            }
            @Suppress("UNREACHABLE_CODE")
            true
        } finally {
            _isSyncing.value = false
        }
    }

    private suspend fun resetEventsAfterFailure(
        eventsToSend: List<Pair<QueuedEventEntity, AnswerEvent>>,
        saveState: SaveState,
        attemptMs: Long,
    ) {
        for ((entity, _) in eventsToSend) {
            dao.updateEventStatus(
                eventId = entity.eventId,
                status = QueuedEventStatus.PENDING.name,
                retryCount = entity.retryCount + 1,
                attemptMs = attemptMs,
            )
            dao.updateAnswerSaveState(
                questionId = entity.questionId,
                saveState = saveState.name,
                maxSeq = entity.sequenceNumber,
            )
        }
    }

    private fun inferQuestionType(payload: AnswerPayload): QuestionType = when {
        payload.textAnswer != null -> QuestionType.SHORT_ANSWER
        payload.booleanAnswer != null -> QuestionType.TRUE_FALSE
        payload.selectedOptionIds.isNotEmpty() -> QuestionType.MULTIPLE_SELECT
        else -> QuestionType.SINGLE_CHOICE
    }

    suspend fun sendHeartbeat(): Result<ExamClockSnapshot> {
        val token = cachedSessionToken ?: return Result.failure(IllegalStateException("No active session"))
        val wasDisconnected = !_isConnected.value
        val result = serverApi.sendHeartbeat(token)
        return result.fold(
            onSuccess = { hb ->
                consecutiveFailures = 0
                heartbeatRetryAfterMs = null
                _tlsPairingRequired.value = false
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
                } else {
                    flushLifecycleEvents()
                }
                reconcileHelpRequestFromHeartbeat(hb.helpRequestOpen)
                syncTeacherMessagesIfNeeded(hb.latestMessageSeq)
                Result.success(snapshot)
            },
            onFailure = { err ->
                when {
                    err is SessionExpiredException -> {
                        _sessionExpired.value = true
                        consecutiveFailures += 1
                        _isConnected.value = false
                        _lastErrorCode.value = err.supportCode
                        dao.replaceAnswerSaveState(SaveState.SAVED_ON_DEVICE.name, SaveState.NOT_CONNECTED.name)
                    }
                    err is SessionForbiddenException -> {
                        _sessionForbidden.value = true
                        consecutiveFailures += 1
                        _isConnected.value = false
                        _lastErrorCode.value = err.supportCode
                        dao.replaceAnswerSaveState(SaveState.SAVED_ON_DEVICE.name, SaveState.NOT_CONNECTED.name)
                    }
                    err is TlsCertificateValidationException -> {
                        _tlsPairingRequired.value = true
                        consecutiveFailures += 1
                        _isConnected.value = false
                        _lastErrorCode.value = err.supportCode
                        dao.replaceAnswerSaveState(SaveState.SAVED_ON_DEVICE.name, SaveState.NOT_CONNECTED.name)
                    }
                    err is ApiHttpException && err.httpCode == 429 -> {
                        consecutiveFailures += 1
                        heartbeatRetryAfterMs = (err.retryAfterMs ?: computeBackoffMs(consecutiveFailures, applyJitter = false))
                            .coerceAtLeast(1000L)
                        _isConnected.value = true
                        _lastErrorCode.value = "ERR-RATE-429"
                    }
                    else -> {
                        consecutiveFailures += 1
                        _isConnected.value = false
                        _lastErrorCode.value = "ERR-HB-OFFLINE"
                        dao.replaceAnswerSaveState(SaveState.SAVED_ON_DEVICE.name, SaveState.NOT_CONNECTED.name)
                    }
                }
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
                sequenceMutex.withLock {
                    val targetNext = response.highestSequenceAcked + 1L
                    if (targetNext > cachedNextSeq) {
                        cachedNextSeq = targetNext
                        dao.updateNextSequence(cachedNextSeq)
                    }
                }
                // Drop from the local queue every event with sequenceNumber <= lastAcceptedSequence
                if (response.highestSequenceAcked > 0L) {
                    dao.pruneEventsUpToSequence(response.highestSequenceAcked)
                }
                val unackedAfterPrune = dao.getUnacknowledgedEvents()
                for (event in unackedAfterPrune) {
                    if (event.eventId in response.acknowledgedEventIds) {
                        dao.deleteEvent(event.eventId)
                    }
                }

                val remainingUnackedQuestionIds = dao.getUnacknowledgedEvents().map { it.questionId }.toSet()
                val existingAnswersByQuestion = dao.getAnswersSnapshot().associateBy { it.questionId }
                val session = dao.getSession()
                val activeExamId = session?.examId.orEmpty()
                val activeSessionId = session?.sessionId.orEmpty()
                for (accepted in response.acceptedAnswers) {
                    if (accepted.questionId in remainingUnackedQuestionIds) continue
                    val existing = existingAnswersByQuestion[accepted.questionId]
                    if (existing != null && existing.latestSequenceNumber > response.highestSequenceAcked) {
                        continue
                    }
                    // Preserve a terminal REJECTED/LATE_REJECTED warning on the student's latest edit
                    // unless a newer sequence was consumed on the server.
                    val existingIsTerminalRejected = existing != null &&
                        (existing.terminalStatus == AnswerAckStatus.REJECTED.name ||
                            existing.terminalStatus == AnswerAckStatus.LATE_REJECTED.name)
                    if (existingIsTerminalRejected && existing.latestSequenceNumber >= response.highestSequenceAcked) {
                        continue
                    }
                    val encryptedPayload = runCatching {
                        crypto.encrypt(JsonSerialization.toJson(accepted.payload))
                    }.getOrNull() ?: continue
                    dao.upsertAnswer(
                        LocalAnswerEntity(
                            questionId = accepted.questionId,
                            examId = existing?.examId ?: activeExamId,
                            sessionId = existing?.sessionId ?: activeSessionId,
                            encryptedPayload = encryptedPayload,
                            latestSequenceNumber = response.highestSequenceAcked.coerceAtLeast(
                                existing?.latestSequenceNumber ?: 0L
                            ),
                            updatedAtMs = accepted.updatedAtMs,
                            saveState = SaveState.SAVED_ON_SERVER.name,
                            terminalStatus = null,
                            terminalReason = null,
                        )
                    )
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
                _tlsPairingRequired.value = false
                _isConnected.value = true

                if (response.submission is SubmissionResult.Confirmed) {
                    val confirmed = response.submission
                    _confirmedReceipt.value = confirmed.receipt
                    _submissionState.value = PersistedSubmissionState.SUBMITTED
                    persistReceiptSafely(confirmed.receipt)
                    cachedLastShownMessageSeq = 0L
                    dao.wipeExamDataAfterSubmission()
                    cachedSessionToken = null
                } else {
                    flushLifecycleEvents()
                    if (flushPendingAfter) {
                        flushQueue()
                        flushPendingHelpRequest()
                    }
                    syncHelpRequestStatus()
                    syncTeacherMessagesIfNeeded(response.heartbeat.latestMessageSeq)
                }
                Result.success(snapshot)
            },
            onFailure = { err ->
                when {
                    err is SessionExpiredException -> {
                        _sessionExpired.value = true
                        _isConnected.value = false
                    }
                    err is SessionForbiddenException -> {
                        _sessionForbidden.value = true
                        _isConnected.value = false
                    }
                    err is TlsCertificateValidationException -> {
                        _tlsPairingRequired.value = true
                        _isConnected.value = false
                        _lastErrorCode.value = err.supportCode
                    }
                    err is ApiHttpException && err.httpCode == 429 -> {
                        serverRetryAfterMs = err.retryAfterMs
                        _isConnected.value = true
                        _lastErrorCode.value = "ERR-RATE-429"
                    }
                    else -> {
                        _isConnected.value = false
                    }
                }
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

        val wasPending = session.submissionState == PersistedSubmissionState.SUBMISSION_PENDING.name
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
        val subReq = SubmissionRequest(
            examId = session.examId,
            sessionId = session.sessionId,
            idempotencyKey = idempotencyKey,
            finalSequenceNumber = finalSeq,
            serverFinalized = serverFinalized,
        )
        // On drop recovery (SUBMISSION_PENDING), poll GET /v1/submission first before re-posting
        val result = if (wasPending && !serverFinalized) {
            val polled = serverApi.pollSubmissionStatus(token, subReq)
            when (polled) {
                is SubmissionResult.Confirmed,
                is SubmissionResult.VerificationFailed,
                -> polled
                is SubmissionResult.ServerRejected -> {
                    if (polled.supportCode == "ERR-AUTH-EXPIRED" || polled.supportCode == "ERR-AUTH-FORBIDDEN") {
                        polled
                    } else {
                        serverApi.submitExam(token, subReq)
                    }
                }
                is SubmissionResult.PendingConnection -> {
                    if (polled.supportCode == "ERR-SUB-PENDING") {
                        serverApi.submitExam(token, subReq)
                    } else {
                        polled
                    }
                }
            }
        } else {
            serverApi.submitExam(token, subReq)
        }

        when (result) {
            is SubmissionResult.Confirmed -> {
                _confirmedReceipt.value = result.receipt
                _submissionState.value = PersistedSubmissionState.SUBMITTED
                persistReceiptSafely(result.receipt)
                cachedLastShownMessageSeq = 0L
                dao.wipeExamDataAfterSubmission()
                cachedSessionToken = null
            }

            is SubmissionResult.PendingConnection -> {
                when (result.supportCode) {
                    "ERR-TLS-02" -> {
                        _tlsPairingRequired.value = true
                        _isConnected.value = false
                        _lastErrorCode.value = "ERR-TLS-02"
                    }
                    "ERR-RATE-429" -> {
                        serverRetryAfterMs = result.retryAfterMs
                        _isConnected.value = true
                        _lastErrorCode.value = "ERR-RATE-429"
                    }
                    else -> {
                        _isConnected.value = false
                    }
                }
                _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
                dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            }

            is SubmissionResult.VerificationFailed -> {
                _submissionState.value = PersistedSubmissionState.SUBMISSION_PENDING
                dao.updateSubmissionState(PersistedSubmissionState.SUBMISSION_PENDING.name, idempotencyKey)
            }

            is SubmissionResult.ServerRejected -> {
                when (result.supportCode) {
                    "ERR-AUTH-EXPIRED" -> _sessionExpired.value = true
                    "ERR-AUTH-FORBIDDEN" -> _sessionForbidden.value = true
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
        val currentStatus = serverClock.currentSnapshot().examStatus
        if (currentStatus != ExamStatus.ACTIVE) {
            return Result.failure(
                ApiHttpException(
                    httpCode = 409,
                    errorCode = "EXAM_${currentStatus.name}",
                    serverMessage = "Exam assets are available only while the exam is ACTIVE.",
                )
            )
        }
        return serverApi.fetchAssetBytes(token, assetId).onFailure { err ->
            when (err) {
                is SessionExpiredException -> _sessionExpired.value = true
                is SessionForbiddenException -> _sessionForbidden.value = true
                is TlsCertificateValidationException -> _tlsPairingRequired.value = true
            }
        }
    }

    suspend fun clearExpiredSessionTokenOnly() {
        cachedSessionToken = null
        _sessionExpired.value = false
        _sessionForbidden.value = false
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

    suspend fun reportObservableEvent(
        type: ObservableEventType,
        detail: String? = null,
        durationMs: Long? = null,
    ) {
        val eventId = UUID.randomUUID().toString()
        val now = timeProviderMs()
        dao.insertLifecycleEvent(
            QueuedLifecycleEventEntity(
                eventId = eventId,
                type = type.name,
                clientTimestampMs = now,
                durationMs = durationMs,
                sent = false,
            )
        )
        flushLifecycleEvents()
    }

    suspend fun flushLifecycleEvents(): Boolean {
        val token = cachedSessionToken ?: return false
        val nowMs = timeProviderMs()
        if (nowMs < lifecycleCooldownUntilMs) return false
        val unsent = dao.getUnsentLifecycleEvents()
        if (unsent.isEmpty()) return true
        val mapped = unsent.mapNotNull { entity ->
            val type = runCatching { ObservableEventType.valueOf(entity.type) }.getOrNull()
                ?: return@mapNotNull null
            ObservableEvent(
                eventId = entity.eventId,
                type = type,
                clientTimestampMs = entity.clientTimestampMs,
                durationMs = entity.durationMs,
            )
        }
        if (mapped.isEmpty()) return true
        val result = serverApi.reportObservableEventBatch(token, mapped)
        return if (result.isSuccess) {
            lifecycleCooldownUntilMs = 0L
            dao.markLifecycleEventsSent(mapped.map { it.eventId })
            true
        } else {
            val err = result.exceptionOrNull()
            when {
                err is SessionExpiredException -> _sessionExpired.value = true
                err is SessionForbiddenException -> _sessionForbidden.value = true
                err is TlsCertificateValidationException -> _tlsPairingRequired.value = true
                err is ApiHttpException && err.httpCode == 429 -> {
                    val waitMs = (err.retryAfterMs ?: 15_000L).coerceAtLeast(1000L)
                    lifecycleCooldownUntilMs = nowMs + waitMs
                }
            }
            false
        }
    }

    suspend fun toggleQuestionFlag(questionId: String) {
        val existing = dao.getQuestionFlag(questionId)
        if (existing?.flagged == true) {
            dao.deleteQuestionFlag(questionId)
        } else {
            dao.upsertQuestionFlag(QuestionFlagEntity(questionId = questionId, flagged = true))
        }
    }

    suspend fun requestHelp(kind: HelpRequestKind): HelpRequestSubmitResult = helpMutex.withLock {
        val token = cachedSessionToken ?: return@withLock HelpRequestSubmitResult.Unauthorized
        val previous = dao.getHelpRequest()
        if (previous?.status == HelpRequestStatus.OPEN.name) {
            return@withLock HelpRequestSubmitResult.ActiveOrResolved(previous.toModel())
        }

        val requestId = if (previous?.status == HelpRequestStatus.PENDING_SEND.name) {
            previous.requestId
        } else {
            UUID.randomUUID().toString()
        }
        val now = timeProviderMs()
        val pendingEntity = HelpRequestEntity(
            id = 1,
            requestId = requestId,
            kind = kind.name,
            status = HelpRequestStatus.PENDING_SEND.name,
            createdAtMs = previous?.takeIf { it.status == HelpRequestStatus.PENDING_SEND.name }?.createdAtMs ?: now,
            resolvedAtMs = null,
            cooldownUntilMs = 0L,
        )
        dao.upsertHelpRequest(pendingEntity)

        return@withLock sendHelpRequestLocked(
            token = token,
            requestId = requestId,
            kind = kind,
            previousBeforeAttempt = previous,
            nowMs = now,
        )
    }

    suspend fun flushPendingHelpRequest(): HelpRequestSubmitResult? = helpMutex.withLock {
        val token = cachedSessionToken ?: return@withLock null
        val existing = dao.getHelpRequest() ?: return@withLock null
        if (existing.status != HelpRequestStatus.PENDING_SEND.name) return@withLock null
        val kind = runCatching { HelpRequestKind.valueOf(existing.kind) }
            .getOrDefault(HelpRequestKind.NEED_HELP)
        sendHelpRequestLocked(
            token = token,
            requestId = existing.requestId,
            kind = kind,
            previousBeforeAttempt = existing,
            nowMs = timeProviderMs(),
        )
    }

    private suspend fun sendHelpRequestLocked(
        token: String,
        requestId: String,
        kind: HelpRequestKind,
        previousBeforeAttempt: HelpRequestEntity?,
        nowMs: Long,
    ): HelpRequestSubmitResult {
        return when (val result = serverApi.submitHelpRequest(token, requestId, kind)) {
            is HelpRequestSubmitResult.ActiveOrResolved -> {
                _isConnected.value = true
                dao.upsertHelpRequest(result.record.toEntity())
                result
            }
            HelpRequestSubmitResult.NetworkUnavailable -> {
                _isConnected.value = false
                result
            }
            HelpRequestSubmitResult.TlsError -> {
                _tlsPairingRequired.value = true
                _isConnected.value = false
                result
            }
            is HelpRequestSubmitResult.RateLimited -> {
                val cooldownMs = result.retryAfterMs?.coerceAtLeast(1000L) ?: 30_000L
                val restored = if (previousBeforeAttempt != null &&
                    previousBeforeAttempt.status != HelpRequestStatus.PENDING_SEND.name
                ) {
                    previousBeforeAttempt.copy(cooldownUntilMs = nowMs + cooldownMs)
                } else {
                    HelpRequestEntity(
                        id = 1,
                        requestId = requestId,
                        kind = kind.name,
                        status = HelpRequestStatus.RESOLVED.name,
                        createdAtMs = nowMs,
                        resolvedAtMs = nowMs,
                        cooldownUntilMs = nowMs + cooldownMs,
                    )
                }
                dao.upsertHelpRequest(restored)
                result
            }
            HelpRequestSubmitResult.Unauthorized -> {
                restoreOrClearHelpAfterRejectedAttempt(previousBeforeAttempt)
                _sessionExpired.value = true
                result
            }
            HelpRequestSubmitResult.Forbidden -> {
                restoreOrClearHelpAfterRejectedAttempt(previousBeforeAttempt)
                _sessionForbidden.value = true
                result
            }
            is HelpRequestSubmitResult.Rejected -> {
                restoreOrClearHelpAfterRejectedAttempt(previousBeforeAttempt)
                result
            }
        }
    }

    private suspend fun restoreOrClearHelpAfterRejectedAttempt(previous: HelpRequestEntity?) {
        if (previous != null && previous.status != HelpRequestStatus.PENDING_SEND.name) {
            dao.upsertHelpRequest(previous)
        } else if (previous == null) {
            dao.clearHelpRequests()
        }
    }

    suspend fun syncHelpRequestStatus(): Result<HelpRequestRecord?> = helpMutex.withLock {
        val token = cachedSessionToken ?: return@withLock Result.failure(IllegalStateException("No active session"))
        val nowMs = timeProviderMs()
        if (nowMs < helpSyncCooldownUntilMs) {
            return@withLock Result.failure(
                ApiHttpException(
                    httpCode = 429,
                    errorCode = "RATE_LIMITED",
                    serverMessage = "Help status sync rate-limited",
                    retryable = true,
                    retryAfterMs = (helpSyncCooldownUntilMs - nowMs).coerceAtLeast(1000L),
                )
            )
        }
        val res = serverApi.getLatestHelpRequest(token)
        res.onSuccess { record ->
            helpSyncCooldownUntilMs = 0L
            val existing = dao.getHelpRequest()
            if (record != null) {
                if (existing?.status != HelpRequestStatus.PENDING_SEND.name || record.status == HelpRequestStatus.OPEN) {
                    dao.upsertHelpRequest(record.toEntity())
                }
            } else if (existing?.status == HelpRequestStatus.OPEN.name) {
                dao.upsertHelpRequest(
                    existing.copy(
                        status = HelpRequestStatus.RESOLVED.name,
                        resolvedAtMs = existing.resolvedAtMs ?: timeProviderMs(),
                    )
                )
            }
        }.onFailure { err ->
            when {
                err is SessionExpiredException -> _sessionExpired.value = true
                err is SessionForbiddenException -> _sessionForbidden.value = true
                err is TlsCertificateValidationException -> _tlsPairingRequired.value = true
                err is ApiHttpException && err.httpCode == 429 -> {
                    val waitMs = (err.retryAfterMs ?: 15_000L).coerceAtLeast(1000L)
                    helpSyncCooldownUntilMs = nowMs + waitMs
                }
            }
        }
        res
    }

    private suspend fun reconcileHelpRequestFromHeartbeat(helpRequestOpen: Boolean) {
        val existing = helpMutex.withLock { dao.getHelpRequest() }
        if (existing?.status == HelpRequestStatus.PENDING_SEND.name) {
            flushPendingHelpRequest()
            return
        }
        if (helpRequestOpen) {
            if (existing?.status != HelpRequestStatus.OPEN.name) {
                syncHelpRequestStatus()
            }
        } else if (existing?.status == HelpRequestStatus.OPEN.name) {
            helpMutex.withLock {
                val current = dao.getHelpRequest()
                if (current?.status == HelpRequestStatus.OPEN.name) {
                    dao.upsertHelpRequest(
                        current.copy(
                            status = HelpRequestStatus.RESOLVED.name,
                            resolvedAtMs = current.resolvedAtMs ?: timeProviderMs(),
                        )
                    )
                }
            }
        }
    }

    suspend fun syncTeacherMessagesIfNeeded(serverLatestSeq: Long? = null): Result<Int> {
        var addedCount = 0
        val res: Result<Int> = messagesMutex.withLock {
            val token = cachedSessionToken ?: return@withLock Result.failure(IllegalStateException("No active session"))
            val session = dao.getSession()
            if (session == null || !session.identityConfirmed) {
                return@withLock Result.success(0)
            }
            val nowMs = timeProviderMs()
            if (nowMs < messagesCooldownUntilMs) {
                return@withLock Result.failure(
                    ApiHttpException(
                        httpCode = 429,
                        errorCode = "RATE_LIMITED",
                        serverMessage = "Teacher message sync rate-limited",
                        retryable = true,
                        retryAfterMs = (messagesCooldownUntilMs - nowMs).coerceAtLeast(1000L),
                    )
                )
            }
            var lastShown = maxOf(cachedLastShownMessageSeq, session.lastShownMessageSeq)
            if (serverLatestSeq != null && serverLatestSeq <= lastShown) {
                return@withLock Result.success(0)
            }

            var guardPages = 0
            while (guardPages < 50) {
                guardPages += 1
                val pageResult = serverApi.fetchMessages(token, afterSeq = lastShown)
                val page = pageResult.getOrElse { err ->
                    when {
                        err is SessionExpiredException -> _sessionExpired.value = true
                        err is SessionForbiddenException -> _sessionForbidden.value = true
                        err is TlsCertificateValidationException -> _tlsPairingRequired.value = true
                        err is ApiHttpException && err.httpCode == 429 -> {
                            val waitMs = (err.retryAfterMs ?: 15_000L).coerceAtLeast(1000L)
                            messagesCooldownUntilMs = timeProviderMs() + waitMs
                        }
                    }
                    return@withLock Result.failure(err)
                }
                messagesCooldownUntilMs = 0L

                val unseen = page.messages
                    .filter { it.messageSeq > lastShown }
                    .sortedBy { it.messageSeq }
                val entities = unseen.map { msg ->
                    TeacherMessageEntity(
                        messageSeq = msg.messageSeq,
                        text = msg.text,
                        severity = msg.severity.name,
                        sentAtMs = msg.sentAtMs,
                        bannerDismissed = false,
                    )
                }
                val maxUnseenSeq = unseen.maxOfOrNull { it.messageSeq } ?: lastShown
                val updatedLastShown = if (!page.hasMore) {
                    maxOf(lastShown, maxUnseenSeq, page.latestMessageSeq)
                } else {
                    maxOf(lastShown, maxUnseenSeq)
                }
                dao.persistNewTeacherMessages(entities, updatedLastShown)
                cachedLastShownMessageSeq = updatedLastShown
                addedCount += entities.size

                if (!page.hasMore || updatedLastShown <= lastShown) {
                    break
                }
                lastShown = updatedLastShown
            }
            Result.success(addedCount)
        }
        return res
    }

    suspend fun onLiveTeacherMessage(message: TeacherMessage) {
        var needsCatchUp = false
        messagesMutex.withLock {
            val session = dao.getSession() ?: return@withLock
            if (!session.identityConfirmed) return@withLock
            val currentLastShown = maxOf(cachedLastShownMessageSeq, session.lastShownMessageSeq)
            if (message.messageSeq <= currentLastShown) {
                return@withLock
            }
            if (message.messageSeq == currentLastShown + 1L) {
                dao.persistNewTeacherMessages(
                    messages = listOf(
                        TeacherMessageEntity(
                            messageSeq = message.messageSeq,
                            text = message.text,
                            severity = message.severity.name,
                            sentAtMs = message.sentAtMs,
                            bannerDismissed = false,
                        )
                    ),
                    newLastShownSeq = message.messageSeq,
                )
                cachedLastShownMessageSeq = message.messageSeq
            } else {
                needsCatchUp = true
            }
        }
        if (needsCatchUp) {
            syncTeacherMessagesIfNeeded(message.messageSeq)
        }
    }

    suspend fun dismissMessageBanner(messageSeq: Long) {
        dao.markMessageBannerDismissed(messageSeq)
    }

    private fun HelpRequestEntity.toModel(): HelpRequestRecord =
        HelpRequestRecord(
            requestId = requestId,
            kind = runCatching { HelpRequestKind.valueOf(kind) }
                .getOrDefault(HelpRequestKind.NEED_HELP),
            status = runCatching { HelpRequestStatus.valueOf(status) }
                .getOrDefault(HelpRequestStatus.RESOLVED),
            createdAtMs = createdAtMs,
            resolvedAtMs = resolvedAtMs,
            cooldownUntilMs = cooldownUntilMs,
        )

    private fun HelpRequestRecord.toEntity(): HelpRequestEntity =
        HelpRequestEntity(
            id = 1,
            requestId = requestId,
            kind = kind.name,
            status = status.name,
            createdAtMs = createdAtMs,
            resolvedAtMs = resolvedAtMs,
            cooldownUntilMs = cooldownUntilMs,
        )

    suspend fun clearAfterDismissingReceipt() {
        _confirmedReceipt.value = null
        _submissionState.value = PersistedSubmissionState.NOT_SUBMITTED
        cachedSessionToken = null
        cachedLastShownMessageSeq = 0L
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
