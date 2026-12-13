package com.example.core.network

import com.example.core.model.AcceptedServerAnswer
import com.example.core.model.AnswerAck
import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerBatchResult
import com.example.core.model.AnswerEvent
import com.example.core.model.AnswerPayload
import com.example.core.model.ApiHttpException
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.HeartbeatResponse
import com.example.core.model.HelpRequestKind
import com.example.core.model.HelpRequestRecord
import com.example.core.model.HelpRequestStatus
import com.example.core.model.HelpRequestSubmitResult
import com.example.core.model.JsonSerialization
import com.example.core.model.LiveServerEvent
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
import com.example.core.model.SessionRevokeReason
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.model.TeacherMessage
import com.example.core.model.TeacherMessageSeverity
import com.example.core.security.ReceiptSignatureVerifier
import com.example.core.security.SafeLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.random.Random

/**
 * Real HTTPS REST + WSS client implementing `api/openapi.yaml` (ExamMaker Student API v0.3.0-draft)
 * and `DECISIONS.md` TLS SPKI pinning + Ed25519 receipt verification.
 */
class HttpExamServerApi(
    private val pinVerifier: SpkiCertificatePinVerifier = SpkiCertificatePinVerifier(),
    private val appVersion: String = "1.0",
) : ExamServerApi {

    companion object {
        const val CLIENT_API_VERSION = 1
        const val MIN_SERVER_API_VERSION = 1
        private const val MAX_BATCH_EVENTS = 50
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }

    @Volatile
    private var activeEndpoint: ExamServerEndpoint? = null

    @Volatile
    private var activeClient: OkHttpClient? = null

    @Volatile
    private var activeSessionId: String = ""

    @Volatile
    private var activeStudentId: String = ""

    @Volatile
    private var activeStudentName: String = ""

    @Volatile
    private var activeExamTitle: String = ""

    @Volatile
    private var activeTotalQuestions: Int = 0

    @Volatile
    private var activeAnsweredCount: Int = 0

    @Volatile
    private var activeDeadlineMs: Long = 0L

    @Volatile
    private var activeReceiptPublicKey: String? = null

    @Volatile
    private var activeVerificationCode: String = "VERIFIED-QR"

    @Volatile
    private var lastKnownSeq: Long = 0L

    @Volatile
    private var latestSessionState: SessionStateDto? = null

    @Volatile
    private var questionTypesById: Map<String, QuestionType> = emptyMap()

    fun configureRestoredSession(
        endpoint: ExamServerEndpoint,
        studentId: String,
        studentName: String,
        exam: ExamPackage,
        lastKnownSequence: Long,
        answeredCount: Int,
    ) {
        activeEndpoint = endpoint
        activeClient = buildClient(endpoint) {}
        activeSessionId = exam.sessionId
        activeStudentId = studentId
        activeStudentName = studentName
        activeExamTitle = exam.title
        activeTotalQuestions = exam.questions.size
        activeAnsweredCount = answeredCount
        activeDeadlineMs = exam.deadlineEpochMs
        activeReceiptPublicKey = exam.receiptPublicKeyBase64Url ?: endpoint.receiptPublicKeyBase64Url
        lastKnownSeq = lastKnownSequence
        questionTypesById = exam.questions.associate { it.id to it.type }
    }

    fun updateSequenceAndAnswerSummary(latestSeq: Long, answeredCount: Int) {
        lastKnownSeq = latestSeq
        activeAnsweredCount = answeredCount
    }

    private fun buildClient(
        endpoint: ExamServerEndpoint,
        onPresentedFingerprint: (String) -> Unit,
    ): OkHttpClient {
        val tls = pinVerifier.buildTlsConfig(endpoint, onPresentedFingerprint)
        return OkHttpClient.Builder()
            .sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
            .hostnameVerifier(tls.hostnameVerifier)
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    private fun baseHttpsUrl(endpoint: ExamServerEndpoint): String =
        "https://${endpoint.host}:${endpoint.port}"

    private fun requireClientAndEndpoint(): Pair<OkHttpClient, ExamServerEndpoint> {
        val endpoint = activeEndpoint
            ?: throw IllegalStateException("No exam server endpoint configured.")
        val client = activeClient ?: buildClient(endpoint) {}.also { activeClient = it }
        return client to endpoint
    }

    override suspend fun connectAndCheckVersion(
        endpoint: ExamServerEndpoint,
        clientApiVersion: Int,
    ): ServerConnectionResult = withContext(Dispatchers.IO) {
        val capturedFp = AtomicReference<String?>(null)
        val client = buildClient(endpoint) { fp -> capturedFp.compareAndSet(null, fp) }
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/hello")
            .get()
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 429) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(body)
                    val retryMs = err?.retryAfterMs
                        ?: response.header("Retry-After")?.toLongOrNull()?.times(1000L)
                    return@withContext ServerConnectionResult.RateLimited("ERR-RATE-429", retryMs)
                }
                if (!response.isSuccessful) {
                    return@withContext ServerConnectionResult.NetworkError(
                        supportCode = "ERR-NET-${response.code}",
                        detail = "HTTP ${response.code}",
                    )
                }

                val hello = JsonSerialization.fromJson<HelloDto>(body)
                    ?: return@withContext ServerConnectionResult.NetworkError(
                        supportCode = "ERR-PARSE-HELLO",
                        detail = "Invalid server hello response",
                    )

                val compatible = clientApiVersion >= hello.minClientApiVersion &&
                    hello.apiVersion >= MIN_SERVER_API_VERSION
                if (!compatible) {
                    return@withContext ServerConnectionResult.VersionIncompatible("ERR-VER-03")
                }

                val presentedFp = capturedFp.get() ?: endpoint.certFingerprint.orEmpty()
                val verificationCode = if (presentedFp.isNotBlank()) {
                    VerificationCodeGenerator.compute(endpoint.joinCode, presentedFp)
                } else {
                    ""
                }

                // Pin future calls on this session to the verified/captured SPKI fingerprint
                val pinnedEndpoint = if (endpoint.certFingerprint == null && presentedFp.isNotBlank()) {
                    endpoint.copy(certFingerprint = presentedFp)
                } else {
                    endpoint
                }
                activeEndpoint = pinnedEndpoint
                activeClient = buildClient(pinnedEndpoint) {}
                activeVerificationCode = verificationCode

                ServerConnectionResult.Connected(
                    serverName = hello.serverName?.takeIf { it.isNotBlank() }
                        ?: "${endpoint.host}:${endpoint.port}",
                    verificationCode = verificationCode,
                    apiVersion = hello.apiVersion,
                    minClientApiVersion = hello.minClientApiVersion,
                    examTitle = "",
                    isPracticeMode = false,
                    requiresVerificationConfirmation = !endpoint.joinedViaQr,
                    receiptPublicKeyBase64Url = endpoint.receiptPublicKeyBase64Url,
                    capturedSpkiFingerprintHex = presentedFp.takeIf { it.isNotBlank() },
                )
            }
        } catch (e: CertificatePinMismatchException) {
            SafeLogger.warn("TLS SPKI mismatch during hello: ${e.message}")
            ServerConnectionResult.CertificateMismatch("ERR-TLS-02")
        } catch (e: IOException) {
            SafeLogger.warn("Network failure during /v1/hello: ${e.javaClass.simpleName}")
            ServerConnectionResult.NetworkError("ERR-NET-01", e.message ?: "Server unreachable")
        }
    }

    override suspend fun login(
        endpoint: ExamServerEndpoint,
        studentId: String,
        pin: String,
    ): StudentLoginResult = withContext(Dispatchers.IO) {
        val currentEndpoint = activeEndpoint?.takeIf {
            it.host == endpoint.host && it.port == endpoint.port
        } ?: endpoint
        activeEndpoint = currentEndpoint
        val client = buildClient(currentEndpoint) {}.also { activeClient = it }

        val payloadJson = JsonSerialization.toJson(
            LoginRequestDto(
                joinCode = currentEndpoint.joinCode.trim(),
                studentId = studentId.trim(),
                pin = pin.trim(),
                clientApiVersion = CLIENT_API_VERSION,
                appVersion = appVersion,
            )
        )
        val request = Request.Builder()
            .url("${baseHttpsUrl(currentEndpoint)}/v1/login")
            .post(payloadJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.isSuccessful) {
                    val dto = JsonSerialization.fromJson<LoginResponseDto>(body)
                        ?: return@withContext StudentLoginResult.NetworkError("ERR-PARSE-LOGIN")

                    val qrPk = currentEndpoint.receiptPublicKeyBase64Url
                    if (!qrPk.isNullOrBlank() && dto.receiptPublicKey.isNotBlank() && qrPk != dto.receiptPublicKey) {
                        SafeLogger.warn("Receipt public key from /v1/login disagreed with QR pk")
                        return@withContext StudentLoginResult.KeyMismatch("ERR-PK-MISMATCH")
                    }

                    activeSessionId = dto.sessionId
                    activeStudentId = dto.student.studentId
                    activeStudentName = dto.student.displayName
                    activeExamTitle = dto.exam.title
                    activeReceiptPublicKey = qrPk ?: dto.receiptPublicKey

                    return@withContext StudentLoginResult.RosterMatch(
                        studentId = dto.student.studentId,
                        displayName = dto.student.displayName,
                        sessionToken = dto.sessionToken,
                        sessionId = dto.sessionId,
                        examId = dto.exam.examId,
                        examTitle = dto.exam.title,
                        serverTimeMs = dto.serverTimeMs,
                        tokenExpiresAtMs = dto.tokenExpiresAtMs,
                        receiptPublicKeyBase64Url = dto.receiptPublicKey,
                    )
                }

                val err = JsonSerialization.fromJson<ApiErrorDto>(body)
                when (response.code) {
                    401 -> when (err?.code) {
                        "ACCOUNT_LOCKED" -> StudentLoginResult.AccountLocked("ERR-AUTH-LOCKED")
                        else -> StudentLoginResult.InvalidCredentials("ERR-AUTH-05")
                    }
                    403 -> when (err?.code) {
                        "ACCOUNT_LOCKED" -> StudentLoginResult.AccountLocked("ERR-AUTH-LOCKED")
                        "FORBIDDEN" -> StudentLoginResult.Forbidden("ERR-AUTH-FORBIDDEN")
                        else -> StudentLoginResult.Forbidden("ERR-AUTH-FORBIDDEN")
                    }
                    409 -> StudentLoginResult.SessionExists("ERR-AUTH-CONFLICT")
                    426 -> StudentLoginResult.VersionIncompatible("ERR-VER-03")
                    429 -> {
                        val retryMs = err?.retryAfterMs
                            ?: response.header("Retry-After")?.toLongOrNull()?.times(1000L)
                        StudentLoginResult.RateLimited("ERR-RATE-429", retryMs)
                    }
                    else -> StudentLoginResult.NetworkError("ERR-NET-${response.code}", err?.message.orEmpty())
                }
            }
        } catch (e: CertificatePinMismatchException) {
            SafeLogger.warn("TLS SPKI mismatch during login")
            StudentLoginResult.NetworkError("ERR-TLS-02", "Certificate mismatch")
        } catch (e: IOException) {
            SafeLogger.warn("Network failure during /v1/login: ${e.javaClass.simpleName}")
            StudentLoginResult.NetworkError("ERR-NET-04", e.message ?: "Server unreachable")
        }
    }

    override suspend fun confirmIdentity(sessionToken: String, confirmed: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse { return@withContext false }
            val path = if (confirmed) "/v1/session/confirm" else "/v1/session/not-me"
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}$path")
                .header("Authorization", "Bearer $sessionToken")
                .post("{}".toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.code == 401) {
                        throw SessionExpiredException()
                    }
                    if (response.code == 403 && JsonSerialization.fromJson<ApiErrorDto>(body)?.code == "FORBIDDEN") {
                        throw SessionForbiddenException()
                    }
                    if (!response.isSuccessful) return@withContext false
                    if (confirmed) {
                        JsonSerialization.fromJson<SessionStateDto>(body)?.let { state ->
                            latestSessionState = state
                            lastKnownSeq = state.lastAcceptedSequence
                            state.studentDeadlineMs?.let { activeDeadlineMs = it }
                        }
                    }
                    true
                }
            } catch (e: SessionExpiredException) {
                throw e
            } catch (e: SessionForbiddenException) {
                throw e
            } catch (e: IOException) {
                false
            }
        }

    override suspend fun fetchExam(sessionToken: String): Result<ExamPackage> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }

        // Fetch session state if we don't have a fresh one from /v1/session/confirm
        val sessionState = latestSessionState ?: fetchSessionStateRaw(client, endpoint, sessionToken)
            .getOrElse { return@withContext Result.failure(it) }

        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/exam")
            .header("Authorization", "Bearer $sessionToken")
            .get()
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 401) {
                    return@withContext Result.failure(SessionExpiredException())
                }
                if (!response.isSuccessful) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(body)
                    if (response.code == 403 && err?.code == "FORBIDDEN") {
                        return@withContext Result.failure(SessionForbiddenException())
                    }
                    val retryMs = err?.retryAfterMs
                        ?: response.header("Retry-After")?.toLongOrNull()?.times(1000L)
                    return@withContext Result.failure(
                        ApiHttpException(
                            httpCode = response.code,
                            errorCode = err?.code ?: "ERR-EXAM-${response.code}",
                            serverMessage = err?.message ?: "Exam is not currently available.",
                            retryable = err?.retryable ?: (response.code >= 500),
                            retryAfterMs = retryMs,
                        )
                    )
                }

                val dto = JsonSerialization.fromJson<ExamPayloadDto>(body)
                    ?: return@withContext Result.failure(IllegalStateException("ERR-PARSE-EXAM"))

                val mappedQuestions = dto.questions.map { q ->
                    val qType = runCatching { QuestionType.valueOf(q.type) }
                        .getOrDefault(QuestionType.SHORT_ANSWER)
                    Question(
                        id = q.questionId,
                        prompt = q.prompt,
                        type = qType,
                        options = q.options.orEmpty().map { opt ->
                            QuestionOption(
                                id = opt.optionId,
                                label = opt.text,
                                assetId = opt.assetId,
                            )
                        },
                        assetIds = q.assetIds.orEmpty(),
                        points = q.points,
                    )
                }

                questionTypesById = mappedQuestions.associate { it.id to it.type }
                activeExamTitle = dto.title
                activeTotalQuestions = mappedQuestions.size
                val deadlineMs = sessionState.studentDeadlineMs ?: (sessionState.serverTimeMs + 60 * 60_000L)
                activeDeadlineMs = deadlineMs

                Result.success(
                    ExamPackage(
                        examId = dto.examId,
                        sessionId = sessionState.sessionId.ifBlank { activeSessionId },
                        title = dto.title,
                        isPracticeMode = false,
                        questions = mappedQuestions,
                        serverTimeMs = sessionState.serverTimeMs,
                        deadlineEpochMs = deadlineMs,
                        extensionMinutes = 0,
                        examStatus = parseExamStatus(sessionState.examStatus),
                        instructions = dto.instructions,
                        receiptPublicKeyBase64Url = activeReceiptPublicKey ?: endpoint.receiptPublicKeyBase64Url,
                    )
                )
            }
        } catch (e: IOException) {
            Result.failure(e)
        }
    }

    override suspend fun sendHeartbeat(sessionToken: String): Result<HeartbeatResponse> =
        withContext(Dispatchers.IO) {
            val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
                return@withContext Result.failure(it)
            }

            val reqJson = JsonSerialization.toJson(
                HeartbeatRequestDto(
                    sessionId = activeSessionId,
                    lastKnownSequence = lastKnownSeq,
                )
            )
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}/v1/heartbeat")
                .header("Authorization", "Bearer $sessionToken")
                .post(reqJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val body = response.body?.string().orEmpty()
                    if (response.code == 401) {
                        return@withContext Result.failure(SessionExpiredException())
                    }
                    if (response.code == 403 && JsonSerialization.fromJson<ApiErrorDto>(body)?.code == "FORBIDDEN") {
                        return@withContext Result.failure(SessionForbiddenException())
                    }
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(IOException("HTTP ${response.code}"))
                    }
                    val dto = JsonSerialization.fromJson<HeartbeatResponseDto>(body)
                        ?: return@withContext Result.failure(IOException("Invalid heartbeat JSON"))

                    val deadline = dto.studentDeadlineMs ?: activeDeadlineMs
                    activeDeadlineMs = deadline
                    Result.success(
                        HeartbeatResponse(
                            serverTimeMs = dto.serverTimeMs,
                            deadlineEpochMs = deadline,
                            extensionMinutes = 0,
                            examStatus = parseExamStatus(dto.examStatus),
                            latestMessageSeq = (dto.latestMessageSeq ?: 0L).coerceAtLeast(0L),
                            helpRequestOpen = dto.helpRequestOpen ?: false,
                        )
                    )
                }
            } catch (e: IOException) {
                Result.failure(e)
            }
        }

    override suspend fun submitAnswerEvent(
        sessionToken: String,
        event: AnswerEvent,
    ): Result<AnswerAck> = submitAnswerBatch(sessionToken, listOf(event)).map { it.acks.first() }

    override suspend fun submitAnswerBatch(
        sessionToken: String,
        events: List<AnswerEvent>,
    ): Result<AnswerBatchResult> = withContext(Dispatchers.IO) {
        if (events.isEmpty()) {
            return@withContext Result.success(
                AnswerBatchResult(
                    acks = emptyList(),
                    lastAcceptedSequence = lastKnownSeq,
                    serverTimeMs = 0L,
                )
            )
        }
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }

        val allAcks = mutableListOf<AnswerAck>()
        var highestConsumedSeq = lastKnownSeq
        var latestServerTimeMs = 0L
        val eventLookup = events.associateBy { it.eventId }

        for (chunk in events.chunked(MAX_BATCH_EVENTS)) {
            val dtoEvents = chunk.map { event ->
                val payloadMap = toOpenApiPayloadMap(event)
                AnswerEventDto(
                    eventId = event.eventId,
                    examId = event.examId,
                    sessionId = event.sessionId,
                    questionId = event.questionId,
                    sequenceNumber = event.sequenceNumber,
                    clientTimestampMs = event.clientTimestampMs,
                    schemaVersion = event.schemaVersion,
                    payload = payloadMap,
                )
            }
            val bodyJson = JsonSerialization.toJson(AnswerBatchRequestDto(dtoEvents))
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}/v1/answers")
                .header("Authorization", "Bearer $sessionToken")
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val respBody = response.body?.string().orEmpty()
                    if (response.code == 401) {
                        return@withContext Result.failure(SessionExpiredException())
                    }
                    if (!response.isSuccessful) {
                        val err = JsonSerialization.fromJson<ApiErrorDto>(respBody)
                        if (response.code == 403 && err?.code == "FORBIDDEN") {
                            return@withContext Result.failure(SessionForbiddenException())
                        }
                        val retryMs = err?.retryAfterMs
                            ?: response.header("Retry-After")?.toLongOrNull()?.times(1000L)
                        return@withContext Result.failure(
                            ApiHttpException(
                                httpCode = response.code,
                                errorCode = err?.code ?: "ERR-HTTP-${response.code}",
                                serverMessage = err?.message ?: "HTTP ${response.code}",
                                retryable = err?.retryable ?: (response.code == 429 || response.code >= 500),
                                retryAfterMs = retryMs,
                            )
                        )
                    }

                    val batchResp = JsonSerialization.fromJson<AnswerBatchResponseDto>(respBody)
                        ?: return@withContext Result.failure(IOException("Invalid answers batch response"))
                    lastKnownSeq = maxOf(lastKnownSeq, batchResp.lastAcceptedSequence)
                    highestConsumedSeq = maxOf(highestConsumedSeq, batchResp.lastAcceptedSequence)
                    latestServerTimeMs = maxOf(latestServerTimeMs, batchResp.serverTimeMs)

                    for (ackDto in batchResp.acks) {
                        val matchingEvent = eventLookup[ackDto.eventId]
                        val ackStatus = runCatching { AnswerAckStatus.valueOf(ackDto.status) }
                            .getOrDefault(AnswerAckStatus.REJECTED)
                        val originalStatus = ackDto.originalStatus?.let { raw ->
                            runCatching { AnswerAckStatus.valueOf(raw) }.getOrNull()
                        }
                        allAcks.add(
                            AnswerAck(
                                eventId = ackDto.eventId,
                                questionId = matchingEvent?.questionId.orEmpty(),
                                sequenceNumber = matchingEvent?.sequenceNumber ?: 0L,
                                serverTimeMs = batchResp.serverTimeMs,
                                duplicate = ackStatus == AnswerAckStatus.DUPLICATE,
                                status = ackStatus,
                                originalStatus = originalStatus,
                                expectedSequence = ackDto.expectedSequence,
                                reason = ackDto.reason,
                            )
                        )
                    }
                }
            } catch (e: IOException) {
                return@withContext Result.failure(e)
            }
        }
        Result.success(
            AnswerBatchResult(
                acks = allAcks,
                lastAcceptedSequence = highestConsumedSeq,
                serverTimeMs = latestServerTimeMs,
            )
        )
    }

    override suspend fun resyncState(
        sessionToken: String,
        lastKnownSeq: Long,
    ): Result<ResyncResponse> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        fetchSessionStateRaw(client, endpoint, sessionToken).map { dto ->
            this@HttpExamServerApi.lastKnownSeq = dto.lastAcceptedSequence
            val deadline = dto.studentDeadlineMs ?: activeDeadlineMs
            activeDeadlineMs = deadline
            val heartbeat = HeartbeatResponse(
                serverTimeMs = dto.serverTimeMs,
                deadlineEpochMs = deadline,
                extensionMinutes = 0,
                examStatus = parseExamStatus(dto.examStatus),
            )
            val subResult = dto.submission?.let { mapSubmissionResultDto(it, endpoint) }
            val acceptedAnswers = dto.acceptedAnswers.orEmpty().mapNotNull(::parseAcceptedAnswerDto)
            ResyncResponse(
                acknowledgedEventIds = emptySet(),
                highestSequenceAcked = dto.lastAcceptedSequence,
                heartbeat = heartbeat,
                submission = subResult,
                acceptedAnswers = acceptedAnswers,
            )
        }
    }

    override suspend fun submitExam(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult = withContext(Dispatchers.IO) {
        if (request.serverFinalized) {
            return@withContext pollSubmissionStatus(sessionToken, request)
        }
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext SubmissionResult.PendingConnection("ERR-SUB-CLIENT")
        }
        val bodyJson = JsonSerialization.toJson(
            SubmissionRequestDto(
                sessionId = request.sessionId,
                idempotencyKey = request.idempotencyKey,
            )
        )
        val httpReq = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/submission")
            .header("Authorization", "Bearer $sessionToken")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        executeSubmissionCall(
            client = client,
            endpoint = endpoint,
            httpReq = httpReq,
            sessionToken = sessionToken,
            request = request,
            allowEndedPollFallback = true,
        )
    }

    override suspend fun pollSubmissionStatus(
        sessionToken: String,
        request: SubmissionRequest,
    ): SubmissionResult = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext SubmissionResult.PendingConnection("ERR-SUB-CLIENT")
        }
        val httpReq = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/submission")
            .header("Authorization", "Bearer $sessionToken")
            .get()
            .build()

        executeSubmissionCall(
            client = client,
            endpoint = endpoint,
            httpReq = httpReq,
            sessionToken = sessionToken,
            request = request,
            allowEndedPollFallback = false,
        )
    }

    private suspend fun executeSubmissionCall(
        client: OkHttpClient,
        endpoint: ExamServerEndpoint,
        httpReq: Request,
        sessionToken: String,
        request: SubmissionRequest,
        allowEndedPollFallback: Boolean,
    ): SubmissionResult {
        return try {
            client.newCall(httpReq).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 401) {
                    return SubmissionResult.ServerRejected(
                        supportCode = "ERR-AUTH-EXPIRED",
                        message = "Your session expired or was reset by your teacher. Sign in again with your PIN.",
                    )
                }
                if (!response.isSuccessful) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(body)
                    if (response.code == 403 && err?.code == "FORBIDDEN") {
                        return SubmissionResult.ServerRejected(
                            supportCode = "ERR-AUTH-FORBIDDEN",
                            message = err.message.ifBlank { "Access denied for this token type." },
                        )
                    }
                    if (allowEndedPollFallback && response.code == 409 && err?.code == "EXAM_ENDED") {
                        return pollSubmissionStatus(sessionToken, request)
                    }
                    return if (err?.retryable == true || response.code >= 500) {
                        SubmissionResult.PendingConnection("ERR-SUB-${response.code}")
                    } else {
                        SubmissionResult.ServerRejected(
                            supportCode = err?.code ?: "ERR-SUB-${response.code}",
                            message = err?.message ?: "Submission rejected by server.",
                        )
                    }
                }
                val dto = JsonSerialization.fromJson<SubmissionResultDto>(body)
                    ?: return SubmissionResult.PendingConnection("ERR-SUB-PARSE")
                mapSubmissionResultDto(dto, endpoint)
            }
        } catch (e: IOException) {
            SubmissionResult.PendingConnection("ERR-SUB-10")
        }
    }

    internal fun mapSubmissionJson(
        body: String,
        endpoint: ExamServerEndpoint,
    ): SubmissionResult {
        val dto = JsonSerialization.fromJson<SubmissionResultDto>(body)
            ?: return SubmissionResult.PendingConnection("ERR-SUB-PARSE")
        return mapSubmissionResultDto(dto, endpoint)
    }

    internal fun mapSubmissionResultDto(
        dto: SubmissionResultDto,
        endpoint: ExamServerEndpoint,
    ): SubmissionResult {
        if (dto.state != "SUBMITTED" || dto.receipt == null) {
            return SubmissionResult.PendingConnection("ERR-SUB-PENDING")
        }

        val r = dto.receipt
        val verificationCode = activeVerificationCode.ifBlank {
            endpoint.certFingerprint?.let { fp ->
                VerificationCodeGenerator.compute(endpoint.joinCode, fp)
            } ?: "VERIFIED-TLS"
        }

        val unsignedReceipt = SubmissionReceipt(
            receiptId = r.receiptId,
            submissionId = r.submissionId,
            examId = r.examId,
            sessionId = activeSessionId,
            studentId = r.studentId,
            studentName = activeStudentName.ifBlank { r.studentId },
            examTitle = activeExamTitle.ifBlank { r.examId },
            submittedAtServerMs = r.serverTimestampMs,
            answeredCount = activeAnsweredCount,
            totalQuestions = activeTotalQuestions,
            answersSha256Hex = r.answersSha256Hex,
            signature = r.signature,
            verificationShortCode = verificationCode,
            verificationStatus = ReceiptVerificationStatus.VERIFICATION_FAILED,
            serverFinalized = r.serverFinalized,
        )

        val pinnedPk = endpoint.receiptPublicKeyBase64Url ?: activeReceiptPublicKey
        val receiptVersion = r.receiptVersion?.takeIf { it.isNotBlank() } ?: "exammaker-receipt-v1"
        val signatureAlgorithm = r.signatureAlgorithm?.takeIf { it.isNotBlank() } ?: "Ed25519"
        val validAlgorithm = receiptVersion == "exammaker-receipt-v1" &&
            signatureAlgorithm == "Ed25519"
        val signatureOk = validAlgorithm &&
            !pinnedPk.isNullOrBlank() &&
            ReceiptSignatureVerifier.verifyReceipt(unsignedReceipt, pinnedPk)

        return if (signatureOk) {
            SubmissionResult.Confirmed(
                unsignedReceipt.copy(verificationStatus = ReceiptVerificationStatus.VERIFIED_ED25519)
            )
        } else {
            SubmissionResult.VerificationFailed(
                supportCode = "ERR-RCPT-SIG",
                message = "The submission receipt signature could not be verified. Ask your teacher before leaving.",
            )
        }
    }

    override suspend fun reportObservableEvent(
        sessionToken: String,
        event: ObservableEvent,
    ): Result<Unit> = reportObservableEventBatch(sessionToken, listOf(event))

    override suspend fun reportObservableEventBatch(
        sessionToken: String,
        events: List<ObservableEvent>,
    ): Result<Unit> = withContext(Dispatchers.IO) {
        if (events.isEmpty()) return@withContext Result.success(Unit)
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        for (chunk in events.chunked(MAX_BATCH_EVENTS)) {
            val bodyJson = JsonSerialization.toJson(
                LifecycleBatchRequestDto(
                    events = chunk.map { event ->
                        LifecycleEventDto(
                            eventId = event.eventId,
                            type = event.type.name,
                            clientTimestampMs = event.clientTimestampMs,
                            durationMs = event.durationMs,
                        )
                    }
                )
            )
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}/v1/lifecycle-events")
                .header("Authorization", "Bearer $sessionToken")
                .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
                .build()

            try {
                client.newCall(request).execute().use { response ->
                    val respBody = response.body?.string().orEmpty()
                    if (response.code == 401) {
                        return@withContext Result.failure(SessionExpiredException())
                    }
                    if (response.code == 403 && JsonSerialization.fromJson<ApiErrorDto>(respBody)?.code == "FORBIDDEN") {
                        return@withContext Result.failure(SessionForbiddenException())
                    }
                    if (!response.isSuccessful) {
                        return@withContext Result.failure(IOException("HTTP ${response.code}"))
                    }
                }
            } catch (e: IOException) {
                return@withContext Result.failure(e)
            }
        }
        Result.success(Unit)
    }

    override suspend fun submitHelpRequest(
        sessionToken: String,
        requestId: String,
        kind: HelpRequestKind,
    ): HelpRequestSubmitResult = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext HelpRequestSubmitResult.NetworkUnavailable
        }
        val bodyJson = JsonSerialization.toJson(
            HelpRequestCreateDto(
                requestId = requestId,
                kind = kind.name,
            )
        )
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/help-request")
            .header("Authorization", "Bearer $sessionToken")
            .post(bodyJson.toRequestBody(JSON_MEDIA_TYPE))
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val respBody = response.body?.string().orEmpty()
                if (response.code == 401) {
                    return@withContext HelpRequestSubmitResult.Unauthorized
                }
                if (response.code == 429) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(respBody)
                    val retryMs = err?.retryAfterMs
                        ?: response.header("Retry-After")?.toLongOrNull()?.times(1000L)
                    return@withContext HelpRequestSubmitResult.RateLimited(retryMs)
                }
                if (!response.isSuccessful) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(respBody)
                    if (response.code == 403 && err?.code == "FORBIDDEN") {
                        return@withContext HelpRequestSubmitResult.Forbidden
                    }
                    return@withContext HelpRequestSubmitResult.Rejected(
                        err?.message ?: "HTTP ${response.code}"
                    )
                }
                val dto = JsonSerialization.fromJson<HelpRequestStatusDto>(respBody)
                    ?: return@withContext HelpRequestSubmitResult.Rejected("Invalid help request JSON")
                HelpRequestSubmitResult.ActiveOrResolved(mapHelpRequestStatusDto(dto))
            }
        } catch (e: IOException) {
            HelpRequestSubmitResult.NetworkUnavailable
        }
    }

    override suspend fun getLatestHelpRequest(
        sessionToken: String,
    ): Result<HelpRequestRecord?> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/help-request")
            .header("Authorization", "Bearer $sessionToken")
            .get()
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val respBody = response.body?.string().orEmpty()
                when {
                    response.code == 401 -> Result.failure(SessionExpiredException())
                    response.code == 404 -> Result.success(null)
                    !response.isSuccessful -> {
                        val err = JsonSerialization.fromJson<ApiErrorDto>(respBody)
                        if (response.code == 403 && err?.code == "FORBIDDEN") {
                            Result.failure(SessionForbiddenException())
                        } else {
                            Result.failure(
                                ApiHttpException(
                                    httpCode = response.code,
                                    errorCode = err?.code ?: "ERR-HELP-${response.code}",
                                    serverMessage = err?.message ?: "HTTP ${response.code}",
                                    retryable = err?.retryable ?: (response.code >= 500),
                                )
                            )
                        }
                    }
                    else -> {
                        val dto = JsonSerialization.fromJson<HelpRequestStatusDto>(respBody)
                            ?: return@withContext Result.failure(IOException("Invalid help request JSON"))
                        Result.success(mapHelpRequestStatusDto(dto))
                    }
                }
            }
        } catch (e: IOException) {
            Result.failure(e)
        }
    }

    override suspend fun fetchMessages(
        sessionToken: String,
        afterSeq: Long,
    ): Result<MessagesPage> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        val safeAfter = afterSeq.coerceAtLeast(0L)
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/messages?after=$safeAfter")
            .header("Authorization", "Bearer $sessionToken")
            .get()
            .build()

        try {
            client.newCall(request).execute().use { response ->
                val respBody = response.body?.string().orEmpty()
                if (response.code == 401) {
                    return@withContext Result.failure(SessionExpiredException())
                }
                if (!response.isSuccessful) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(respBody)
                    if (response.code == 403 && err?.code == "FORBIDDEN") {
                        return@withContext Result.failure(SessionForbiddenException())
                    }
                    return@withContext Result.failure(
                        ApiHttpException(
                            httpCode = response.code,
                            errorCode = err?.code ?: "ERR-MSG-${response.code}",
                            serverMessage = err?.message ?: "HTTP ${response.code}",
                            retryable = err?.retryable ?: (response.code >= 500),
                        )
                    )
                }
                val dto = JsonSerialization.fromJson<MessagesResponseDto>(respBody)
                    ?: return@withContext Result.failure(IOException("Invalid messages JSON"))
                val mapped = dto.messages.orEmpty()
                    .map { msg ->
                        TeacherMessage(
                            messageSeq = msg.messageSeq,
                            text = msg.text.take(280),
                            severity = parseSeverity(msg.severity),
                            sentAtMs = msg.sentAtMs,
                            bannerDismissed = false,
                        )
                    }
                    .sortedBy { it.messageSeq }
                val highestSeq = maxOf(
                    (dto.latestMessageSeq ?: 0L).coerceAtLeast(0L),
                    mapped.maxOfOrNull { it.messageSeq } ?: 0L,
                )
                Result.success(
                    MessagesPage(
                        messages = mapped,
                        latestMessageSeq = highestSeq,
                        hasMore = dto.hasMore ?: false,
                    )
                )
            }
        } catch (e: IOException) {
            Result.failure(e)
        }
    }

    override suspend fun fetchAssetBytes(
        sessionToken: String,
        assetId: String,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        val encodedAssetId = URLEncoder.encode(assetId, "UTF-8")
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/assets/$encodedAssetId")
            .header("Authorization", "Bearer $sessionToken")
            .get()
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (response.code == 401) {
                    return@withContext Result.failure(SessionExpiredException())
                }
                if (response.code == 403) {
                    val errBody = response.body?.string().orEmpty()
                    if (JsonSerialization.fromJson<ApiErrorDto>(errBody)?.code == "FORBIDDEN") {
                        return@withContext Result.failure(SessionForbiddenException())
                    }
                    return@withContext Result.failure(IOException("HTTP 403"))
                }
                if (!response.isSuccessful) {
                    return@withContext Result.failure(IOException("HTTP ${response.code}"))
                }
                val bytes = response.body?.bytes()
                    ?: return@withContext Result.failure(IOException("Empty asset body"))
                Result.success(bytes)
            }
        } catch (e: IOException) {
            Result.failure(e)
        }
    }

    override fun observeLiveEvents(sessionToken: String): Flow<LiveServerEvent> = callbackFlow {
        val endpoint = activeEndpoint
        val client = activeClient
        if (endpoint == null || client == null) {
            close()
            return@callbackFlow
        }

        var currentSocket: WebSocket? = null
        val reconnectJob = launch(Dispatchers.IO) {
            var failures = 0
            var hasConnectedOnce = false
            while (isActive) {
                val request = Request.Builder()
                    .url("wss://${endpoint.host}:${endpoint.port}/v1/live")
                    .header("Authorization", "Bearer $sessionToken")
                    .build()

                val socketClosedSignal = kotlinx.coroutines.CompletableDeferred<Boolean>()
                currentSocket = client.newWebSocket(
                    request,
                    object : WebSocketListener() {
                        override fun onOpen(webSocket: WebSocket, response: Response) {
                            failures = 0
                            if (hasConnectedOnce) {
                                // Per api/openapi.yaml x-websocket.rules: trigger GET /v1/session/state after reconnect
                                trySend(LiveServerEvent.Reconnected)
                            }
                            hasConnectedOnce = true
                        }

                        override fun onMessage(webSocket: WebSocket, text: String) {
                            parseLiveMessage(text)?.let { event ->
                                trySend(event)
                            }
                        }

                        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                            socketClosedSignal.complete(code == 1008 || code == 4401)
                        }

                        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                            val code = response?.code
                            val unauthorized = code == 401 || code == 403
                            if (code == 403) {
                                trySend(LiveServerEvent.SessionRevoked(SessionRevokeReason.FORBIDDEN))
                            } else if (code == 401) {
                                trySend(LiveServerEvent.SessionRevoked(SessionRevokeReason.EXPIRED_OR_UNKNOWN))
                            }
                            socketClosedSignal.complete(unauthorized)
                        }
                    },
                )

                val stopReconnecting = socketClosedSignal.await()
                if (stopReconnecting || !isActive) break

                failures += 1
                val base = min(30_000L, 1000L * (1L shl min(failures - 1, 5)))
                val jitter = Random.nextDouble(-0.20, 0.20)
                val waitMs = (base * (1.0 + jitter)).roundToLong().coerceIn(800L, 36_000L)
                delay(waitMs)
            }
        }

        awaitClose {
            reconnectJob.cancel()
            currentSocket?.close(1000, "Session ended")
        }
    }

    private fun parseLiveMessage(raw: String): LiveServerEvent? {
        val dto = JsonSerialization.fromJson<WsLiveMessageDto>(raw) ?: return null
        return when (dto.type) {
            "exam.status" -> LiveServerEvent.ExamStatusChanged(
                status = parseExamStatus(dto.status.orEmpty()),
                studentDeadlineMs = dto.studentDeadlineMs ?: activeDeadlineMs,
                serverTimeMs = dto.serverTimeMs ?: System.currentTimeMillis(),
            )
            "time.sync" -> dto.serverTimeMs?.let { LiveServerEvent.TimeSync(it) }
            "session.revoked" -> LiveServerEvent.SessionRevoked(
                reason = runCatching { SessionRevokeReason.valueOf(dto.reason.orEmpty()) }
                    .getOrDefault(SessionRevokeReason.EXPIRED_OR_UNKNOWN)
            )
            "teacher.message" -> {
                val seq = dto.messageSeq
                val text = dto.text
                if (seq != null && seq >= 1L && !text.isNullOrBlank()) {
                    LiveServerEvent.TeacherMessageReceived(
                        TeacherMessage(
                            messageSeq = seq,
                            text = text.take(280),
                            severity = parseSeverity(dto.severity.orEmpty()),
                            sentAtMs = dto.sentAtMs ?: System.currentTimeMillis(),
                            bannerDismissed = false,
                        )
                    )
                } else {
                    null
                }
            }
            else -> null
        }
    }

    private fun mapHelpRequestStatusDto(dto: HelpRequestStatusDto): HelpRequestRecord {
        val kind = runCatching { HelpRequestKind.valueOf(dto.kind) }
            .getOrDefault(HelpRequestKind.NEED_HELP)
        val status = when (dto.status) {
            "OPEN" -> HelpRequestStatus.OPEN
            else -> HelpRequestStatus.RESOLVED
        }
        return HelpRequestRecord(
            requestId = dto.requestId,
            kind = kind,
            status = status,
            createdAtMs = dto.createdAtMs,
            resolvedAtMs = dto.resolvedAtMs,
        )
    }

    private fun parseSeverity(raw: String): TeacherMessageSeverity = when (raw) {
        "WARNING" -> TeacherMessageSeverity.WARNING
        else -> TeacherMessageSeverity.INFO
    }

    private fun fetchSessionStateRaw(
        client: OkHttpClient,
        endpoint: ExamServerEndpoint,
        sessionToken: String,
    ): Result<SessionStateDto> {
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/session/state")
            .header("Authorization", "Bearer $sessionToken")
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 401) {
                    return Result.failure(SessionExpiredException())
                }
                if (response.code == 403 && JsonSerialization.fromJson<ApiErrorDto>(body)?.code == "FORBIDDEN") {
                    return Result.failure(SessionForbiddenException())
                }
                if (!response.isSuccessful) {
                    return Result.failure(IOException("HTTP ${response.code}"))
                }
                val dto = JsonSerialization.fromJson<SessionStateDto>(body)
                    ?: return Result.failure(IOException("Invalid session state JSON"))
                latestSessionState = dto
                Result.success(dto)
            }
        } catch (e: IOException) {
            Result.failure(e)
        }
    }

    private fun toOpenApiPayloadMap(event: AnswerEvent): Map<String, Any?> {
        val parsed = JsonSerialization.fromJson<AnswerPayload>(event.payloadJson)
            ?: AnswerPayload(isCleared = true)
        val qType = event.questionType ?: questionTypesById[event.questionId] ?: inferQuestionType(parsed)
        return buildMap {
            put("type", qType.name)
            if (parsed.isCleared || parsed.isEmpty()) {
                put("cleared", true)
            } else {
                when (qType) {
                    QuestionType.SINGLE_CHOICE -> parsed.selectedOptionId?.let { put("selected", it) }
                    QuestionType.MULTIPLE_SELECT -> put("selected", parsed.selectedOptionIds)
                    QuestionType.TRUE_FALSE -> parsed.booleanAnswer?.let { put("value", it) }
                    QuestionType.SHORT_ANSWER -> parsed.textAnswer?.let { put("text", it) }
                }
            }
        }
    }

    private fun inferQuestionType(payload: AnswerPayload): QuestionType = when {
        payload.selectedOptionId != null -> QuestionType.SINGLE_CHOICE
        payload.selectedOptionIds.isNotEmpty() -> QuestionType.MULTIPLE_SELECT
        payload.booleanAnswer != null -> QuestionType.TRUE_FALSE
        else -> QuestionType.SHORT_ANSWER
    }

    private fun parseAcceptedAnswerDto(dto: AcceptedAnswerDto): AcceptedServerAnswer? {
        val map = dto.payload
        val cleared = map["cleared"] as? Boolean == true
        if (cleared) {
            return AcceptedServerAnswer(
                questionId = dto.questionId,
                payload = AnswerPayload(isCleared = true),
                updatedAtMs = dto.updatedAtMs,
            )
        }
        val typeStr = map["type"] as? String ?: return null
        val payload = when (typeStr) {
            "SINGLE_CHOICE" -> AnswerPayload(selectedOptionId = map["selected"] as? String)
            "MULTIPLE_SELECT" -> {
                val list = (map["selected"] as? List<*>)?.mapNotNull { it as? String }.orEmpty()
                AnswerPayload(selectedOptionIds = list)
            }
            "TRUE_FALSE" -> AnswerPayload(booleanAnswer = map["value"] as? Boolean)
            "SHORT_ANSWER" -> AnswerPayload(textAnswer = map["text"] as? String)
            else -> return null
        }
        return AcceptedServerAnswer(
            questionId = dto.questionId,
            payload = payload,
            updatedAtMs = dto.updatedAtMs,
        )
    }

    private fun parseExamStatus(raw: String): ExamStatus =
        runCatching { ExamStatus.valueOf(raw) }.getOrDefault(ExamStatus.ACTIVE)
}
