package com.example

import com.example.core.data.ExamRepository
import com.example.core.data.SessionStateEntity
import com.example.core.model.AnswerEvent
import com.example.core.model.AnswerPayload
import com.example.core.model.ApiHttpException
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.HeartbeatResponse
import com.example.core.model.HelpRequestKind
import com.example.core.model.HelpRequestRecord
import com.example.core.model.HelpRequestSubmitResult
import com.example.core.model.JsonSerialization
import com.example.core.model.LiveServerEvent
import com.example.core.model.MessagesPage
import com.example.core.model.ObservableEvent
import com.example.core.model.ObservableEventType
import com.example.core.model.Question
import com.example.core.model.QuestionType
import com.example.core.model.SaveState
import com.example.core.model.ServerConnectionResult
import com.example.core.model.SessionExpiredException
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionRequest
import com.example.core.model.SubmissionResult
import com.example.core.model.TeacherMessage
import com.example.core.model.TeacherMessageSeverity
import com.example.core.model.TlsCertificateValidationException
import com.example.core.network.CertificatePinMismatchException
import com.example.core.network.ClientInputValidator
import com.example.core.network.ExamServerApi
import com.example.core.network.FakeExamServer
import com.example.core.network.HttpExamServerApi
import com.example.core.network.SpkiCertificatePinVerifier
import com.example.core.network.isTlsCertificateError
import com.example.core.time.ServerClock
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withTimeout
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okhttp3.TlsVersion
import org.bouncycastle.asn1.ASN1Integer
import org.bouncycastle.asn1.DERSequence
import org.bouncycastle.asn1.pkcs.PKCSObjectIdentifiers
import org.bouncycastle.asn1.x500.X500Name
import org.bouncycastle.asn1.x509.AlgorithmIdentifier
import org.bouncycastle.asn1.x509.SubjectPublicKeyInfo
import org.bouncycastle.asn1.x509.Time
import org.bouncycastle.asn1.x509.V3TBSCertificateGenerator
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.BufferedReader
import java.io.ByteArrayInputStream
import java.io.InputStreamReader
import java.math.BigInteger
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Security
import java.security.Signature
import java.security.cert.CertificateExpiredException
import java.security.cert.CertificateFactory
import java.security.cert.CertificateNotYetValidException
import java.security.cert.X509Certificate
import java.util.Base64
import java.util.Date
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLServerSocket

class Phase2SecurityHardeningTest {

    private val testEndpoint = ExamServerEndpoint(
        host = "192.168.1.40",
        port = 8443,
        joinCode = "BIO-101",
        certFingerprint = FakeExamServer.EXPECTED_FINGERPRINT,
        joinedViaQr = true,
        receiptPublicKeyBase64Url = "A6EHv_POEL4dcN0Y50vAmWfk1jCbpQ1fHdyGZBJVMbg",
    )

    private val forbiddenQueryParamNames = setOf(
        "token",
        "sessiontoken",
        "admintoken",
        "access_token",
        "pin",
        "password",
    )

    // -------------------------------------------------------------------------
    // 1. Strict Bearer Authentication & No Query-String Tokens
    // -------------------------------------------------------------------------

    @Test
    fun `bearer auth builder trims valid token and rejects whitespace or control chars`() {
        assertEquals("Bearer tok_abc-123", ClientInputValidator.buildBearerAuthorizationHeader("  tok_abc-123  "))

        val invalidTokens = listOf("", "   ", "tok\n123", "tok\r123", "tok 123", "tok\u0000123")
        for (bad in invalidTokens) {
            var threw = false
            try {
                ClientInputValidator.buildBearerAuthorizationHeader(bad)
            } catch (_: SessionExpiredException) {
                threw = true
            }
            assertTrue("Expected malformed token to throw SessionExpiredException", threw)
        }
    }

