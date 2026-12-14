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
import com.example.core.model.TlsCertificateValidationException
import com.example.core.security.ReceiptSignatureVerifier
import com.example.core.security.SafeLogger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.ConnectionSpec
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.TlsVersion
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Locale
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
    private val clientCustomizer: (OkHttpClient.Builder) -> OkHttpClient.Builder = { it },
) : ExamServerApi {

    companion object {
        const val CLIENT_API_VERSION = 1
        const val MIN_SERVER_API_VERSION = 1
        private const val MAX_BATCH_EVENTS = 50
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val ALLOWED_ASSET_MIME_TYPES = setOf("image/png", "image/jpeg", "image/webp")
        private val STRICT_TLS_SPEC = ConnectionSpec.Builder(ConnectionSpec.MODERN_TLS)
            .tlsVersions(TlsVersion.TLS_1_3, TlsVersion.TLS_1_2)
            .build()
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

    private val liveSocketLock = Any()
    private var activeLiveWebSocket: WebSocket? = null
    private var activeLiveGeneration: Long = 0L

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

    fun updateActiveEndpoint(endpoint: ExamServerEndpoint) {
        activeEndpoint = endpoint
        activeClient = buildClient(endpoint) {}
        if (!endpoint.receiptPublicKeyBase64Url.isNullOrBlank()) {
            activeReceiptPublicKey = endpoint.receiptPublicKeyBase64Url
        }
        val fp = endpoint.certFingerprint
        if (!fp.isNullOrBlank()) {
            activeVerificationCode = VerificationCodeGenerator.compute(endpoint.joinCode, fp)
        }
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
        val builder = OkHttpClient.Builder()
            .sslSocketFactory(tls.sslSocketFactory, tls.trustManager)
            .hostnameVerifier(tls.hostnameVerifier)
            .connectionSpecs(listOf(STRICT_TLS_SPEC))
            .connectTimeout(15, TimeUnit.SECONDS)
            // Tolerate server's 30s write timeout / 15s read timeout on slow classroom Wi-Fi
            .readTimeout(30, TimeUnit.SECONDS)
            .writeTimeout(20, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
        return clientCustomizer(builder).build()
    }

    private fun baseHttpsUrl(endpoint: ExamServerEndpoint): String =
        "https://${endpoint.host}:${endpoint.port}"

    private fun requireClientAndEndpoint(): Pair<OkHttpClient, ExamServerEndpoint> {
        val endpoint = activeEndpoint
            ?: throw IllegalStateException("No exam server endpoint configured.")
        val client = activeClient ?: buildClient(endpoint) {}.also { activeClient = it }
        return client to endpoint
    }

    private fun parseRetryAfterMs(response: Response, err: ApiErrorDto? = null): Long? {
        val fromBody = err?.retryAfterMs?.takeIf { it > 0L }
        if (fromBody != null) return fromBody
        val rawHeader = response.header("Retry-After")?.trim().orEmpty()
        if (rawHeader.isEmpty()) return null
        rawHeader.toLongOrNull()?.let { seconds ->
            val ms = seconds.coerceAtLeast(0L) * 1000L
            return if (ms == 0L && response.code == 429) 1000L else ms
        }
        val parsedDateMs = runCatching {
            val fmt = SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz", Locale.US)
            fmt.parse(rawHeader)?.time
        }.getOrNull() ?: return null
        return (parsedDateMs - System.currentTimeMillis()).coerceAtLeast(1000L)
    }

    private fun buildApiHttpException(
        response: Response,
        body: String,
        defaultCodePrefix: String,
        defaultMessage: String,
    ): ApiHttpException {
        val err = JsonSerialization.fromJson<ApiErrorDto>(body)
        val retryAfterMs = if (response.code == 429 || err?.retryAfterMs != null) {
            parseRetryAfterMs(response, err)
        } else {
            null
        }
        val fallbackCode = if (response.code == 429) "RATE_LIMITED" else "$defaultCodePrefix-${response.code}"
        return ApiHttpException(
            httpCode = response.code,
            errorCode = err?.code ?: fallbackCode,
            serverMessage = err?.message ?: defaultMessage,
            retryable = (response.code == 429) || (err?.retryable ?: (response.code >= 500)),
            retryAfterMs = retryAfterMs,
        )
    }

    private fun mapIoException(e: IOException): IOException =
        if (e.isTlsCertificateError()) {
            TlsCertificateValidationException(
                supportCode = "ERR-TLS-02",
                message = e.message ?: "TLS certificate verification failed",
                cause = e,
            )
        } else {
            e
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
                    val retryMs = parseRetryAfterMs(response, err)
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
        } catch (e: IOException) {
            if (e.isTlsCertificateError()) {
                SafeLogger.warn("TLS verification failed during /v1/hello: ${e.javaClass.simpleName}")
                ServerConnectionResult.CertificateMismatch("ERR-TLS-02")
            } else {
                SafeLogger.warn("Network failure during /v1/hello: ${e.javaClass.simpleName}")
                ServerConnectionResult.NetworkError("ERR-NET-01", e.message ?: "Server unreachable")
            }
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
                    429 -> StudentLoginResult.RateLimited("ERR-RATE-429", parseRetryAfterMs(response, err))
                    else -> StudentLoginResult.NetworkError("ERR-NET-${response.code}", err?.message.orEmpty())
                }
            }
        } catch (e: IOException) {
            if (e.isTlsCertificateError()) {
                SafeLogger.warn("TLS verification failed during /v1/login: ${e.javaClass.simpleName}")
                StudentLoginResult.CertificateMismatch("ERR-TLS-02")
            } else {
                SafeLogger.warn("Network failure during /v1/login: ${e.javaClass.simpleName}")
                StudentLoginResult.NetworkError("ERR-NET-04", e.message ?: "Server unreachable")
            }
        }
    }

    override suspend fun confirmIdentity(sessionToken: String, confirmed: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse { return@withContext false }
            val bearer = ClientInputValidator.buildBearerAuthorizationHeader(sessionToken)
            val path = if (confirmed) "/v1/session/confirm" else "/v1/session/not-me"
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}$path")
                .header("Authorization", bearer)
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
                    if (response.code == 429) {
                        throw buildApiHttpException(
                            response = response,
                            body = body,
                            defaultCodePrefix = "ERR-RATE",
                            defaultMessage = "Too many requests",
                        )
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
            } catch (e: ApiHttpException) {
                throw e
            } catch (e: IOException) {
                if (e.isTlsCertificateError()) {
                    throw mapIoException(e)
                }
                false
            }
        }

    override suspend fun fetchExam(sessionToken: String): Result<ExamPackage> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext Result.failure(it) }

        val sessionState = latestSessionState ?: fetchSessionStateRaw(client, endpoint, bearer)
            .getOrElse { return@withContext Result.failure(it) }

        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/exam")
            .header("Authorization", bearer)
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
                    return@withContext Result.failure(
                        buildApiHttpException(
                            response = response,
                            body = body,
                            defaultCodePrefix = "ERR-EXAM",
                            defaultMessage = "Exam is not currently available.",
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
            Result.failure(mapIoException(e))
        }
    }

    override suspend fun sendHeartbeat(sessionToken: String): Result<HeartbeatResponse> =
        withContext(Dispatchers.IO) {
            val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
                return@withContext Result.failure(it)
            }
            val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
                .getOrElse { return@withContext Result.failure(it) }

            val reqJson = JsonSerialization.toJson(
                HeartbeatRequestDto(
                    sessionId = activeSessionId,
                    lastKnownSequence = lastKnownSeq,
                )
            )
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}/v1/heartbeat")
                .header("Authorization", bearer)
                .post(reqJson.toRequestBody(JSON_MEDIA_TYPE))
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
                        return@withContext Result.failure(
                            buildApiHttpException(
                                response = response,
                                body = body,
                                defaultCodePrefix = "ERR-HB",
                                defaultMessage = "HTTP ${response.code}",
                            )
                        )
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
                Result.failure(mapIoException(e))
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
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext Result.failure(it) }

        val allAcks = mutableListOf<AnswerAck>()
        var highestConsumedSeq = lastKnownSeq
        var latestServerTimeMs = 0L
        val eventLookup = events.associateBy { it.eventId }

        for (chunk in events.chunked(MAX_BATCH_EVENTS)) {
            val dtoEvents = runCatching {
                chunk.map { event ->
                    val payloadMap = toOpenApiPayloadMap(event)
                    AnswerEventDto(
                        eventId = ClientInputValidator.requireValidClientId(event.eventId, "eventId"),
                        examId = ClientInputValidator.requireValidClientId(
                            event.examId,
                            "examId",
                            ClientInputValidator.MAX_RESOURCE_ID_LENGTH,
                        ),
                        sessionId = ClientInputValidator.requireValidClientId(
                            event.sessionId,
                            "sessionId",
                            ClientInputValidator.MAX_RESOURCE_ID_LENGTH,
                        ),
                        questionId = ClientInputValidator.requireValidClientId(
                            event.questionId,
                            "questionId",
                            ClientInputValidator.MAX_RESOURCE_ID_LENGTH,
                        ),
                        sequenceNumber = event.sequenceNumber,
                        clientTimestampMs = event.clientTimestampMs,
                        schemaVersion = event.schemaVersion,
                        payload = payloadMap,
                    )
                }
            }.getOrElse { return@withContext Result.failure(it) }

            val bodyJson = JsonSerialization.toJson(AnswerBatchRequestDto(dtoEvents))
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}/v1/answers")
                .header("Authorization", bearer)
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
                        return@withContext Result.failure(
                            buildApiHttpException(
                                response = response,
                                body = respBody,
                                defaultCodePrefix = "ERR-HTTP",
                                defaultMessage = "HTTP ${response.code}",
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
                return@withContext Result.failure(mapIoException(e))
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
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext Result.failure(it) }

        fetchSessionStateRaw(client, endpoint, bearer).map { dto ->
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
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse {
                return@withContext SubmissionResult.ServerRejected(
                    supportCode = "ERR-AUTH-EXPIRED",
                    message = "Your session expired or was reset by your teacher. Sign in again with your PIN.",
                )
            }
        val validKey = runCatching {
            ClientInputValidator.requireValidClientId(request.idempotencyKey, "idempotencyKey")
        }.getOrElse {
            return@withContext SubmissionResult.ServerRejected(
                supportCode = "ERR-SUB-INVALID",
                message = "Invalid submission idempotency key.",
            )
        }
        val bodyJson = JsonSerialization.toJson(
            SubmissionRequestDto(
                sessionId = request.sessionId,
                idempotencyKey = validKey,
            )
        )
        val httpReq = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/submission")
            .header("Authorization", bearer)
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
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse {
                return@withContext SubmissionResult.ServerRejected(
                    supportCode = "ERR-AUTH-EXPIRED",
                    message = "Your session expired or was reset by your teacher. Sign in again with your PIN.",
                )
            }
        val httpReq = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/submission")
            .header("Authorization", bearer)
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
                if (response.code == 429) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(body)
                    val retryMs = parseRetryAfterMs(response, err)
                    return SubmissionResult.PendingConnection(
                        supportCode = "ERR-RATE-429",
                        retryAfterMs = retryMs,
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
            if (e.isTlsCertificateError()) {
                SubmissionResult.PendingConnection("ERR-TLS-02")
            } else {
                SubmissionResult.PendingConnection("ERR-SUB-10")
            }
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
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext Result.failure(it) }

        for (chunk in events.chunked(MAX_BATCH_EVENTS)) {
            val dtoEvents = runCatching {
                chunk.map { event ->
                    LifecycleEventDto(
                        eventId = ClientInputValidator.requireValidClientId(event.eventId, "eventId"),
                        type = event.type.name,
                        clientTimestampMs = event.clientTimestampMs,
                        durationMs = event.durationMs,
                    )
                }
            }.getOrElse { return@withContext Result.failure(it) }

            val bodyJson = JsonSerialization.toJson(LifecycleBatchRequestDto(events = dtoEvents))
            val request = Request.Builder()
                .url("${baseHttpsUrl(endpoint)}/v1/lifecycle-events")
                .header("Authorization", bearer)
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
                        return@withContext Result.failure(
                            buildApiHttpException(
                                response = response,
                                body = respBody,
                                defaultCodePrefix = "ERR-LIFECYCLE",
                                defaultMessage = "HTTP ${response.code}",
                            )
                        )
                    }
                }
            } catch (e: IOException) {
                return@withContext Result.failure(mapIoException(e))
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
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext HelpRequestSubmitResult.Unauthorized }
        val validRequestId = runCatching {
            ClientInputValidator.requireValidClientId(requestId, "requestId")
        }.getOrElse {
            return@withContext HelpRequestSubmitResult.Rejected("Invalid requestId")
        }
        val bodyJson = JsonSerialization.toJson(
            HelpRequestCreateDto(
                requestId = validRequestId,
                kind = kind.name,
            )
        )
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/help-request")
            .header("Authorization", bearer)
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
                    val retryMs = parseRetryAfterMs(response, err)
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
            if (e.isTlsCertificateError()) {
                HelpRequestSubmitResult.TlsError
            } else {
                HelpRequestSubmitResult.NetworkUnavailable
            }
        }
    }

    override suspend fun getLatestHelpRequest(
        sessionToken: String,
    ): Result<HelpRequestRecord?> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext Result.failure(it) }

        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/help-request")
            .header("Authorization", bearer)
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
                                buildApiHttpException(
                                    response = response,
                                    body = respBody,
                                    defaultCodePrefix = "ERR-HELP",
                                    defaultMessage = "HTTP ${response.code}",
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
            Result.failure(mapIoException(e))
        }
    }

    override suspend fun fetchMessages(
        sessionToken: String,
        afterSeq: Long,
    ): Result<MessagesPage> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext Result.failure(it) }

        val safeAfter = afterSeq.coerceAtLeast(0L)
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/messages?after=$safeAfter")
            .header("Authorization", bearer)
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
                        buildApiHttpException(
                            response = response,
                            body = respBody,
                            defaultCodePrefix = "ERR-MSG",
                            defaultMessage = "HTTP ${response.code}",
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
            Result.failure(mapIoException(e))
        }
    }

    override suspend fun fetchAssetBytes(
        sessionToken: String,
        assetId: String,
    ): Result<ByteArray> = withContext(Dispatchers.IO) {
        val (client, endpoint) = runCatching { requireClientAndEndpoint() }.getOrElse {
            return@withContext Result.failure(it)
        }
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse { return@withContext Result.failure(it) }
        val validAssetId = runCatching { ClientInputValidator.requireValidAssetId(assetId) }
            .getOrElse { return@withContext Result.failure(it) }

        val url = baseHttpsUrl(endpoint).toHttpUrl().newBuilder()
            .addPathSegment("v1")
            .addPathSegment("assets")
            .addPathSegment(validAssetId)
            .build()

        val request = Request.Builder()
            .url(url)
            .header("Authorization", bearer)
            .header("Accept", "image/png, image/jpeg, image/webp")
            .get()
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (response.code == 401) {
                    return@withContext Result.failure(SessionExpiredException())
                }
                if (!response.isSuccessful) {
                    val errBody = response.body?.string().orEmpty()
                    val err = JsonSerialization.fromJson<ApiErrorDto>(errBody)
                    if (response.code == 403 && err?.code == "FORBIDDEN") {
                        return@withContext Result.failure(SessionForbiddenException())
                    }
                    return@withContext Result.failure(
                        buildApiHttpException(
                            response = response,
                            body = errBody,
                            defaultCodePrefix = "ERR-ASSET",
                            defaultMessage = "Asset request failed (HTTP ${response.code})",
                        )
                    )
                }

                val rawContentType = response.header("Content-Type")
                    ?: response.body?.contentType()?.toString()
                val mimeType = rawContentType?.substringBefore(';')?.trim()?.lowercase()
                if (mimeType !in ALLOWED_ASSET_MIME_TYPES) {
                    return@withContext Result.failure(
                        IOException("Unsupported asset content type: ${mimeType ?: "missing"}")
                    )
                }

                val bytes = response.body?.bytes()
                    ?.takeIf { it.isNotEmpty() }
                    ?: return@withContext Result.failure(IOException("Empty asset body"))
                Result.success(bytes)
            }
        } catch (e: IOException) {
            Result.failure(mapIoException(e))
        }
    }

    private sealed interface WsSocketOutcome {
        data object Stop : WsSocketOutcome
        data class Retry(
            val minBackoffFailures: Int = 1,
            val retryAfterMs: Long? = null,
        ) : WsSocketOutcome
    }

    override fun observeLiveEvents(sessionToken: String): Flow<LiveServerEvent> = callbackFlow {
        val endpoint = activeEndpoint
        val client = activeClient
        if (endpoint == null || client == null) {
            close()
            return@callbackFlow
        }
        val bearer = runCatching { ClientInputValidator.buildBearerAuthorizationHeader(sessionToken) }
            .getOrElse {
                close()
                return@callbackFlow
            }

        val myGeneration = synchronized(liveSocketLock) {
            activeLiveGeneration += 1L
            activeLiveWebSocket?.close(1000, "Replaced")
            activeLiveWebSocket = null
            activeLiveGeneration
        }

        val reconnectJob = launch(Dispatchers.IO) {
            try {
                var failures = 0
                var hasConnectedOnce = false
                while (isActive && isCurrentLiveGeneration(myGeneration)) {
                    val request = Request.Builder()
                        .url("wss://${endpoint.host}:${endpoint.port}/v1/live")
                        .header("Authorization", bearer)
                        .build()

                    val socketOutcome = CompletableDeferred<WsSocketOutcome>()
                    val ws = client.newWebSocket(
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

                            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                                val safeReplyCode = if (
                                    code in 1000..4999 &&
                                    code !in 1004..1006 &&
                                    code != 1015
                                ) {
                                    code
                                } else {
                                    1000
                                }
                                webSocket.close(safeReplyCode, null)
                            }

                            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                                clearActiveWebSocketIfSame(webSocket)
                                when (code) {
                                    1008, 4401 -> {
                                        // Evicted duplicate / policy violation: never tight-loop; fall back to REST polling
                                        trySend(LiveServerEvent.ConnectionDegraded(closeCode = code))
                                        socketOutcome.complete(WsSocketOutcome.Stop)
                                    }
                                    1000 -> {
                                        socketOutcome.complete(WsSocketOutcome.Stop)
                                    }
                                    1013 -> {
                                        // Global connection cap: exponential backoff + REST polling fallback
                                        trySend(LiveServerEvent.ConnectionDegraded(closeCode = 1013))
                                        socketOutcome.complete(WsSocketOutcome.Retry(minBackoffFailures = 2))
                                    }
                                    else -> {
                                        trySend(LiveServerEvent.ConnectionDegraded(closeCode = code))
                                        socketOutcome.complete(WsSocketOutcome.Retry(minBackoffFailures = 1))
                                    }
                                }
                            }

                            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                                clearActiveWebSocketIfSame(webSocket)
                                if (t.isTlsCertificateError()) {
                                    trySend(LiveServerEvent.TlsPinFailed("ERR-TLS-02"))
                                    socketOutcome.complete(WsSocketOutcome.Stop)
                                    return
                                }
                                val code = response?.code
                                when (code) {
                                    403 -> {
                                        trySend(LiveServerEvent.SessionRevoked(SessionRevokeReason.FORBIDDEN))
                                        socketOutcome.complete(WsSocketOutcome.Stop)
                                    }
                                    401 -> {
                                        trySend(LiveServerEvent.SessionRevoked(SessionRevokeReason.EXPIRED_OR_UNKNOWN))
                                        socketOutcome.complete(WsSocketOutcome.Stop)
                                    }
                                    429, 503 -> {
                                        val retryMs = parseRetryAfterMs(response)
                                        trySend(
                                            LiveServerEvent.ConnectionDegraded(
                                                retryAfterMs = retryMs,
                                                closeCode = code,
                                            )
                                        )
                                        socketOutcome.complete(
                                            WsSocketOutcome.Retry(
                                                minBackoffFailures = 2,
                                                retryAfterMs = retryMs,
                                            )
                                        )
                                    }
                                    else -> {
                                        trySend(LiveServerEvent.ConnectionDegraded(closeCode = code))
                                        socketOutcome.complete(WsSocketOutcome.Retry(minBackoffFailures = 1))
                                    }
                                }
                            }
                        },
                    )

                    val stillOwner = synchronized(liveSocketLock) {
                        if (activeLiveGeneration == myGeneration) {
                            activeLiveWebSocket = ws
                            true
                        } else {
                            false
                        }
                    }
                    if (!stillOwner) {
                        ws.close(1000, "Superseded")
                        break
                    }

                    val outcome = socketOutcome.await()
                    if (outcome is WsSocketOutcome.Stop || !isActive || !isCurrentLiveGeneration(myGeneration)) {
                        break
                    }

                    val retryOutcome = outcome as WsSocketOutcome.Retry
                    failures = maxOf(failures + 1, retryOutcome.minBackoffFailures)
                    val base = min(60_000L, 1000L * (1L shl min(failures - 1, 6)))
                    val jitter = Random.nextDouble(-0.20, 0.20)
                    val jitteredMs = (base * (1.0 + jitter)).roundToLong().coerceIn(800L, 72_000L)
                    val waitMs = maxOf(jitteredMs, retryOutcome.retryAfterMs ?: 0L)
                    delay(waitMs)
                }
            } finally {
                close()
            }
        }

        awaitClose {
            reconnectJob.cancel()
            synchronized(liveSocketLock) {
                if (activeLiveGeneration == myGeneration) {
                    activeLiveWebSocket?.close(1000, "Session ended")
                    activeLiveWebSocket = null
                }
            }
        }
    }

    private fun isCurrentLiveGeneration(generation: Long): Boolean =
        synchronized(liveSocketLock) { activeLiveGeneration == generation }

    private fun clearActiveWebSocketIfSame(socket: WebSocket) {
        synchronized(liveSocketLock) {
            if (activeLiveWebSocket === socket) {
                activeLiveWebSocket = null
            }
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
        bearerHeader: String,
    ): Result<SessionStateDto> {
        val request = Request.Builder()
            .url("${baseHttpsUrl(endpoint)}/v1/session/state")
            .header("Authorization", bearerHeader)
            .get()
            .build()

        return try {
            client.newCall(request).execute().use { response ->
                val body = response.body?.string().orEmpty()
                if (response.code == 401) {
                    return Result.failure(SessionExpiredException())
                }
                if (!response.isSuccessful) {
                    val err = JsonSerialization.fromJson<ApiErrorDto>(body)
                    if (response.code == 403 && err?.code == "FORBIDDEN") {
                        return Result.failure(SessionForbiddenException())
                    }
                    return Result.failure(
                        buildApiHttpException(
                            response = response,
                            body = body,
                            defaultCodePrefix = "ERR-STATE",
                            defaultMessage = "HTTP ${response.code}",
                        )
                    )
                }
                val dto = JsonSerialization.fromJson<SessionStateDto>(body)
                    ?: return Result.failure(IOException("Invalid session state JSON"))
                latestSessionState = dto
                Result.success(dto)
            }
        } catch (e: IOException) {
            Result.failure(mapIoException(e))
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
