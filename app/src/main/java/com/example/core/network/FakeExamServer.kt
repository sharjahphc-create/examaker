package com.example.core.network

import com.example.core.model.AcceptedServerAnswer
import com.example.core.model.AnswerAck
import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerBatchResult
import com.example.core.model.AnswerEvent
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.HeartbeatResponse
import com.example.core.model.HelpRequestKind
import com.example.core.model.HelpRequestRecord
import com.example.core.model.HelpRequestStatus
import com.example.core.model.HelpRequestSubmitResult
import com.example.core.model.JsonSerialization
import com.example.core.model.MessagesPage
import com.example.core.model.ObservableEvent
import com.example.core.model.Question
import com.example.core.model.QuestionOption
import com.example.core.model.QuestionType
import com.example.core.model.ReceiptVerificationStatus
import com.example.core.model.ResyncResponse
import com.example.core.model.ServerConnectionResult
import com.example.core.model.SessionExpiredException
import com.example.core.model.SessionForbiddenException
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.model.TeacherMessage
import com.example.core.model.TeacherMessageSeverity
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException
import java.security.MessageDigest
import java.util.UUID

data class FakeServerConfig(
    val isOffline: Boolean = false,
    val dropOnSubmit: Boolean = false,
    val simulateDuplicateAcks: Boolean = false,
    val simulateWrongCertificate: Boolean = false,
    val simulateIncompatibleVersion: Boolean = false,
    val artificialDelayMs: Long = 200L,
    val examStatus: ExamStatus = ExamStatus.ACTIVE,
    val extensionMinutes: Int = 0,
    val isPracticeMode: Boolean = false,
    val forceFlagSecureFailure: Boolean = false,
    val useDemoFastHeartbeat: Boolean = false,
    val rejectedQuestionIds: Set<String> = emptySet(),
    val lateRejectedQuestionIds: Set<String> = emptySet(),
    val simulateLateRejectAll: Boolean = false,
    val simulateForbiddenToken: Boolean = false,
    val helpRateLimitCooldownMs: Long = 30_000L,
    val simulateHelpRateLimited: Boolean = false,
    val simulateMessagesError: Boolean = false,
    val messagesPageSize: Int = 50,
)

private data class FakeRosterRecord(
    val studentId: String,
    val pin: String,
    val displayName: String,
)

private data class FakeSession(
    val studentId: String,
    val displayName: String,
    val sessionId: String,
    val token: String,
    var confirmed: Boolean = false,
)

/**
 * In-app FakeExamServer for Milestone 1 development and unit testing.
 * Contains NO answer keys and NO grading logic.
 * Never logs student PINs or session tokens.
 */