    @Test
    fun `all authenticated HTTP calls send strict Bearer header and no query-string credentials`() = runBlocking {
        val capturedRequests = CopyOnWriteArrayList<Request>()
        val interceptor = Interceptor { chain ->
            val req = chain.request()
            capturedRequests.add(req)
            val path = req.url.encodedPath
            val json = when {
                path == "/v1/session/confirm" -> """{"examId":"ex_1","sessionId":"ses_1","identityConfirmed":true,"examStatus":"ACTIVE","serverTimeMs":1000,"studentDeadlineMs":99000,"lastAcceptedSequence":0}"""
                path == "/v1/session/state" -> """{"examId":"ex_1","sessionId":"ses_1","identityConfirmed":true,"examStatus":"ACTIVE","serverTimeMs":1000,"studentDeadlineMs":99000,"lastAcceptedSequence":0}"""
                path == "/v1/exam" -> """{"examId":"ex_1","title":"Bio","schemaVersion":1,"questions":[]}"""
                path == "/v1/heartbeat" -> """{"serverTimeMs":1000,"studentDeadlineMs":99000,"examStatus":"ACTIVE","latestMessageSeq":0,"helpRequestOpen":false}"""
                path == "/v1/answers" -> """{"acks":[{"eventId":"evt-1","status":"ACCEPTED"}],"lastAcceptedSequence":1,"serverTimeMs":1000}"""
                path == "/v1/submission" -> """{"state":"PENDING"}"""
                path == "/v1/lifecycle-events" -> """{"accepted":1}"""
                path == "/v1/help-request" -> """{"requestId":"req-1","kind":"NEED_HELP","status":"OPEN","createdAtMs":1000}"""
                path == "/v1/messages" -> """{"messages":[],"latestMessageSeq":0,"hasMore":false}"""
                path.startsWith("/v1/assets/") -> ""
                else -> "{}"
            }
            if (path.startsWith("/v1/assets/")) {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "image/png")
                    .body(byteArrayOf(1, 2, 3, 4).toResponseBody("image/png".toMediaType()))
                    .build()
            } else {
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(json.toResponseBody("application/json".toMediaType()))
                    .build()
            }
        }

        val api = HttpExamServerApi(clientCustomizer = { it.addInterceptor(interceptor) })
        api.configureRestoredSession(
            endpoint = testEndpoint,
            studentId = "S1001",
            studentName = "Sara",
            exam = ExamPackage("ex_1", "ses_1", "Bio", false, emptyList(), 1000L, 99000L, 0, ExamStatus.ACTIVE),
            lastKnownSequence = 0L,
            answeredCount = 0,
        )

        val token = "tok_secret_value"
        assertTrue(api.confirmIdentity(token, true))
        assertTrue(api.fetchExam(token).isSuccess)
        assertTrue(api.sendHeartbeat(token).isSuccess)
        assertTrue(
            api.submitAnswerBatch(
                token,
                listOf(
                    AnswerEvent(
                        eventId = "evt-1",
                        examId = "ex_1",
                        sessionId = "ses_1",
                        questionId = "q_1",
                        payloadJson = """{"selectedOptionId":"a"}""",
                        sequenceNumber = 1L,
                        clientTimestampMs = 1000L,
                        questionType = QuestionType.SINGLE_CHOICE,
                    )
                ),
            ).isSuccess
        )
        assertTrue(api.resyncState(token, 0L).isSuccess)
        api.submitExam(token, SubmissionRequest("ex_1", "ses_1", "idem-1", 1L))
        api.pollSubmissionStatus(token, SubmissionRequest("ex_1", "ses_1", "idem-1", 1L))
        assertTrue(api.reportObservableEvent(token, ObservableEvent("life-1", ObservableEventType.APP_BACKGROUNDED, 1000L)).isSuccess)
        assertTrue(api.submitHelpRequest(token, "req-1", HelpRequestKind.NEED_HELP) is HelpRequestSubmitResult.ActiveOrResolved)
        assertTrue(api.getLatestHelpRequest(token).isSuccess)
        assertTrue(api.fetchMessages(token, 0L).isSuccess)
        assertTrue(api.fetchAssetBytes(token, "diagram-01").isSuccess)