class FakeExamServer(
    private val certificatePinVerifier: CertificatePinVerifier = TodoStubCertificatePinVerifier(),
    private val timeProviderMs: () -> Long = { System.currentTimeMillis() },
) : ExamServerApi {

    companion object {
        const val CLIENT_API_VERSION = 1
        const val MIN_SERVER_API_VERSION = 1
        const val SERVER_API_VERSION = 1
        const val MIN_CLIENT_API_VERSION = 1

        // 64 lowercase hex SPKI SHA-256 fingerprint (DECISIONS.md Q2)
        const val EXPECTED_FINGERPRINT =
            "9f8a4c21e7b0d356a18c44f9027b6e3d112233445566778899aabbccddeeff00"
        const val MISMATCHED_FINGERPRINT =
            "0000dead1111beef2222cafe3333babe00001111222233334444555566667777"
        const val SAMPLE_PUBLIC_KEY_B64U = "dGVzdC1lZDI1NTE5LXB1YmxpYy1rZXktbWlsZXN0b25lLTE"
        const val SAMPLE_JOIN_CODE = "BIO-101"
        const val SAMPLE_QR_PAYLOAD =
            "exammaker://join?v=1&host=192.168.1.40&port=8443&code=BIO-101&fp=$EXPECTED_FINGERPRINT&pk=$SAMPLE_PUBLIC_KEY_B64U"
    }

    private val mutex = Mutex()
    private val _config = MutableStateFlow(FakeServerConfig())
    val config: StateFlow<FakeServerConfig> = _config.asStateFlow()

    private val roster = listOf(
        FakeRosterRecord("S1001", "1234", "Sara Ahmed"),
        FakeRosterRecord("S1002", "5678", "Omar Khaled"),
        FakeRosterRecord("S1003", "2468", "Lina Haddad"),
    )

    private val sessionsByToken = mutableMapOf<String, FakeSession>()
    private val lockedStudentIds = mutableSetOf<String>()
    private val acceptedEvents = linkedMapOf<String, AnswerEvent>()
    private val eventOutcomes = linkedMapOf<String, AnswerAckStatus>()
    private val latestByQuestion = mutableMapOf<String, Pair<Long, AnswerPayload>>()
    private val receiptsByIdempotencyKey = mutableMapOf<String, SubmissionReceipt>()
    private val notMeAlerts = mutableListOf<String>()
    private val observableEvents = mutableListOf<ObservableEvent>()
    private val helpRequestsById = linkedMapOf<String, HelpRequestRecord>()
    private var currentOpenHelpRequest: HelpRequestRecord? = null
    private var latestHelpRequest: HelpRequestRecord? = null
    private var lastNewHelpRequestCreatedAtMs: Long? = null
    private val teacherMessages = mutableListOf<TeacherMessage>()
    private var nextMessageSeq: Long = 1L
    @Volatile
    private var lastAcceptedSequence: Long = 0L
    @Volatile
    var pollSubmissionCallCount: Int = 0
        private set
    @Volatile
    var submitExamCallCount: Int = 0
        private set
    @Volatile
    var helpRequestPostCount: Int = 0
        private set

    private var baseDeadlineEpochMs: Long = timeProviderMs() + 45 * 60_000L

    private val sampleQuestions = listOf(
        Question(
            id = "q_1",
            prompt = "Which organelle is primarily responsible for ATP synthesis in eukaryotic cells?",
            type = QuestionType.SINGLE_CHOICE,
            options = listOf(
                QuestionOption("a", "Golgi apparatus"),
                QuestionOption("b", "Mitochondrion"),
                QuestionOption("c", "Lysosome"),
                QuestionOption("d", "Smooth endoplasmic reticulum"),
            ),
        ),
        Question(
            id = "q_2",
            prompt = "Select all factors that directly affect enzyme catalytic rate.",
            type = QuestionType.MULTIPLE_SELECT,
            options = listOf(
                QuestionOption("a", "Ambient temperature"),
                QuestionOption("b", "Solution pH"),
                QuestionOption("c", "Substrate concentration"),
                QuestionOption("d", "Cell wall pigment color"),
            ),
        ),
        Question(
            id = "q_3",
            prompt = "DNA replication proceeds semi-conservatively, producing helices with one original strand and one new strand.",
            type = QuestionType.TRUE_FALSE,
        ),
        Question(
            id = "q_4",
            prompt = "In one or two sentences, explain why local buffering keeps blood pH stable during exercise.",
            type = QuestionType.SHORT_ANSWER,
        ),
    )

    fun updateConfig(transform: (FakeServerConfig) -> FakeServerConfig) {
        _config.update(transform)
        if (_config.value.examStatus == ExamStatus.ENDED) {
            resolveOpenHelpRequestNonBlocking()
        }
    }

    fun extendTimeMinutes(minutes: Int) {
        _config.update { it.copy(extensionMinutes = it.extensionMinutes + minutes) }
    }

    fun unlockAllStudentsForDemo() {
        lockedStudentIds.clear()
    }

    fun getAcceptedEventCount(): Int = acceptedEvents.size

    fun getLastAcceptedSequence(): Long = lastAcceptedSequence

    fun seedConsumedSequenceForTest(seq: Long) {
        lastAcceptedSequence = maxOf(lastAcceptedSequence, seq)
    }

    fun seedEventOutcomeForTest(eventId: String, status: AnswerAckStatus, seq: Long) {
        eventOutcomes[eventId] = status
        lastAcceptedSequence = maxOf(lastAcceptedSequence, seq)
    }

    suspend fun resolveHelpRequestForTest(): HelpRequestRecord? = mutex.withLock {
        val open = currentOpenHelpRequest ?: return@withLock null
        val resolved = open.copy(
            status = HelpRequestStatus.RESOLVED,
            resolvedAtMs = timeProviderMs(),
        )
        helpRequestsById[resolved.requestId] = resolved
        currentOpenHelpRequest = null
        latestHelpRequest = resolved
        resolved
    }

    private fun resolveOpenHelpRequestNonBlocking() {
        if (!mutex.tryLock()) return
        try {
            val open = currentOpenHelpRequest ?: return
            val resolved = open.copy(
                status = HelpRequestStatus.RESOLVED,
                resolvedAtMs = timeProviderMs(),
            )
            helpRequestsById[resolved.requestId] = resolved
            currentOpenHelpRequest = null
            latestHelpRequest = resolved
        } finally {
            mutex.unlock()
        }
    }

    suspend fun sendTeacherMessageForTest(
        text: String,
        severity: TeacherMessageSeverity = TeacherMessageSeverity.INFO,
        explicitSeq: Long? = null,
    ): TeacherMessage = mutex.withLock {
        val seq = explicitSeq ?: nextMessageSeq
        nextMessageSeq = maxOf(nextMessageSeq, seq + 1L)
        val message = TeacherMessage(
            messageSeq = seq,
            text = text.take(280),
            severity = severity,
            sentAtMs = timeProviderMs(),
            bannerDismissed = false,
        )
        teacherMessages.add(message)
        message
    }

    fun getLatestAnswerForQuestion(questionId: String): AnswerPayload? =
        latestByQuestion[questionId]?.second

    fun getNotMeAlertsCount(): Int = notMeAlerts.size

    fun isStudentLocked(studentId: String): Boolean =
        lockedStudentIds.contains(studentId.trim().uppercase())

    fun getObservableEventsSnapshot(): List<ObservableEvent> = observableEvents.toList()

    fun hasOpenHelpRequestForTest(): Boolean = currentOpenHelpRequest != null

    override suspend fun connectAndCheckVersion(
        endpoint: ExamServerEndpoint,
        clientApiVersion: Int,
    ): ServerConnectionResult {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline) {
            return ServerConnectionResult.NetworkError(
                supportCode = "ERR-NET-01",
                detail = "Server unreachable",
            )
        }

        val presentedFp = if (currentConfig.simulateWrongCertificate) {
            MISMATCHED_FINGERPRINT
        } else {
            EXPECTED_FINGERPRINT
        }

        if (certificatePinVerifier.verifyFingerprint(endpoint, presentedFp) is CertificatePinResult.Mismatch) {
            return ServerConnectionResult.CertificateMismatch(supportCode = "ERR-TLS-02")
        }

        val serverApiVersion = SERVER_API_VERSION
        val minClientApiVersion = if (currentConfig.simulateIncompatibleVersion) {
            clientApiVersion + 1
        } else {
            MIN_CLIENT_API_VERSION
        }

        // Compatibility check per DECISIONS.md Q4
        val compatible = clientApiVersion >= minClientApiVersion &&
            serverApiVersion >= MIN_SERVER_API_VERSION
        if (!compatible) {
            return ServerConnectionResult.VersionIncompatible(supportCode = "ERR-VER-03")
        }

        val verificationCode = VerificationCodeGenerator.compute(endpoint.joinCode, presentedFp)

        return ServerConnectionResult.Connected(
            serverName = "Room 204 Server (${endpoint.host}:${endpoint.port})",
            verificationCode = verificationCode,
            apiVersion = serverApiVersion,
            minClientApiVersion = minClientApiVersion,
            examTitle = if (currentConfig.isPracticeMode) {
                "Biology Midterm (Practice)"
            } else {
                "Biology 101 Midterm Exam"
            },
            isPracticeMode = currentConfig.isPracticeMode,
            requiresVerificationConfirmation = !endpoint.joinedViaQr,
            receiptPublicKeyBase64Url = SAMPLE_PUBLIC_KEY_B64U,
        )
    }

    override suspend fun login(
        endpoint: ExamServerEndpoint,
        studentId: String,
        pin: String,
    ): StudentLoginResult {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline) {
            return StudentLoginResult.NetworkError(supportCode = "ERR-NET-04")
        }

        val normalizedId = studentId.trim().uppercase()
        mutex.withLock {
            if (lockedStudentIds.contains(normalizedId)) {
                return@withLock StudentLoginResult.AccountLocked(supportCode = "ERR-AUTH-LOCKED")
            }

            val match = roster.firstOrNull {
                it.studentId.equals(normalizedId, ignoreCase = true) && it.pin == pin.trim()
            } ?: return@withLock StudentLoginResult.InvalidCredentials(supportCode = "ERR-AUTH-05")

            val token = "sess_tok_${UUID.randomUUID()}"
            val sessionId = "sess_${match.studentId}_${UUID.randomUUID().toString().take(8)}"
            sessionsByToken[token] = FakeSession(
                studentId = match.studentId,
                displayName = match.displayName,
                sessionId = sessionId,
                token = token,
            )

            StudentLoginResult.RosterMatch(
                studentId = match.studentId,
                displayName = match.displayName,
                sessionToken = token,
                sessionId = sessionId,
                examId = "exam_bio_101",
            )
        }.let { return it }
    }

    override suspend fun confirmIdentity(sessionToken: String, confirmed: Boolean): Boolean {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline) return false
        if (currentConfig.simulateForbiddenToken) throw SessionForbiddenException()

        return mutex.withLock {
            val session = sessionsByToken[sessionToken] ?: return@withLock false
            if (confirmed) {
                session.confirmed = true
                true
            } else {
                // DECISIONS.md Q5: invalidate session and lock student_id until teacher clears alert
                notMeAlerts.add(session.studentId)
                lockedStudentIds.add(session.studentId.uppercase())
                sessionsByToken.remove(sessionToken)
                true
            }
        }
    }

    override suspend fun fetchExam(sessionToken: String): Result<ExamPackage> {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline) return Result.failure(IOException("Offline"))
        if (currentConfig.simulateForbiddenToken) return Result.failure(SessionForbiddenException())

        return mutex.withLock {
            val session = sessionsByToken[sessionToken]
                ?: return@withLock Result.failure(IllegalStateException("ERR-AUTH-06"))
            val now = timeProviderMs()
            Result.success(
                ExamPackage(
                    examId = "exam_bio_101",
                    sessionId = session.sessionId,
                    title = if (currentConfig.isPracticeMode) {
                        "Biology Midterm (Practice)"
                    } else {
                        "Biology 101 Midterm Exam"
                    },
                    isPracticeMode = currentConfig.isPracticeMode,
                    questions = sampleQuestions,
                    serverTimeMs = now,
                    deadlineEpochMs = baseDeadlineEpochMs + (currentConfig.extensionMinutes * 60_000L),
                    extensionMinutes = currentConfig.extensionMinutes,
                    examStatus = currentConfig.examStatus,
                )
            )
        }
    }

    override suspend fun sendHeartbeat(sessionToken: String): Result<HeartbeatResponse> {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs / 2)
        if (currentConfig.isOffline) return Result.failure(IOException("Offline"))
        if (currentConfig.simulateForbiddenToken) return Result.failure(SessionForbiddenException())

        return mutex.withLock {
            if (!sessionsByToken.containsKey(sessionToken)) {
                return@withLock Result.failure(IllegalStateException("ERR-AUTH-07"))
            }
            Result.success(currentHeartbeatLocked(currentConfig))
        }
    }

    override suspend fun submitAnswerEvent(
        sessionToken: String,
        event: AnswerEvent,
    ): Result<AnswerAck> = submitAnswerBatch(sessionToken, listOf(event)).map { it.acks.first() }

    override suspend fun submitAnswerBatch(
        sessionToken: String,
        events: List<AnswerEvent>,
    ): Result<AnswerBatchResult> {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline) return Result.failure(IOException("Offline"))
        if (currentConfig.simulateForbiddenToken) return Result.failure(SessionForbiddenException())

        return mutex.withLock {
            if (!sessionsByToken.containsKey(sessionToken)) {
                return@withLock Result.failure(IllegalStateException("ERR-AUTH-08"))
            }
            val now = timeProviderMs()
            val acks = mutableListOf<AnswerAck>()
            for (event in events) {
                val priorOutcome = eventOutcomes[event.eventId]
                if (priorOutcome != null) {
                    acks.add(
                        AnswerAck(
                            eventId = event.eventId,
                            questionId = event.questionId,
                            sequenceNumber = event.sequenceNumber,
                            serverTimeMs = now,
                            duplicate = true,
                            status = AnswerAckStatus.DUPLICATE,
                            originalStatus = priorOutcome,
                        )
                    )
                    continue
                }

                val expected = lastAcceptedSequence + 1L
                when {
                    event.sequenceNumber > expected -> {
                        acks.add(
                            AnswerAck(
                                eventId = event.eventId,
                                questionId = event.questionId,
                                sequenceNumber = event.sequenceNumber,
                                serverTimeMs = now,
                                duplicate = false,
                                status = AnswerAckStatus.SEQUENCE_GAP,
                                expectedSequence = expected,
                            )
                        )
                    }

                    event.sequenceNumber < expected -> {
                        acks.add(
                            AnswerAck(
                                eventId = event.eventId,
                                questionId = event.questionId,
                                sequenceNumber = event.sequenceNumber,
                                serverTimeMs = now,
                                duplicate = false,
                                status = AnswerAckStatus.REJECTED,
                                reason = "Sequence already consumed",
                            )
                        )
                    }

                    currentConfig.simulateLateRejectAll || event.questionId in currentConfig.lateRejectedQuestionIds -> {
                        lastAcceptedSequence = event.sequenceNumber
                        eventOutcomes[event.eventId] = AnswerAckStatus.LATE_REJECTED
                        acks.add(
                            AnswerAck(
                                eventId = event.eventId,
                                questionId = event.questionId,
                                sequenceNumber = event.sequenceNumber,
                                serverTimeMs = now,
                                duplicate = false,
                                status = AnswerAckStatus.LATE_REJECTED,
                                reason = "Received after deadline",
                            )
                        )
                    }

                    event.questionId in currentConfig.rejectedQuestionIds -> {
                        lastAcceptedSequence = event.sequenceNumber
                        eventOutcomes[event.eventId] = AnswerAckStatus.REJECTED
                        acks.add(
                            AnswerAck(
                                eventId = event.eventId,
                                questionId = event.questionId,
                                sequenceNumber = event.sequenceNumber,
                                serverTimeMs = now,
                                duplicate = false,
                                status = AnswerAckStatus.REJECTED,
                                reason = "Invalid answer payload",
                            )
                        )
                    }

                    else -> {
                        lastAcceptedSequence = event.sequenceNumber
                        eventOutcomes[event.eventId] = AnswerAckStatus.ACCEPTED
                        acceptedEvents[event.eventId] = event
                        val decoded = JsonSerialization.fromJson<AnswerPayload>(event.payloadJson)
                        if (decoded != null) {
                            val existing = latestByQuestion[event.questionId]
                            if (existing == null || event.sequenceNumber >= existing.first) {
                                latestByQuestion[event.questionId] = event.sequenceNumber to decoded
                            }
                        }
                        if (currentConfig.simulateDuplicateAcks) {
                            acks.add(
                                AnswerAck(
                                    eventId = event.eventId,
                                    questionId = event.questionId,
                                    sequenceNumber = event.sequenceNumber,
                                    serverTimeMs = now,
                                    duplicate = true,
                                    status = AnswerAckStatus.DUPLICATE,
                                    originalStatus = AnswerAckStatus.ACCEPTED,
                                )
                            )
                        } else {
                            acks.add(
                                AnswerAck(
                                    eventId = event.eventId,
                                    questionId = event.questionId,
                                    sequenceNumber = event.sequenceNumber,
                                    serverTimeMs = now,
                                    duplicate = false,
                                    status = AnswerAckStatus.ACCEPTED,
                                )
                            )
                        }
                    }
                }
            }
            Result.success(
                AnswerBatchResult(
                    acks = acks,
                    lastAcceptedSequence = lastAcceptedSequence,
                    serverTimeMs = now,
                )
            )
        }
    }

    override suspend fun resyncState(
        sessionToken: String,
        lastKnownSeq: Long,
    ): Result<ResyncResponse> {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline) return Result.failure(IOException("Offline"))
        if (currentConfig.simulateForbiddenToken) return Result.failure(SessionForbiddenException())

        return mutex.withLock {
            if (!sessionsByToken.containsKey(sessionToken)) {
                return@withLock Result.failure(IllegalStateException("ERR-AUTH-09"))
            }
            val now = timeProviderMs()
            val accepted = latestByQuestion.map { (qId, seqAndPayload) ->
                AcceptedServerAnswer(
                    questionId = qId,
                    payload = seqAndPayload.second,
                    updatedAtMs = now,
                )
            }
            Result.success(
                ResyncResponse(
                    acknowledgedEventIds = acceptedEvents.keys.toSet(),
                    highestSequenceAcked = lastAcceptedSequence,
                    heartbeat = currentHeartbeatLocked(currentConfig),
                    acceptedAnswers = accepted,
                )
            )
        }
    }

    override suspend fun pollSubmissionStatus(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult {
        pollSubmissionCallCount += 1
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline || currentConfig.dropOnSubmit) {
            return SubmissionResult.PendingConnection(supportCode = "ERR-SUB-10")
        }
        if (currentConfig.simulateForbiddenToken) {
            return SubmissionResult.ServerRejected(
                supportCode = "ERR-AUTH-FORBIDDEN",
                message = "Access denied for this token type.",
            )
        }
        return mutex.withLock {
            if (!sessionsByToken.containsKey(sessionToken)) {
                return@withLock SubmissionResult.ServerRejected(
                    supportCode = "ERR-AUTH-EXPIRED",
                    message = "Your session expired or was reset by your teacher. Sign in again with your PIN.",
                )
            }
            val existing = receiptsByIdempotencyKey[request.idempotencyKey]
                ?: receiptsByIdempotencyKey.values.firstOrNull { it.sessionId == request.sessionId }
            if (existing != null) {
                SubmissionResult.Confirmed(existing)
            } else {
                SubmissionResult.PendingConnection(supportCode = "ERR-SUB-PENDING")
            }
        }
    }

    override suspend fun submitExam(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult {
        submitExamCallCount += 1
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline || currentConfig.dropOnSubmit) {
            return SubmissionResult.PendingConnection(supportCode = "ERR-SUB-10")
        }
        if (currentConfig.simulateForbiddenToken) {
            return SubmissionResult.ServerRejected(
                supportCode = "ERR-AUTH-FORBIDDEN",
                message = "Access denied for this token type.",
            )
        }

        return mutex.withLock {
            val session = sessionsByToken[sessionToken]
                ?: return@withLock SubmissionResult.ServerRejected(
                    supportCode = "ERR-AUTH-11",
                    message = "Session expired. Ask your teacher before retrying.",
                )

            val existing = receiptsByIdempotencyKey[request.idempotencyKey]
            if (existing != null) {
                return@withLock SubmissionResult.Confirmed(existing)
            }

            val now = timeProviderMs()
            val answeredCount = latestByQuestion.values.count { !it.second.isEmpty() }
            val receiptId = "RCPT-${UUID.randomUUID().toString().take(8).uppercase()}"
            val submissionId = "SUB-${UUID.randomUUID().toString().take(8).uppercase()}"
            val questionTypeLookup = sampleQuestions.associate { it.id to it.type }
            val typedAnswers = latestByQuestion.mapNotNull { (qId, seqAndPayload) ->
                val qType = questionTypeLookup[qId] ?: return@mapNotNull null
                qId to (qType to seqAndPayload.second)
            }.toMap()
            val answersSha256 = com.example.core.model.CanonicalAnswerHash.computeAnswersSha256Hex(typedAnswers)

            // Fixed canonical receipt payload per DECISIONS.md Q11 (simulator unsigned stub)
            val receiptBody = listOf(
                "exammaker-receipt-v1",
                receiptId,
                request.examId,
                session.studentId,
                submissionId,
                now.toString(),
                answersSha256,
            ).joinToString("\n")
            val simulatorStubSig = "SIM-UNVERIFIED-${sha256Hex(receiptBody).take(24).uppercase()}"

            val receipt = SubmissionReceipt(
                receiptId = receiptId,
                submissionId = submissionId,
                examId = request.examId,
                sessionId = request.sessionId,
                studentId = session.studentId,
                studentName = session.displayName,
                examTitle = if (currentConfig.isPracticeMode) {
                    "Biology Midterm (Practice)"
                } else {
                    "Biology 101 Midterm Exam"
                },
                submittedAtServerMs = now,
                answeredCount = answeredCount,
                totalQuestions = sampleQuestions.size,
                answersSha256Hex = answersSha256,
                signature = simulatorStubSig,
                verificationShortCode = VerificationCodeGenerator.compute(
                    SAMPLE_JOIN_CODE,
                    EXPECTED_FINGERPRINT,
                ),
                verificationStatus = ReceiptVerificationStatus.UNVERIFIED_SIMULATOR,
                serverFinalized = request.serverFinalized || currentConfig.examStatus == ExamStatus.ENDED,
            )
            receiptsByIdempotencyKey[request.idempotencyKey] = receipt
            SubmissionResult.Confirmed(receipt)
        }
    }

    override suspend fun reportObservableEvent(
        sessionToken: String,
        event: ObservableEvent,
    ): Result<Unit> {
        val currentConfig = _config.value
        if (currentConfig.isOffline) return Result.failure(IOException("Offline"))
        if (currentConfig.simulateForbiddenToken) return Result.failure(SessionForbiddenException())
        mutex.withLock {
            observableEvents.add(event)
        }
        return Result.success(Unit)
    }

    override suspend fun submitHelpRequest(
        sessionToken: String,
        requestId: String,
        kind: HelpRequestKind,
    ): HelpRequestSubmitResult {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs)
        if (currentConfig.isOffline) return HelpRequestSubmitResult.NetworkUnavailable
        if (currentConfig.simulateForbiddenToken) return HelpRequestSubmitResult.Forbidden

        return mutex.withLock {
            if (!sessionsByToken.containsKey(sessionToken)) {
                return@withLock HelpRequestSubmitResult.Unauthorized
            }
            helpRequestPostCount += 1
            if (currentConfig.simulateHelpRateLimited) {
                return@withLock HelpRequestSubmitResult.RateLimited(currentConfig.helpRateLimitCooldownMs)
            }
            helpRequestsById[requestId]?.let { existingById ->
                return@withLock HelpRequestSubmitResult.ActiveOrResolved(existingById)
            }
            currentOpenHelpRequest?.let { openReq ->
                return@withLock HelpRequestSubmitResult.ActiveOrResolved(openReq)
            }

            val now = timeProviderMs()
            val lastCreated = lastNewHelpRequestCreatedAtMs
            val cooldown = currentConfig.helpRateLimitCooldownMs
            if (lastCreated != null && cooldown > 0L && (now - lastCreated) < cooldown) {
                val remaining = (cooldown - (now - lastCreated)).coerceAtLeast(1000L)
                return@withLock HelpRequestSubmitResult.RateLimited(remaining)
            }

            val created = HelpRequestRecord(
                requestId = requestId,
                kind = kind,
                status = HelpRequestStatus.OPEN,
                createdAtMs = now,
                resolvedAtMs = null,
            )
            helpRequestsById[requestId] = created
            currentOpenHelpRequest = created
            latestHelpRequest = created
            lastNewHelpRequestCreatedAtMs = now
            HelpRequestSubmitResult.ActiveOrResolved(created)
        }
    }

    override suspend fun getLatestHelpRequest(sessionToken: String): Result<HelpRequestRecord?> {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs / 2)
        if (currentConfig.isOffline) return Result.failure(IOException("Offline"))
        if (currentConfig.simulateForbiddenToken) return Result.failure(SessionForbiddenException())

        return mutex.withLock {
            if (!sessionsByToken.containsKey(sessionToken)) {
                return@withLock Result.failure(SessionExpiredException())
            }
            Result.success(latestHelpRequest)
        }
    }

    override suspend fun fetchMessages(sessionToken: String, afterSeq: Long): Result<MessagesPage> {
        val currentConfig = _config.value
        if (currentConfig.artificialDelayMs > 0) delay(currentConfig.artificialDelayMs / 2)
        if (currentConfig.isOffline) return Result.failure(IOException("Offline"))
        if (currentConfig.simulateForbiddenToken) return Result.failure(SessionForbiddenException())
        if (currentConfig.simulateMessagesError) return Result.failure(IOException("Simulated messages HTTP 500"))

        return mutex.withLock {
            if (!sessionsByToken.containsKey(sessionToken)) {
                return@withLock Result.failure(SessionExpiredException())
            }
            val safeAfter = afterSeq.coerceAtLeast(0L)
            val pageSize = currentConfig.messagesPageSize.coerceIn(1, 50)
            val filtered = teacherMessages
                .filter { it.messageSeq > safeAfter }
                .sortedBy { it.messageSeq }
            val page = filtered.take(pageSize)
            val hasMore = filtered.size > page.size
            val latestSeq = teacherMessages.maxOfOrNull { it.messageSeq } ?: 0L
            Result.success(
                MessagesPage(
                    messages = page,
                    latestMessageSeq = latestSeq,
                    hasMore = hasMore,
                )
            )
        }
    }

    private fun currentHeartbeatLocked(currentConfig: FakeServerConfig): HeartbeatResponse {
        val now = timeProviderMs()
        val latestSeq = teacherMessages.maxOfOrNull { it.messageSeq } ?: 0L
        return HeartbeatResponse(
            serverTimeMs = now,
            deadlineEpochMs = baseDeadlineEpochMs + (currentConfig.extensionMinutes * 60_000L),
            extensionMinutes = currentConfig.extensionMinutes,
            examStatus = currentConfig.examStatus,
            latestMessageSeq = latestSeq,
            helpRequestOpen = currentOpenHelpRequest != null,
        )
    }

    private fun sha256Hex(input: String): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(input.toByteArray(Charsets.UTF_8))
        return digest.joinToString("") { "%02x".format(it) }
    }
}