        assertTrue("Expected all endpoints to be called", capturedRequests.size >= 12)
        for (req in capturedRequests) {
            val authHeader = req.header("Authorization")
            assertEquals("Strict Bearer header required for ${req.url.encodedPath}", "Bearer $token", authHeader)
            for (paramName in req.url.queryParameterNames) {
                assertFalse(
                    "Forbidden credential query param '$paramName' on ${req.url}",
                    paramName.lowercase() in forbiddenQueryParamNames,
                )
            }
        }
    }

    // -------------------------------------------------------------------------
    // 2. Active-Only Exam Assets, ID Bounds & MIME Type Enforcement
    // -------------------------------------------------------------------------

    @Test
    fun `client input validator enforces printable ID bounds and safe asset paths`() {
        assertTrue(ClientInputValidator.isValidClientId("a".repeat(64)))
        assertFalse(ClientInputValidator.isValidClientId("a".repeat(65)))
        assertFalse(ClientInputValidator.isValidClientId("id\nnewline"))
        assertFalse(ClientInputValidator.isValidClientId("id with space"))
        assertFalse(ClientInputValidator.isValidClientId(""))

        assertTrue(ClientInputValidator.isValidAssetId("img_cell_01.png"))
        assertTrue(ClientInputValidator.isValidAssetId("a".repeat(128)))
        assertFalse(ClientInputValidator.isValidAssetId("a".repeat(129)))
        assertFalse(ClientInputValidator.isValidAssetId("../secret"))
        assertFalse(ClientInputValidator.isValidAssetId("folder/file"))
        assertFalse(ClientInputValidator.isValidAssetId("asset?token=1"))
        assertFalse(ClientInputValidator.isValidAssetId("."))
        assertFalse(ClientInputValidator.isValidAssetId(".."))
    }

    @Test
    fun `fetchAssetBytes accepts only png jpeg webp and surfaces 409 when exam is not active`() = runBlocking {
        var nextStatus = 200
        var nextContentType = "image/png"
        var nextBody = byteArrayOf(10, 20, 30)
        var lastAcceptHeader: String? = null

        val api = HttpExamServerApi(
            clientCustomizer = { builder ->
                builder.addInterceptor { chain ->
                    val req = chain.request()
                    lastAcceptHeader = req.header("Accept")
                    Response.Builder()
                        .request(req)
                        .protocol(Protocol.HTTP_1_1)
                        .code(nextStatus)
                        .message("Mock")
                        .header("Content-Type", nextContentType)
                        .body(nextBody.toResponseBody(nextContentType.toMediaType()))
                        .build()
                }
            }
        )
        api.configureRestoredSession(
            endpoint = testEndpoint,
            studentId = "S1001",
            studentName = "Sara",
            exam = ExamPackage("ex_1", "ses_1", "Bio", false, emptyList(), 1000L, 99000L, 0, ExamStatus.ACTIVE),
            lastKnownSequence = 0L,
            answeredCount = 0,
        )

        for (allowedMime in listOf("image/png", "image/jpeg", "image/webp; charset=binary")) {
            nextStatus = 200
            nextContentType = allowedMime
            nextBody = byteArrayOf(1, 2, 3, 4)
            val ok = api.fetchAssetBytes("tok", "diagram_1")
            assertTrue("Expected $allowedMime to be accepted", ok.isSuccess)
            assertArrayEquals(byteArrayOf(1, 2, 3, 4), ok.getOrThrow())
            assertEquals("image/png, image/jpeg, image/webp", lastAcceptHeader)
        }

        // Disallowed MIME types (e.g. SVG / HTML)
        for (badMime in listOf("image/svg+xml", "text/html")) {
            nextStatus = 200
            nextContentType = badMime
            nextBody = "<svg/>".toByteArray()
            val bad = api.fetchAssetBytes("tok", "diagram_1")
            assertTrue("Expected $badMime to be rejected", bad.isFailure)
        }

        // 409 EXAM_NOT_STARTED
        nextStatus = 409
        nextContentType = "application/json"
        nextBody = """{"code":"EXAM_NOT_STARTED","message":"Wait for start"}""".toByteArray()
        val conflict = api.fetchAssetBytes("tok", "diagram_1")
        assertTrue(conflict.isFailure)
        val err = conflict.exceptionOrNull() as ApiHttpException
        assertEquals(409, err.httpCode)
        assertEquals("EXAM_NOT_STARTED", err.errorCode)
    }

    @Test
    fun `repository gates fetchAssetBytes strictly on ExamStatus ACTIVE`() = runTest {
        val assetCalls = AtomicInteger(0)
        val fakeApi = object : ExamServerApi by FakeExamServer() {
            override suspend fun fetchAssetBytes(sessionToken: String, assetId: String): Result<ByteArray> {
                assetCalls.incrementAndGet()
                return Result.success(byteArrayOf(7, 8, 9))
            }
        }
        val dao = FakeExamDao()
        val clock = ServerClock(elapsedRealtimeMs = { 1000L }, wallClockMs = { 1000L })
        val repo = ExamRepository(dao = dao, serverApi = fakeApi, crypto = TestPayloadCrypto(), serverClock = clock)
        val login = repo.login(testEndpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        repo.confirmIdentityAndLoadExam(testEndpoint, login, confirmed = true).getOrThrow()

        for (blockedStatus in listOf(ExamStatus.NOT_STARTED, ExamStatus.PAUSED, ExamStatus.ENDED)) {
            clock.syncFromServer(1000L, 90_000L, 0, blockedStatus)
            val res = repo.fetchAssetBytes("img_1")
            assertTrue("Asset fetch must be blocked during $blockedStatus", res.isFailure)
            assertEquals(0, assetCalls.get())
        }

        clock.syncFromServer(1000L, 90_000L, 0, ExamStatus.ACTIVE)
        val ok = repo.fetchAssetBytes("img_1")
        assertTrue(ok.isSuccess)
        assertEquals(1, assetCalls.get())
    }

    // -------------------------------------------------------------------------
    // 3. Rate-Limit (429 + Retry-After) & TLS/Timeout Strictness
    // -------------------------------------------------------------------------

    @Test
    fun `HttpExamServerApi enforces TLS 1_2 and 1_3 spec and generous Wi-Fi timeouts`() {
        lateinit var builtClient: okhttp3.OkHttpClient
        val api = HttpExamServerApi(clientCustomizer = { builder ->
            val preview = builder.build()
            builtClient = preview
            builder
        })
        api.updateActiveEndpoint(testEndpoint)

        assertTrue(builtClient.readTimeoutMillis >= 30_000)
        assertTrue(builtClient.writeTimeoutMillis >= 15_000)
        val tlsVersions = builtClient.connectionSpecs.flatMap { it.tlsVersions.orEmpty() }.toSet()
        assertTrue(TlsVersion.TLS_1_3 in tlsVersions)
        assertTrue(TlsVersion.TLS_1_2 in tlsVersions)
        assertFalse(TlsVersion.TLS_1_0 in tlsVersions)
        assertFalse(TlsVersion.TLS_1_1 in tlsVersions)
    }

    @Test
    fun `HttpExamServerApi parses 429 Retry-After cleanly across endpoints`() = runBlocking {
        val api = HttpExamServerApi(
            clientCustomizer = { builder ->
                builder.addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(429)
                        .message("Too Many Requests")
                        .header("Retry-After", "7")
                        .body("""{"code":"RATE_LIMITED","message":"Slow down","retryable":true}""".toResponseBody("application/json".toMediaType()))
                        .build()
                }
            }
        )
        api.updateActiveEndpoint(testEndpoint)

        val helloRes = api.connectAndCheckVersion(testEndpoint, 1) as ServerConnectionResult.RateLimited
        assertEquals(7_000L, helloRes.retryAfterMs)

        val loginRes = api.login(testEndpoint, "S1001", "1234") as StudentLoginResult.RateLimited
        assertEquals(7_000L, loginRes.retryAfterMs)

        val hbErr = api.sendHeartbeat("tok").exceptionOrNull() as ApiHttpException
        assertEquals(429, hbErr.httpCode)
        assertEquals(7_000L, hbErr.retryAfterMs)

        val subPost = api.submitExam("tok", SubmissionRequest("ex_1", "ses_1", "idem-1", 1L)) as SubmissionResult.PendingConnection
        assertEquals("ERR-RATE-429", subPost.supportCode)
        assertEquals(7_000L, subPost.retryAfterMs)

        val subPoll = api.pollSubmissionStatus("tok", SubmissionRequest("ex_1", "ses_1", "idem-1", 1L)) as SubmissionResult.PendingConnection
        assertEquals("ERR-RATE-429", subPoll.supportCode)
        assertEquals(7_000L, subPoll.retryAfterMs)
    }

    @Test
    fun `repository 429 handling preserves SAVED_ON_DEVICE and applies cooldown backoff`() = runTest {
        var nowMs = 1_000_000L
        val lifecycleCalls = AtomicInteger(0)
        val messageCalls = AtomicInteger(0)
        val helpPollCalls = AtomicInteger(0)

        val rateLimitedServer = object : ExamServerApi by FakeExamServer(timeProviderMs = { nowMs }) {
            override suspend fun sendHeartbeat(sessionToken: String): Result<HeartbeatResponse> =
                Result.failure(ApiHttpException(429, "RATE_LIMITED", "Too many heartbeats", true, retryAfterMs = 15_000L))

            override suspend fun reportObservableEventBatch(sessionToken: String, events: List<ObservableEvent>): Result<Unit> {
                lifecycleCalls.incrementAndGet()
                return Result.failure(ApiHttpException(429, "RATE_LIMITED", "Too many events", true, retryAfterMs = 12_000L))
            }

            override suspend fun fetchMessages(sessionToken: String, afterSeq: Long): Result<MessagesPage> {
                messageCalls.incrementAndGet()
                return Result.failure(ApiHttpException(429, "RATE_LIMITED", "Too many message fetches", true, retryAfterMs = 10_000L))
            }

            override suspend fun getLatestHelpRequest(sessionToken: String): Result<HelpRequestRecord?> {
                helpPollCalls.incrementAndGet()
                return Result.failure(ApiHttpException(429, "RATE_LIMITED", "Too many help polls", true, retryAfterMs = 10_000L))
            }
        }

        val dao = FakeExamDao()
        val repo = ExamRepository(
            dao = dao,
            serverApi = rateLimitedServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 5000L }, wallClockMs = { nowMs }),
            timeProviderMs = { nowMs },
            jitterFactorProvider = { 0.0 },
        )
        val login = repo.login(testEndpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        repo.confirmIdentityAndLoadExam(testEndpoint, login, confirmed = true).getOrThrow()

        // Save an answer locally (SAVED_ON_DEVICE)
        repo.saveAnswerLocally("exam_bio_101", login.sessionId, "q_1", AnswerPayload(selectedOptionId = "b"))

        // 429 on heartbeat keeps isConnected = true, does not turn SAVED_ON_DEVICE into NOT_CONNECTED, and sets retryAfter
        val hb = repo.sendHeartbeat()
        assertTrue(hb.isFailure)
        assertEquals(15_000L, repo.consumeHeartbeatRetryAfterMs())
        val syncSnapshot = repo.syncStatusFlow.first()
        assertTrue(syncSnapshot.isConnected)
        assertEquals("ERR-RATE-429", syncSnapshot.lastSyncErrorCode)
        assertEquals(SaveState.SAVED_ON_DEVICE.name, dao.getAnswersSnapshot().single().saveState)

        // Cooldown prevents tight retry loops for lifecycle events, messages, and help polls
        repo.reportObservableEvent(ObservableEventType.APP_BACKGROUNDED)
        repo.flushLifecycleEvents()
        assertEquals(1, lifecycleCalls.get())

        repo.syncTeacherMessagesIfNeeded(1L)
        repo.syncTeacherMessagesIfNeeded(1L)
        assertEquals(1, messageCalls.get())

        repo.syncHelpRequestStatus()
        repo.syncHelpRequestStatus()
        assertEquals(1, helpPollCalls.get())
    }

    // -------------------------------------------------------------------------
    // 4. /v1/live WebSocket Lifecycle, Limits & Pre-Confirm Message Gating
    // -------------------------------------------------------------------------

    @Test
    fun `repository gates teacher messages strictly until identityConfirmed is true`() = runTest {
        val messageFetchCount = AtomicInteger(0)
        val fakeServer = FakeExamServer()
        val countingServer = object : ExamServerApi by fakeServer {
            override suspend fun fetchMessages(sessionToken: String, afterSeq: Long): Result<MessagesPage> {
                messageFetchCount.incrementAndGet()
                return fakeServer.fetchMessages(sessionToken, afterSeq)
            }
        }
        val dao = FakeExamDao()
        val repo = ExamRepository(
            dao = dao,
            serverApi = countingServer,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 1000L }, wallClockMs = { 1000L }),
            timeProviderMs = { 1000L },
        )

        // Seed an unconfirmed session row (identityConfirmed = false)
        val login = repo.login(testEndpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        dao.upsertSession(
            SessionStateEntity(
                id = 1,
                endpointJson = JsonSerialization.toJson(testEndpoint),
                studentId = login.studentId,
                studentName = login.displayName,
                encryptedSessionToken = TestPayloadCrypto().encrypt(login.sessionToken),
                examId = login.examId,
                sessionId = login.sessionId,
                encryptedExamJson = "",
                serverTimeAtSyncMs = 1000L,
                elapsedAtSyncMs = 1000L,
                serverOffsetMs = 0L,
                deadlineEpochMs = 99_000L,
                extensionMinutes = 0,
                examStatus = ExamStatus.ACTIVE.name,
                identityConfirmed = false,
            )
        )

        val liveMsg = TeacherMessage(1L, "Hold until start", TeacherMessageSeverity.INFO, 1000L)
        repo.onLiveTeacherMessage(liveMsg)
        assertTrue("Pre-confirm live teacher.message must be ignored", dao.observeTeacherMessages().first().isEmpty())
        assertEquals(0, messageFetchCount.get())

        // After identity confirmation, teacher messages load and persist normally
        repo.confirmIdentityAndLoadExam(testEndpoint, login, confirmed = true).getOrThrow()
        repo.onLiveTeacherMessage(liveMsg)
        assertEquals(1, dao.observeTeacherMessages().first().size)
    }

    @Test
    fun `live WebSocket enforces single socket, Bearer upgrade header, and stops cleanly on 1008 or backs off on 1013`() = runBlocking {
        // Earlier Robolectric tests in the same Gradle worker JVM register Conscrypt globally, which fails
        // InetAddress reflection on JDK 21 without --add-opens. Temporarily use standard SunJSSE for this JVM test.
        val priorConscrypt = Security.getProvider("Conscrypt")
        if (priorConscrypt != null) {
            Security.removeProvider("Conscrypt")
        }
        try {
            val certBundle = generateSelfSignedCert(
                notBefore = Date(System.currentTimeMillis() - 60_000L),
                notAfter = Date(System.currentTimeMillis() + 3_600_000L),
            )
            val connectionCount = AtomicInteger(0)
            val observedAuthHeaders = CopyOnWriteArrayList<String>()
            val observedQueries = CopyOnWriteArrayList<String>()

            val sslContext = SSLContext.getInstance("TLS").apply {
                init(certBundle.keyManagerFactory.keyManagers, null, null)
            }
            val serverSocket = (sslContext.serverSocketFactory.createServerSocket(0) as SSLServerSocket).apply {
                soTimeout = 5_000
            }

        val serverErrors = CopyOnWriteArrayList<String>()
        val closeCodeToSend = AtomicInteger(1008)
        val serverThread = Thread {
            try {
                while (!serverSocket.isClosed) {
                    val clientSocket = try {
                        serverSocket.accept()
                    } catch (_: Exception) {
                        break
                    }
                    connectionCount.incrementAndGet()
                    Thread {
                        try {
                            clientSocket.use { sock ->
                                val reader = BufferedReader(InputStreamReader(sock.inputStream, Charsets.US_ASCII))
                                val requestLine = reader.readLine().orEmpty()
                                observedQueries.add(requestLine)
                                var wsKey = ""
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                    if (line.startsWith("Authorization:", ignoreCase = true)) {
                                        observedAuthHeaders.add(line.substringAfter(":").trim())
                                    }
                                    if (line.startsWith("Sec-WebSocket-Key:", ignoreCase = true)) {
                                        wsKey = line.substringAfter(":").trim()
                                    }
                                }
                                val accept = computeWsAccept(wsKey)
                                val out = sock.outputStream
                                out.write(
                                    (
                                        "HTTP/1.1 101 Switching Protocols\r\n" +
                                            "Upgrade: websocket\r\n" +
                                            "Connection: Upgrade\r\n" +
                                            "Sec-WebSocket-Accept: $accept\r\n\r\n"
                                        ).toByteArray(Charsets.US_ASCII)
                                )
                                out.flush()

                                // Send RFC 6455 close frame with closeCodeToSend (1008 or 1013)
                                val code = closeCodeToSend.get()
                                out.write(
                                    byteArrayOf(
                                        0x88.toByte(),
                                        0x02.toByte(),
                                        ((code shr 8) and 0xFF).toByte(),
                                        (code and 0xFF).toByte(),
                                    )
                                )
                                out.flush()
                                sock.soTimeout = 300
                                runCatching {
                                    val buf = ByteArray(128)
                                    while (sock.inputStream.read(buf) != -1) {
                                        // Drain client close reply
                                    }
                                }
                            }
                        } catch (t: Throwable) {
                            serverErrors.add("${t::class.java.simpleName}: ${t.message}")
                        }
                    }.start()
                }
            } catch (t: Throwable) {
                serverErrors.add("AcceptLoop: ${t::class.java.simpleName}: ${t.message}")
            }
        }.apply { isDaemon = true; start() }

        try {
            val localEndpoint = testEndpoint.copy(
                host = "127.0.0.1",
                port = serverSocket.localPort,
                certFingerprint = certBundle.spkiFingerprintHex,
            )
            val api = HttpExamServerApi()
            api.updateActiveEndpoint(localEndpoint)

            // Case A: Close code 1008 stops without aggressive reconnect
            closeCodeToSend.set(1008)
            val events1008 = CopyOnWriteArrayList<LiveServerEvent>()
            val timedOutA = runCatching {
                withTimeout(4_000L) {
                    api.observeLiveEvents("tok_ws_1").collect { events1008.add(it) }
                }
            }.exceptionOrNull()
            assertTrue(
                "Case A timed out/failed: $timedOutA; events=$events1008; serverErrors=$serverErrors; connections=${connectionCount.get()}",
                timedOutA == null,
            )
            assertEquals(1, connectionCount.get())
            assertTrue(events1008.any { it is LiveServerEvent.ConnectionDegraded && it.closeCode == 1008 })
            assertEquals("Bearer tok_ws_1", observedAuthHeaders.single())
            assertTrue(observedQueries.single().startsWith("GET /v1/live "))

            // Case B: Close code 1013 emits ConnectionDegraded(1013) and backs off (~2s+) before next attempt
            connectionCount.set(0)
            closeCodeToSend.set(1013)
            val firstDegraded = withTimeout(4_000L) {
                api.observeLiveEvents("tok_ws_2").take(1).toList()
            }
            assertEquals(1, connectionCount.get())
            assertTrue(firstDegraded.single() is LiveServerEvent.ConnectionDegraded)
            assertEquals(1013, (firstDegraded.single() as LiveServerEvent.ConnectionDegraded).closeCode)
            assertTrue("Unexpected server errors: $serverErrors", serverErrors.isEmpty())
            } finally {
                serverSocket.close()
                serverThread.join(500)
            }
        } finally {
            if (priorConscrypt != null) {
                Security.insertProviderAt(priorConscrypt, 1)
            }
        }
    }

    // -------------------------------------------------------------------------
    // 5. TLS Expiration, Pin Mismatch & QR Re-Pairing Prompt
    // -------------------------------------------------------------------------

    @Test
    fun `SpkiCertificatePinVerifier enforces certificate validity dates and SPKI pin`() {
        val verifier = SpkiCertificatePinVerifier()
        val now = System.currentTimeMillis()
        val validCert = generateSelfSignedCert(Date(now - 60_000L), Date(now + 600_000L))
        val expiredCert = generateSelfSignedCert(Date(now - 120_000L), Date(now - 10_000L))
        val futureCert = generateSelfSignedCert(Date(now + 60_000L), Date(now + 600_000L))

        val pinnedEndpoint = testEndpoint.copy(certFingerprint = validCert.spkiFingerprintHex)
        val tlsConfig = verifier.buildTlsConfig(pinnedEndpoint)

        // Valid cert passes checkServerTrusted
        tlsConfig.trustManager.checkServerTrusted(arrayOf(validCert.cert), "RSA")

        // Expired cert fails with CertificateExpiredException
        var expiredThrew = false
        try {
            tlsConfig.trustManager.checkServerTrusted(arrayOf(expiredCert.cert), "RSA")
        } catch (e: CertificateExpiredException) {
            expiredThrew = true
            assertTrue(e.isTlsCertificateError())
        }
        assertTrue("Expired certificate must fail checkValidity()", expiredThrew)

        // Not-yet-valid cert fails with CertificateNotYetValidException
        var futureThrew = false
        try {
            tlsConfig.trustManager.checkServerTrusted(arrayOf(futureCert.cert), "RSA")
        } catch (e: CertificateNotYetValidException) {
            futureThrew = true
            assertTrue(e.isTlsCertificateError())
        }
        assertTrue("Not-yet-valid certificate must fail checkValidity()", futureThrew)

        // Different keypair SPKI mismatch fails with CertificatePinMismatchException
        val rotatedCert = generateSelfSignedCert(Date(now - 60_000L), Date(now + 600_000L))
        var pinThrew = false
        try {
            tlsConfig.trustManager.checkServerTrusted(arrayOf(rotatedCert.cert), "RSA")
        } catch (e: CertificatePinMismatchException) {
            pinThrew = true
            assertTrue(e.isTlsCertificateError())
        }
        assertTrue("Rotated SPKI mismatch must throw CertificatePinMismatchException", pinThrew)
    }

    @Test
    fun `TLS failure sets tlsPairingRequired and QR rescan clears it and restores connection`() = runTest {
        var failTls = true
        val server = object : ExamServerApi by FakeExamServer() {
            override suspend fun sendHeartbeat(sessionToken: String): Result<HeartbeatResponse> {
                return if (failTls) {
                    Result.failure(TlsCertificateValidationException("ERR-TLS-02", "Pin mismatch"))
                } else {
                    Result.success(HeartbeatResponse(2000L, 90_000L, 0, ExamStatus.ACTIVE))
                }
            }
        }
        val dao = FakeExamDao()
        val repo = ExamRepository(
            dao = dao,
            serverApi = server,
            crypto = TestPayloadCrypto(),
            serverClock = ServerClock(elapsedRealtimeMs = { 1000L }, wallClockMs = { 1000L }),
            timeProviderMs = { 1000L },
        )
        val login = repo.login(testEndpoint, "S1001", "1234") as StudentLoginResult.RosterMatch
        repo.confirmIdentityAndLoadExam(testEndpoint, login, confirmed = true).getOrThrow()

        assertFalse(repo.tlsPairingRequired.value)
        assertTrue(repo.sendHeartbeat().isFailure)
        assertTrue("tlsPairingRequired should trigger on TLS pin failure", repo.tlsPairingRequired.value)

        val rotatedEndpoint = testEndpoint.copy(certFingerprint = "11".repeat(32))
        failTls = false
        repo.updateEndpointAfterQrRescan(rotatedEndpoint)
        assertFalse("QR rescan should clear tlsPairingRequired", repo.tlsPairingRequired.value)
        assertTrue(repo.sendHeartbeat().isSuccess)
    }

    // -------------------------------------------------------------------------
    // Helpers: Pure-JVM X.509 Cert Generation & RFC 6455 WebSocket Accept
    // -------------------------------------------------------------------------

    private data class GeneratedCertBundle(
        val cert: X509Certificate,
        val spkiFingerprintHex: String,
        val keyManagerFactory: KeyManagerFactory,
    )

    private fun generateSelfSignedCert(notBefore: Date, notAfter: Date): GeneratedCertBundle {
        val kp: KeyPair = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val spki = SubjectPublicKeyInfo.getInstance(kp.public.encoded)
        val sigAlg = AlgorithmIdentifier(PKCSObjectIdentifiers.sha256WithRSAEncryption)
        val dn = X500Name("CN=127.0.0.1")

        val tbsGen = V3TBSCertificateGenerator()
        tbsGen.setSerialNumber(ASN1Integer(BigInteger.valueOf(System.nanoTime())))
        tbsGen.setIssuer(dn)
        tbsGen.setSubject(dn)
        tbsGen.setStartDate(Time(notBefore))
        tbsGen.setEndDate(Time(notAfter))
        tbsGen.setSignature(sigAlg)
        tbsGen.setSubjectPublicKeyInfo(spki)
        val tbs = tbsGen.generateTBSCertificate()

        val signer = Signature.getInstance("SHA256withRSA").apply {
            initSign(kp.private)
            update(tbs.encoded)
        }
        val sigBytes = signer.sign()

        val certSeq = DERSequence(
            arrayOf(
                tbs,
                sigAlg,
                org.bouncycastle.asn1.DERBitString(sigBytes),
            )
        )
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(ByteArrayInputStream(certSeq.encoded)) as X509Certificate

        val spkiHex = MessageDigest.getInstance("SHA-256")
            .digest(cert.publicKey.encoded)
            .joinToString("") { "%02x".format(it) }

        val ks = KeyStore.getInstance(KeyStore.getDefaultType()).apply {
            load(null, null)
            setKeyEntry("server", kp.private, charArrayOf('p'), arrayOf(cert))
        }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm()).apply {
            init(ks, charArrayOf('p'))
        }
        return GeneratedCertBundle(cert, spkiHex, kmf)
    }

    private fun computeWsAccept(key: String): String {
        val magic = "${key.trim()}258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val sha1 = MessageDigest.getInstance("SHA-1").digest(magic.toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(sha1)
    }
}
