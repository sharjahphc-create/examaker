package com.example.ui

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.core.data.DatabaseOpenResult
import com.example.core.data.DeviceCareMonitor
import com.example.core.data.DeviceHealthStatus
import com.example.core.data.ExamDatabase
import com.example.core.data.ExamRepository
import com.example.core.data.NoticePreferences
import com.example.core.data.PersistedSubmissionState
import com.example.core.data.SyncStatusSnapshot
import com.example.core.model.AnswerPayload
import com.example.core.model.ApiHttpException
import com.example.core.model.ClientError
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.HelpRequestKind
import com.example.core.model.HelpRequestRecord
import com.example.core.model.HelpRequestStatus
import com.example.core.model.HelpRequestSubmitResult
import com.example.core.model.LiveServerEvent
import com.example.core.model.LocalAnswerState
import com.example.core.model.ObservableEventType
import com.example.core.model.SaveState
import com.example.core.model.SavedReceiptRecord
import com.example.core.model.ServerConnectionResult
import com.example.core.model.SessionExpiredException
import com.example.core.model.SessionForbiddenException
import com.example.core.model.SessionRevokeReason
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionResult
import com.example.core.model.TeacherMessage
import com.example.core.model.TeacherMessageSeverity
import com.example.core.model.TlsCertificateValidationException
import com.example.core.network.FakeExamServer
import com.example.core.network.FakeServerConfig
import com.example.core.network.HttpExamServerApi
import com.example.core.network.QrParseResult
import com.example.core.network.QrPayloadParser
import com.example.core.network.RoutingExamServerApi
import com.example.core.security.CryptoUnavailableException
import com.example.core.security.KeystoreCryptoManager
import com.example.core.time.ExamClockSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

enum class ExamRoute {
    DATABASE_RECOVERY,
    JOIN,
    LOGIN,
    CONFIRM_IDENTITY,
    EXAM,
    REVIEW_ANSWERS,
    RECEIPT,
}

data class ExamUiState(
    val currentRoute: ExamRoute = ExamRoute.JOIN,
    val isLoading: Boolean = false,
    val databaseErrorCode: String? = null,
    val noticeAcknowledged: Boolean = false,
    val showNoticeDialog: Boolean = false,

    // Server mode & Join screen state
    val useSimulator: Boolean = false,
    val manualHost: String = "192.168.1.20",
    val manualPort: String = "8443",
    val manualJoinCode: String = "",
    val pendingEndpoint: ExamServerEndpoint? = null,
    val pendingVerificationCode: String? = null,
    val connectedServerName: String = "",
    val connectedExamTitle: String = "",
    val isPracticeMode: Boolean = false,
    val savedReceipts: List<SavedReceiptRecord> = emptyList(),
    val showMyReceiptsDialog: Boolean = false,

    // Login & Identity confirmation state
    val studentIdInput: String = "",
    val pinInput: String = "",
    val pendingLoginMatch: StudentLoginResult.RosterMatch? = null,
    val notMeAlertSent: Boolean = false,

    // Active exam state
    val studentName: String = "",
    val studentId: String = "",
    val exam: ExamPackage? = null,
    val currentQuestionIndex: Int = 0,
    val answers: Map<String, LocalAnswerState> = emptyMap(),
    val flaggedQuestionIds: Set<String> = emptySet(),
    val loadedAssets: Map<String, ByteArray> = emptyMap(),
    val clock: ExamClockSnapshot = ExamClockSnapshot(),
    val syncStatus: SyncStatusSnapshot = SyncStatusSnapshot(),
    val showSubmitConfirmDialog: Boolean = false,
    val showSyncDetailsDialog: Boolean = false,
    val showSubmissionPendingDialog: Boolean = false,
    val submissionPendingMessage: String? = null,
    val submissionPendingSupportCode: String? = null,
    val isAutoFinalizingEndedExam: Boolean = false,

    // Tier 1 Help & Teacher Messages
    val helpRequest: HelpRequestRecord? = null,
    val isSubmittingHelpRequest: Boolean = false,
    val helpCooldownNotice: String? = null,
    val showHelpDialog: Boolean = false,
    val teacherMessages: List<TeacherMessage> = emptyList(),
    val showMessagesDialog: Boolean = false,

    // Security & Device care
    val isWindowFlagSecureActive: Boolean = false,
    val deviceHealth: DeviceHealthStatus = DeviceHealthStatus(),

    // Receipt
    val receipt: SubmissionReceipt? = null,

    // Error
    val error: ClientError? = null,
) {
    val requiresScreenProtection: Boolean
        get() = currentRoute == ExamRoute.LOGIN ||
            currentRoute == ExamRoute.CONFIRM_IDENTITY ||
            currentRoute == ExamRoute.EXAM ||
            currentRoute == ExamRoute.REVIEW_ANSWERS ||
            currentRoute == ExamRoute.RECEIPT

    val isExamInForegroundRoute: Boolean
        get() = currentRoute == ExamRoute.EXAM || currentRoute == ExamRoute.REVIEW_ANSWERS
}

class ExamViewModel(application: Application) : AndroidViewModel(application) {

    private val crypto = KeystoreCryptoManager()
    val fakeServer = FakeExamServer()
    private val httpServer = HttpExamServerApi()
    private val serverRouter = RoutingExamServerApi(httpApi = httpServer, fakeApi = fakeServer)
    private var database: ExamDatabase? = null
    private var repository: ExamRepository? = null
    private val noticePrefs = NoticePreferences(application)
    private val deviceCareMonitor = DeviceCareMonitor(application)

    private val _uiState = MutableStateFlow(ExamUiState())
    val uiState: StateFlow<ExamUiState> = _uiState.asStateFlow()

    val serverConfig: StateFlow<FakeServerConfig> = fakeServer.config
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FakeServerConfig())

    private var repoCollectorsJob: Job? = null
    private var heartbeatJob: Job? = null
    private var liveEventsJob: Job? = null
    private var retrySyncJob: Job? = null
    private var countdownTickerJob: Job? = null
    private var shortAnswerDebounceJob: Job? = null
    private var assetPrefetchJob: Job? = null
    private var reportedLowBattery = false
    private var reportedLowStorage = false
    private var backgroundedAtElapsedMs: Long? = null

    init {
        viewModelScope.launch {
            noticePrefs.isNoticeAcknowledged.collect { acked ->
                _uiState.update { it.copy(noticeAcknowledged = acked) }
            }
        }
        initializeDatabaseAndRestore()
        refreshDeviceHealth()
    }

    private fun initializeDatabaseAndRestore() {
        viewModelScope.launch {
            when (val openResult = withContext(Dispatchers.IO) { ExamDatabase.openAndVerify(getApplication()) }) {
                is DatabaseOpenResult.Ready -> {
                    attachDatabase(openResult.database)
                    restoreIfProcessKilled()
                }
                is DatabaseOpenResult.MigrationFailed -> {
                    stopExamLoops()
                    repoCollectorsJob?.cancel()
                    database = null
                    repository = null
                    _uiState.update {
                        it.copy(
                            currentRoute = ExamRoute.DATABASE_RECOVERY,
                            isLoading = false,
                            databaseErrorCode = openResult.supportCode,
                        )
                    }
                }
            }
        }
    }

    fun eraseLocalDatabaseAndReinitialize() {
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true) }
            stopExamLoops()
            repoCollectorsJob?.cancel()
            val openResult = withContext(Dispatchers.IO) {
                ExamDatabase.eraseLocalDatabaseExplicitly(getApplication())
            }
            when (openResult) {
                is DatabaseOpenResult.Ready -> {
                    attachDatabase(openResult.database)
                    _uiState.update { prev ->
                        ExamUiState(
                            currentRoute = ExamRoute.JOIN,
                            noticeAcknowledged = prev.noticeAcknowledged,
                            useSimulator = prev.useSimulator,
                            deviceHealth = deviceCareMonitor.inspect(),
                            isWindowFlagSecureActive = prev.isWindowFlagSecureActive,
                        )
                    }
                }
                is DatabaseOpenResult.MigrationFailed -> {
                    _uiState.update {
                        it.copy(
                            currentRoute = ExamRoute.DATABASE_RECOVERY,
                            isLoading = false,
                            databaseErrorCode = openResult.supportCode,
                        )
                    }
                }
            }
        }
    }

    private fun attachDatabase(db: ExamDatabase) {
        database = db
        val repo = ExamRepository(
            dao = db.examDao(),
            serverApi = serverRouter,
            crypto = crypto,
        )
        repository = repo
        repoCollectorsJob?.cancel()
        repoCollectorsJob = viewModelScope.launch {
            launch {
                repo.answersFlow.collect { map ->
                    _uiState.update { it.copy(answers = map) }
                }
            }
            launch {
                repo.flaggedQuestionIdsFlow.collect { flaggedIds ->
                    _uiState.update { it.copy(flaggedQuestionIds = flaggedIds) }
                }
            }
            launch {
                repo.helpRequestFlow.collect { helpReq ->
                    _uiState.update { it.copy(helpRequest = helpReq) }
                }
            }
            launch {
                repo.teacherMessagesFlow.collect { messages ->
                    _uiState.update { it.copy(teacherMessages = messages) }
                }
            }
            launch {
                repo.savedReceiptsFlow.collect { list ->
                    _uiState.update { it.copy(savedReceipts = list) }
                }
            }
            launch {
                repo.syncStatusFlow.collect { sync ->
                    _uiState.update { it.copy(syncStatus = sync) }
                }
            }
            launch {
                repo.sessionExpired.collect { expired ->
                    if (expired && _uiState.value.currentRoute != ExamRoute.JOIN) {
                        handleSessionExpiredFromServer()
                    }
                }
            }
            launch {
                repo.sessionForbidden.collect { forbidden ->
                    if (forbidden && _uiState.value.currentRoute != ExamRoute.JOIN) {
                        handleSessionForbiddenFromServer()
                    }
                }
            }
            launch {
                repo.tlsPairingRequired.collect { tlsRequired ->
                    val route = _uiState.value.currentRoute
                    if (tlsRequired && (
                            route == ExamRoute.LOGIN ||
                                route == ExamRoute.CONFIRM_IDENTITY ||
                                route == ExamRoute.EXAM ||
                                route == ExamRoute.REVIEW_ANSWERS
                            )
                    ) {
                        showTlsRescanError("ERR-TLS-02")
                    }
                }
            }
            launch {
                repo.confirmedReceipt.collect { receipt ->
                    if (receipt != null) {
                        stopExamLoops()
                        _uiState.update {
                            it.copy(
                                currentRoute = ExamRoute.RECEIPT,
                                receipt = receipt,
                                loadedAssets = emptyMap(),
                                showSubmitConfirmDialog = false,
                                showHelpDialog = false,
                                showMessagesDialog = false,
                                helpCooldownNotice = null,
                                showSubmissionPendingDialog = false,
                                isAutoFinalizingEndedExam = false,
                            )
                        }
                    }
                }
            }
        }
    }

    private suspend fun restoreIfProcessKilled() {
        val repo = repository ?: return
        val restoreResult = repo.restoreSessionIfPresent()
        restoreResult.fold(
            onSuccess = { restored ->
                if (restored == null) return@fold
                _uiState.update {
                    it.copy(
                        currentRoute = ExamRoute.EXAM,
                        useSimulator = restored.endpoint.useSimulator,
                        pendingEndpoint = restored.endpoint,
                        connectedServerName = "${restored.endpoint.host}:${restored.endpoint.port}",
                        connectedExamTitle = restored.exam.title,
                        isPracticeMode = restored.exam.isPracticeMode,
                        studentId = restored.studentId,
                        studentName = restored.studentName,
                        exam = restored.exam,
                        clock = repo.serverClock.currentSnapshot(),
                        showSubmissionPendingDialog = restored.submissionState == PersistedSubmissionState.SUBMISSION_PENDING,
                    )
                }
                startExamLoops()
                if (repo.serverClock.currentSnapshot().examStatus == ExamStatus.ACTIVE) {
                    prefetchExamAssets(restored.exam)
                }
                repo.resyncAfterReconnect()
                val updatedClock = repo.serverClock.currentSnapshot()
                _uiState.update { it.copy(clock = updatedClock) }
                if (updatedClock.examStatus == ExamStatus.ACTIVE) {
                    prefetchExamAssets(restored.exam)
                }
            },
            onFailure = { err ->
                if (err is CryptoUnavailableException) {
                    showCryptoUnavailableError()
                }
            },
        )
    }

    fun setSimulatorMode(enabled: Boolean) {
        serverRouter.useSimulator = enabled
        _uiState.update { prev ->
            if (enabled) {
                prev.copy(
                    useSimulator = true,
                    manualHost = "192.168.1.40",
                    manualPort = "8443",
                    manualJoinCode = FakeExamServer.SAMPLE_JOIN_CODE,
                    error = null,
                )
            } else {
                prev.copy(
                    useSimulator = false,
                    manualHost = "192.168.1.20",
                    manualPort = "8443",
                    manualJoinCode = "",
                    error = null,
                )
            }
        }
    }

    fun refreshDeviceHealth() {
        val status = deviceCareMonitor.inspect()
        _uiState.update { it.copy(deviceHealth = status) }
        if (_uiState.value.isExamInForegroundRoute) {
            if (status.isLowBattery && !reportedLowBattery) {
                reportedLowBattery = true
                viewModelScope.launch {
                    repository?.reportObservableEvent(ObservableEventType.LOW_BATTERY)
                }
            }
            if (status.isLowStorage && !reportedLowStorage) {
                reportedLowStorage = true
                viewModelScope.launch {
                    repository?.reportObservableEvent(ObservableEventType.LOW_STORAGE)
                }
            }
        }
    }

    fun updateWindowFlagSecureStatus(active: Boolean) {
        val simulatedFail = _uiState.value.useSimulator && serverConfig.value.forceFlagSecureFailure
        val effectiveActive = active && !simulatedFail
        _uiState.update { it.copy(isWindowFlagSecureActive = effectiveActive) }
        if (!effectiveActive && _uiState.value.requiresScreenProtection) {
            viewModelScope.launch {
                repository?.reportObservableEvent(
                    ObservableEventType.SCREEN_PROTECTION_UNAVAILABLE,
                    detail = "FLAG_SECURE not active on window",
                )
            }
        }
    }

    fun acknowledgeNotice() {
        viewModelScope.launch {
            noticePrefs.markNoticeAcknowledged()
            _uiState.update { it.copy(showNoticeDialog = false) }
        }
    }

    fun openNoticeDialog() {
        _uiState.update { it.copy(showNoticeDialog = true) }
    }

    fun dismissNoticeDialog() {
        _uiState.update { it.copy(showNoticeDialog = false) }
    }

    fun openMyReceiptsDialog() {
        _uiState.update { it.copy(showMyReceiptsDialog = true) }
    }

    fun dismissMyReceiptsDialog() {
        _uiState.update { it.copy(showMyReceiptsDialog = false) }
    }

    fun openSavedReceipt(record: SavedReceiptRecord) {
        _uiState.update {
            it.copy(
                showMyReceiptsDialog = false,
                receipt = record.receipt,
                currentRoute = ExamRoute.RECEIPT,
            )
        }
    }

    fun markReceiptSaved(receiptId: String) {
        viewModelScope.launch {
            repository?.markReceiptSaved(receiptId)
        }
    }

    fun deleteSavedReceipt(receiptId: String) {
        viewModelScope.launch {
            repository?.deleteSavedReceipt(receiptId)
        }
    }

    fun updateManualFields(host: String, port: String, joinCode: String) {
        _uiState.update {
            it.copy(manualHost = host, manualPort = port, manualJoinCode = joinCode, error = null)
        }
    }

    fun onQrCodeScanned(rawPayload: String) {
        val ctx = getApplication<Application>()
        val isSimulator = _uiState.value.useSimulator
        when (val parsed = QrPayloadParser.parseResult(rawPayload)) {
            is QrParseResult.Parsed -> connectEndpoint(parsed.endpoint.copy(useSimulator = isSimulator))
            QrParseResult.UnsupportedVersion -> {
                _uiState.update {
                    it.copy(
                        error = ClientError(
                            title = ctx.getString(R.string.join_headline),
                            message = ctx.getString(R.string.error_version_incompatible),
                            nextStep = ctx.getString(R.string.action_close),
                            supportCode = "ERR-QR-VER",
                        )
                    )
                }
            }
            QrParseResult.InvalidFormat -> {
                _uiState.update {
                    it.copy(
                        error = ClientError(
                            title = ctx.getString(R.string.join_headline),
                            message = ctx.getString(R.string.error_invalid_qr),
                            nextStep = ctx.getString(R.string.join_manual_toggle),
                            supportCode = "ERR-QR-01",
                        )
                    )
                }
            }
        }
    }

    fun onConnectManual() {
        val state = _uiState.value
        val endpoint = QrPayloadParser.validateManual(state.manualHost, state.manualPort, state.manualJoinCode)
        if (endpoint == null) {
            val ctx = getApplication<Application>()
            _uiState.update {
                it.copy(
                    error = ClientError(
                        title = ctx.getString(R.string.join_headline),
                        message = ctx.getString(R.string.error_invalid_input),
                        nextStep = ctx.getString(R.string.join_manual_toggle),
                        supportCode = "ERR-INP-01",
                    )
                )
            }
            return
        }
        connectEndpoint(endpoint.copy(useSimulator = state.useSimulator))
    }

    private fun connectEndpoint(endpoint: ExamServerEndpoint) {
        val ctx = getApplication<Application>()
        val repo = repository ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            when (val res = repo.connectToServer(endpoint, HttpExamServerApi.CLIENT_API_VERSION)) {
                is ServerConnectionResult.Connected -> {
                    val pinnedEndpoint = endpoint.copy(
                        certFingerprint = endpoint.certFingerprint ?: res.capturedSpkiFingerprintHex,
                        receiptPublicKeyBase64Url = endpoint.receiptPublicKeyBase64Url ?: res.receiptPublicKeyBase64Url,
                    )
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pendingEndpoint = pinnedEndpoint,
                            connectedServerName = res.serverName,
                            connectedExamTitle = res.examTitle,
                            isPracticeMode = res.isPracticeMode,
                            pendingVerificationCode = if (res.requiresVerificationConfirmation) {
                                res.verificationCode
                            } else {
                                null
                            },
                            currentRoute = if (res.requiresVerificationConfirmation) {
                                ExamRoute.JOIN
                            } else {
                                ExamRoute.LOGIN
                            },
                        )
                    }
                }

                is ServerConnectionResult.CertificateMismatch -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = buildTlsRescanClientError(ctx, res.supportCode),
                        )
                    }
                }

                is ServerConnectionResult.VersionIncompatible -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = ClientError(
                                title = ctx.getString(R.string.join_headline),
                                message = ctx.getString(R.string.error_version_incompatible),
                                nextStep = ctx.getString(R.string.action_close),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is ServerConnectionResult.RateLimited -> {
                    val waitMessage = formatRateLimitMessage(ctx, res.retryAfterMs)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = ClientError(
                                title = ctx.getString(R.string.join_headline),
                                message = waitMessage,
                                nextStep = ctx.getString(R.string.action_retry),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is ServerConnectionResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = ClientError(
                                title = ctx.getString(R.string.join_headline),
                                message = ctx.getString(R.string.error_network_unreachable),
                                nextStep = ctx.getString(R.string.action_retry),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun rescanQrForCertificateRotation(rawPayload: String) {
        val ctx = getApplication<Application>()
        val repo = repository ?: return
        val state = _uiState.value
        when (val parsed = QrPayloadParser.parseResult(rawPayload)) {
            QrParseResult.UnsupportedVersion -> {
                _uiState.update {
                    it.copy(
                        error = ClientError(
                            title = ctx.getString(R.string.error_tls_rescan_title),
                            message = ctx.getString(R.string.error_version_incompatible),
                            nextStep = ctx.getString(R.string.action_close),
                            supportCode = "ERR-QR-VER",
                        )
                    )
                }
            }
            QrParseResult.InvalidFormat -> {
                _uiState.update {
                    it.copy(
                        error = ClientError(
                            title = ctx.getString(R.string.error_tls_rescan_title),
                            message = ctx.getString(R.string.error_invalid_qr),
                            nextStep = ctx.getString(R.string.action_rescan_qr),
                            supportCode = "ERR-QR-01",
                            isTlsRescanRequired = true,
                        )
                    )
                }
            }
            is QrParseResult.Parsed -> {
                val scannedEndpoint = parsed.endpoint.copy(useSimulator = state.useSimulator)
                val existingJoinCode = state.pendingEndpoint?.joinCode
                if (!existingJoinCode.isNullOrBlank() &&
                    !existingJoinCode.equals(scannedEndpoint.joinCode, ignoreCase = true)
                ) {
                    _uiState.update {
                        it.copy(
                            error = ClientError(
                                title = ctx.getString(R.string.error_tls_rescan_title),
                                message = ctx.getString(R.string.error_tls_rescan_wrong_server),
                                nextStep = ctx.getString(R.string.action_rescan_qr),
                                supportCode = "ERR-QR-MISMATCH",
                                isTlsRescanRequired = true,
                            )
                        )
                    }
                    return
                }
                viewModelScope.launch {
                    _uiState.update { it.copy(isLoading = true, error = null) }
                    when (val res = repo.connectToServer(scannedEndpoint, HttpExamServerApi.CLIENT_API_VERSION)) {
                        is ServerConnectionResult.Connected -> {
                            val updatedEndpoint = scannedEndpoint.copy(
                                certFingerprint = scannedEndpoint.certFingerprint ?: res.capturedSpkiFingerprintHex,
                                receiptPublicKeyBase64Url = scannedEndpoint.receiptPublicKeyBase64Url
                                    ?: res.receiptPublicKeyBase64Url,
                            )
                            repo.updateEndpointAfterQrRescan(updatedEndpoint)
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    pendingEndpoint = updatedEndpoint,
                                    connectedServerName = res.serverName,
                                    error = null,
                                )
                            }
                            if (_uiState.value.isExamInForegroundRoute) {
                                startExamLoops()
                                repo.resyncAfterReconnect(flushPendingAfter = true)
                                triggerSyncWithBackoff()
                                val currentClock = repo.serverClock.currentSnapshot()
                                _uiState.update { it.copy(clock = currentClock) }
                                val currentExam = _uiState.value.exam
                                if (currentExam != null && currentClock.examStatus == ExamStatus.ACTIVE) {
                                    prefetchExamAssets(currentExam)
                                }
                            }
                        }
                        is ServerConnectionResult.CertificateMismatch -> {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = buildTlsRescanClientError(ctx, res.supportCode),
                                )
                            }
                        }
                        is ServerConnectionResult.VersionIncompatible -> {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = ClientError(
                                        title = ctx.getString(R.string.error_tls_rescan_title),
                                        message = ctx.getString(R.string.error_version_incompatible),
                                        nextStep = ctx.getString(R.string.action_close),
                                        supportCode = res.supportCode,
                                    ),
                                )
                            }
                        }
                        is ServerConnectionResult.RateLimited -> {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = ClientError(
                                        title = ctx.getString(R.string.error_tls_rescan_title),
                                        message = formatRateLimitMessage(ctx, res.retryAfterMs),
                                        nextStep = ctx.getString(R.string.action_retry),
                                        supportCode = res.supportCode,
                                        isTlsRescanRequired = true,
                                    ),
                                )
                            }
                        }
                        is ServerConnectionResult.NetworkError -> {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = ClientError(
                                        title = ctx.getString(R.string.error_tls_rescan_title),
                                        message = ctx.getString(R.string.error_network_unreachable),
                                        nextStep = ctx.getString(R.string.action_rescan_qr),
                                        supportCode = res.supportCode,
                                        isTlsRescanRequired = true,
                                    ),
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    fun confirmVerificationCode(matches: Boolean) {
        val ctx = getApplication<Application>()
        if (matches) {
            _uiState.update {
                it.copy(pendingVerificationCode = null, currentRoute = ExamRoute.LOGIN)
            }
        } else {
            _uiState.update {
                it.copy(
                    pendingVerificationCode = null,
                    pendingEndpoint = null,
                    error = ClientError(
                        title = ctx.getString(R.string.join_verification_title),
                        message = ctx.getString(R.string.error_verification_mismatch),
                        nextStep = ctx.getString(R.string.join_manual_toggle),
                        supportCode = "ERR-VER-CODE",
                    ),
                )
            }
        }
    }

    fun updateLoginInputs(studentId: String, pin: String) {
        _uiState.update { it.copy(studentIdInput = studentId, pinInput = pin, error = null) }
    }

    fun submitLogin() {
        val ctx = getApplication<Application>()
        val state = _uiState.value
        if (!state.isWindowFlagSecureActive) {
            _uiState.update {
                it.copy(
                    error = ClientError(
                        title = ctx.getString(R.string.flag_secure_blocked_title),
                        message = ctx.getString(R.string.flag_secure_blocked_body),
                        nextStep = ctx.getString(R.string.action_close),
                        supportCode = "ERR-SEC-FLAG",
                    )
                )
            }
            return
        }

        val endpoint = state.pendingEndpoint ?: return
        if (state.studentIdInput.isBlank() || state.pinInput.isBlank()) {
            _uiState.update {
                it.copy(
                    error = ClientError(
                        title = ctx.getString(R.string.login_headline),
                        message = ctx.getString(R.string.login_empty_fields),
                        nextStep = ctx.getString(R.string.login_submit_button),
                        supportCode = "ERR-AUTH-EMPTY",
                    )
                )
            }
            return
        }

        val repo = repository ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, notMeAlertSent = false) }
            when (val res = repo.login(endpoint, state.studentIdInput, state.pinInput)) {
                is StudentLoginResult.RosterMatch -> {
                    val updatedEndpoint = if (res.receiptPublicKeyBase64Url != null && endpoint.receiptPublicKeyBase64Url == null) {
                        endpoint.copy(receiptPublicKeyBase64Url = res.receiptPublicKeyBase64Url)
                    } else {
                        endpoint
                    }
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pendingEndpoint = updatedEndpoint,
                            connectedExamTitle = res.examTitle.ifBlank { it.connectedExamTitle },
                            pendingLoginMatch = res,
                            pinInput = "",
                            currentRoute = ExamRoute.CONFIRM_IDENTITY,
                        )
                    }
                }

                is StudentLoginResult.InvalidCredentials -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = ClientError(
                                title = ctx.getString(R.string.login_headline),
                                message = ctx.getString(R.string.login_invalid_credentials),
                                nextStep = ctx.getString(R.string.login_submit_button),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is StudentLoginResult.Forbidden -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pinInput = "",
                            error = ClientError(
                                title = ctx.getString(R.string.login_headline),
                                message = ctx.getString(R.string.login_session_forbidden),
                                nextStep = ctx.getString(R.string.login_submit_button),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is StudentLoginResult.AccountLocked -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pinInput = "",
                            error = ClientError(
                                title = ctx.getString(R.string.not_me_reported_title),
                                message = ctx.getString(R.string.login_account_locked),
                                nextStep = ctx.getString(R.string.action_close),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is StudentLoginResult.SessionExists -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pinInput = "",
                            error = ClientError(
                                title = ctx.getString(R.string.login_headline),
                                message = ctx.getString(R.string.login_session_exists),
                                nextStep = ctx.getString(R.string.action_close),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is StudentLoginResult.KeyMismatch -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pinInput = "",
                            error = ClientError(
                                title = ctx.getString(R.string.login_headline),
                                message = ctx.getString(R.string.error_cert_mismatch),
                                nextStep = ctx.getString(R.string.action_close),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is StudentLoginResult.VersionIncompatible -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = ClientError(
                                title = ctx.getString(R.string.login_headline),
                                message = ctx.getString(R.string.error_version_incompatible),
                                nextStep = ctx.getString(R.string.action_close),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is StudentLoginResult.RateLimited -> {
                    val waitMessage = formatRateLimitMessage(ctx, res.retryAfterMs)
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = ClientError(
                                title = ctx.getString(R.string.login_headline),
                                message = waitMessage,
                                nextStep = ctx.getString(R.string.action_retry),
                                supportCode = res.supportCode,
                            ),
                        )
                    }
                }

                is StudentLoginResult.CertificateMismatch -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = buildTlsRescanClientError(ctx, res.supportCode),
                        )
                    }
                }

                is StudentLoginResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = if (res.supportCode == "ERR-TLS-02") {
                                buildTlsRescanClientError(ctx, res.supportCode)
                            } else {
                                ClientError(
                                    title = ctx.getString(R.string.login_headline),
                                    message = ctx.getString(R.string.error_network_unreachable),
                                    nextStep = ctx.getString(R.string.action_retry),
                                    supportCode = res.supportCode,
                                )
                            },
                        )
                    }
                }
            }
        }
    }

    fun confirmIdentity(isMe: Boolean) {
        val ctx = getApplication<Application>()
        val state = _uiState.value
        val endpoint = state.pendingEndpoint ?: return
        val match = state.pendingLoginMatch ?: return

        val repo = repository ?: return
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            val result = repo.confirmIdentityAndLoadExam(endpoint, match, isMe)
            result.fold(
                onSuccess = { exam ->
                    if (!isMe || exam == null) {
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                pendingLoginMatch = null,
                                notMeAlertSent = true,
                                currentRoute = ExamRoute.LOGIN,
                            )
                        }
                    } else {
                        reportedLowBattery = false
                        reportedLowStorage = false
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                pendingLoginMatch = null,
                                studentId = match.studentId,
                                studentName = match.displayName,
                                exam = exam,
                                isPracticeMode = exam.isPracticeMode,
                                currentQuestionIndex = 0,
                                loadedAssets = emptyMap(),
                                clock = repo.serverClock.currentSnapshot(),
                                currentRoute = ExamRoute.EXAM,
                                showNoticeDialog = !it.noticeAcknowledged,
                            )
                        }
                        startExamLoops()
                        if (repo.serverClock.currentSnapshot().examStatus == ExamStatus.ACTIVE) {
                            prefetchExamAssets(exam)
                        }
                    }
                },
                onFailure = { err ->
                    when (err) {
                        is CryptoUnavailableException -> {
                            _uiState.update { it.copy(isLoading = false) }
                            showCryptoUnavailableError()
                        }
                        is SessionExpiredException -> {
                            _uiState.update { it.copy(isLoading = false, pendingLoginMatch = null) }
                            handleSessionExpiredFromServer()
                        }
                        is SessionForbiddenException -> {
                            _uiState.update { it.copy(isLoading = false, pendingLoginMatch = null) }
                            handleSessionForbiddenFromServer()
                        }
                        is TlsCertificateValidationException -> {
                            _uiState.update { it.copy(isLoading = false) }
                            showTlsRescanError(err.supportCode)
                        }
                        is ApiHttpException -> {
                            val message = when {
                                err.errorCode == "EXAM_NOT_STARTED" -> ctx.getString(R.string.exam_not_started_banner)
                                err.httpCode == 429 -> formatRateLimitMessage(ctx, err.retryAfterMs)
                                else -> err.serverMessage.ifBlank { ctx.getString(R.string.error_network_unreachable) }
                            }
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = ClientError(
                                        title = ctx.getString(R.string.login_headline),
                                        message = message,
                                        nextStep = ctx.getString(R.string.action_retry),
                                        supportCode = err.errorCode,
                                    ),
                                )
                            }
                        }
                        else -> {
                            _uiState.update {
                                it.copy(
                                    isLoading = false,
                                    error = ClientError(
                                        title = ctx.getString(R.string.login_headline),
                                        message = ctx.getString(R.string.error_network_unreachable),
                                        nextStep = ctx.getString(R.string.action_retry),
                                        supportCode = "ERR-EXAM-LOAD",
                                    ),
                                )
                            }
                        }
                    }
                },
            )
        }
    }

    fun navigateBackToJoin() {
        stopExamLoops()
        _uiState.update {
            it.copy(
                currentRoute = ExamRoute.JOIN,
                pendingLoginMatch = null,
                pendingVerificationCode = null,
                notMeAlertSent = false,
                pinInput = "",
                error = null,
            )
        }
    }

    fun selectQuestion(index: Int) {
        val exam = _uiState.value.exam ?: return
        if (index in exam.questions.indices) {
            _uiState.update { it.copy(currentQuestionIndex = index) }
        }
    }

    fun saveDiscreteAnswer(questionId: String, payload: AnswerPayload) {
        val exam = _uiState.value.exam ?: return
        val repo = repository ?: return
        if (_uiState.value.clock.examStatus != ExamStatus.ACTIVE) return
        shortAnswerDebounceJob?.cancel()
        viewModelScope.launch {
            val saved = repo.saveAnswerLocally(
                examId = exam.examId,
                sessionId = exam.sessionId,
                questionId = questionId,
                payload = payload,
            )
            saved.onFailure { handleAnswerSaveFailure(it) }
            if (saved.isSuccess) triggerSyncWithBackoff()
        }
    }

    fun clearAnswer(questionId: String) {
        val exam = _uiState.value.exam ?: return
        val repo = repository ?: return
        if (_uiState.value.clock.examStatus != ExamStatus.ACTIVE) return
        shortAnswerDebounceJob?.cancel()
        viewModelScope.launch {
            val cleared = repo.clearAnswerLocally(
                examId = exam.examId,
                sessionId = exam.sessionId,
                questionId = questionId,
            )
            cleared.onFailure { handleAnswerSaveFailure(it) }
            if (cleared.isSuccess) triggerSyncWithBackoff()
        }
    }

    fun updateShortAnswer(questionId: String, text: String) {
        val exam = _uiState.value.exam ?: return
        val repo = repository ?: return
        if (_uiState.value.clock.examStatus != ExamStatus.ACTIVE) return
        val payload = if (text.isBlank()) AnswerPayload(isCleared = true) else AnswerPayload(textAnswer = text)
        shortAnswerDebounceJob?.cancel()
        shortAnswerDebounceJob = viewModelScope.launch {
            val saved = repo.saveAnswerLocally(
                examId = exam.examId,
                sessionId = exam.sessionId,
                questionId = questionId,
                payload = payload,
            )
            saved.onFailure { handleAnswerSaveFailure(it) }
            if (saved.isSuccess) {
                delay(450L)
                triggerSyncWithBackoff()
            }
        }
    }

    fun triggerManualSync() {
        triggerSyncWithBackoff()
    }

    private fun triggerSyncWithBackoff() {
        val repo = repository ?: return
        retrySyncJob?.cancel()
        retrySyncJob = viewModelScope.launch {
            var attempt = 0
            while (isActive && _uiState.value.isExamInForegroundRoute) {
                val ok = repo.flushQueue()
                if (ok || repo.sessionExpired.value || repo.sessionForbidden.value) break
                attempt += 1
                val serverRetryMs = repo.consumeServerRetryAfterMs()
                val waitMs = serverRetryMs?.coerceAtLeast(1000L) ?: repo.computeBackoffMs(attempt)
                delay(waitMs)
            }
        }
    }

    private fun handleAnswerSaveFailure(err: Throwable) {
        when (err) {
            is CryptoUnavailableException -> showCryptoUnavailableError()
            is ApiHttpException -> {
                val ctx = getApplication<Application>()
                _uiState.update {
                    it.copy(
                        error = ClientError(
                            title = ctx.getString(R.string.sync_queue_details_title),
                            message = ctx.getString(R.string.error_payload_too_large),
                            nextStep = ctx.getString(R.string.action_close),
                            supportCode = err.errorCode,
                        )
                    )
                }
            }
        }
    }

    private fun formatRateLimitMessage(ctx: Application, retryAfterMs: Long?): String {
        if (retryAfterMs != null && retryAfterMs > 0L) {
            val seconds = ((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)
            return ctx.getString(R.string.error_rate_limited_seconds, seconds)
        }
        return ctx.getString(R.string.error_rate_limited)
    }

    fun toggleQuestionFlag(questionId: String) {
        val repo = repository ?: return
        viewModelScope.launch {
            repo.toggleQuestionFlag(questionId)
        }
    }

    fun openReviewScreen() {
        if (_uiState.value.clock.examStatus == ExamStatus.NOT_STARTED) return
        _uiState.update {
            it.copy(
                currentRoute = ExamRoute.REVIEW_ANSWERS,
                showSubmitConfirmDialog = false,
            )
        }
    }

    fun closeReviewScreen() {
        _uiState.update {
            it.copy(
                currentRoute = ExamRoute.EXAM,
                showSubmitConfirmDialog = false,
            )
        }
    }

    fun openQuestionFromReview(index: Int) {
        val exam = _uiState.value.exam ?: return
        if (index in exam.questions.indices) {
            _uiState.update {
                it.copy(
                    currentQuestionIndex = index,
                    currentRoute = ExamRoute.EXAM,
                    showSubmitConfirmDialog = false,
                )
            }
        }
    }

    fun openSubmitConfirmDialog() {
        _uiState.update { it.copy(showSubmitConfirmDialog = true) }
    }

    fun dismissSubmitConfirmDialog() {
        _uiState.update { it.copy(showSubmitConfirmDialog = false) }
    }

    fun openHelpDialog() {
        val state = _uiState.value
        if (state.isSubmittingHelpRequest || state.helpRequest?.status == HelpRequestStatus.OPEN) return
        _uiState.update { it.copy(showHelpDialog = true) }
    }

    fun dismissHelpDialog() {
        _uiState.update { it.copy(showHelpDialog = false) }
    }

    fun submitHelpRequest(kind: HelpRequestKind) {
        val repo = repository ?: return
        val ctx = getApplication<Application>()
        val state = _uiState.value
        if (state.isSubmittingHelpRequest || state.helpRequest?.status == HelpRequestStatus.OPEN) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    isSubmittingHelpRequest = true,
                    showHelpDialog = false,
                    helpCooldownNotice = null,
                )
            }
            try {
                when (val result = repo.requestHelp(kind)) {
                    is HelpRequestSubmitResult.ActiveOrResolved -> {
                        _uiState.update { it.copy(helpCooldownNotice = null) }
                    }
                    HelpRequestSubmitResult.NetworkUnavailable -> {
                        // Offline queued state (PENDING_SEND) is observed reactively via helpRequestFlow
                    }
                    is HelpRequestSubmitResult.RateLimited -> {
                        val msg = if (result.retryAfterMs != null && result.retryAfterMs > 0L) {
                            val sec = ((result.retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)
                            ctx.getString(R.string.help_cooldown_seconds, sec)
                        } else {
                            ctx.getString(R.string.help_cooldown_generic)
                        }
                        _uiState.update { it.copy(helpCooldownNotice = msg) }
                    }
                    is HelpRequestSubmitResult.Rejected -> {
                        _uiState.update {
                            it.copy(helpCooldownNotice = ctx.getString(R.string.help_rejected_notice))
                        }
                    }
                    HelpRequestSubmitResult.TlsError,
                    HelpRequestSubmitResult.Unauthorized,
                    HelpRequestSubmitResult.Forbidden -> {
                        // Handled reactively via repo.tlsPairingRequired / repo.sessionExpired / repo.sessionForbidden
                    }
                }
            } finally {
                _uiState.update { it.copy(isSubmittingHelpRequest = false) }
            }
        }
    }

    fun dismissHelpCooldownNotice() {
        _uiState.update { it.copy(helpCooldownNotice = null) }
    }

    fun openMessagesDialog() {
        _uiState.update { it.copy(showMessagesDialog = true) }
    }

    fun dismissMessagesDialog() {
        _uiState.update { it.copy(showMessagesDialog = false) }
    }

    fun dismissTeacherMessageBanner(messageSeq: Long) {
        val repo = repository ?: return
        viewModelScope.launch {
            repo.dismissMessageBanner(messageSeq)
        }
    }

    fun openSyncDetailsDialog() {
        _uiState.update { it.copy(showSyncDetailsDialog = true) }
    }

    fun dismissSyncDetailsDialog() {
        _uiState.update { it.copy(showSyncDetailsDialog = false) }
    }

    fun submitExam(serverFinalized: Boolean = false) {
        val repo = repository ?: return
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    showSubmitConfirmDialog = false,
                    error = null,
                    submissionPendingMessage = null,
                    submissionPendingSupportCode = null,
                )
            }
            when (val result = repo.submitExam(serverFinalized = serverFinalized)) {
                is SubmissionResult.Confirmed -> {
                    // Handled reactively by confirmedReceipt collector
                }

                is SubmissionResult.PendingConnection -> {
                    val pendingMessage = when (result.supportCode) {
                        "ERR-SUB-QUEUE" -> ctx.getString(R.string.submission_pending_queue_body)
                        "ERR-SUB-PENDING" -> ctx.getString(R.string.submission_pending_server_body)
                        "ERR-TLS-02" -> ctx.getString(R.string.error_cert_mismatch)
                        "ERR-RATE-429" -> formatSubmissionRateLimitMessage(ctx, result.retryAfterMs)
                        else -> ctx.getString(R.string.submission_pending_body)
                    }
                    _uiState.update {
                        it.copy(
                            isAutoFinalizingEndedExam = false,
                            showSubmissionPendingDialog = true,
                            submissionPendingMessage = pendingMessage,
                            submissionPendingSupportCode = result.supportCode,
                        )
                    }
                }

                is SubmissionResult.VerificationFailed -> {
                    _uiState.update {
                        it.copy(
                            isAutoFinalizingEndedExam = false,
                            showSubmissionPendingDialog = true,
                            submissionPendingMessage = result.message,
                            submissionPendingSupportCode = result.supportCode,
                        )
                    }
                }

                is SubmissionResult.ServerRejected -> {
                    if (result.supportCode == "ERR-AUTH-EXPIRED") {
                        handleSessionExpiredFromServer()
                        return@launch
                    }
                    if (result.supportCode == "ERR-AUTH-FORBIDDEN") {
                        handleSessionForbiddenFromServer()
                        return@launch
                    }
                    _uiState.update {
                        it.copy(
                            isAutoFinalizingEndedExam = false,
                            showSubmissionPendingDialog = true,
                            submissionPendingMessage = result.message,
                            submissionPendingSupportCode = result.supportCode,
                        )
                    }
                }
            }
        }
    }

    fun dismissSubmissionPendingDialog() {
        _uiState.update {
            it.copy(
                showSubmissionPendingDialog = false,
                submissionPendingMessage = null,
                submissionPendingSupportCode = null,
            )
        }
    }

    fun finishAndReturnHome() {
        viewModelScope.launch {
            repository?.clearAfterDismissingReceipt()
            _uiState.update { prev ->
                ExamUiState(
                    useSimulator = prev.useSimulator,
                    manualHost = prev.manualHost,
                    manualPort = prev.manualPort,
                    manualJoinCode = if (prev.useSimulator) FakeExamServer.SAMPLE_JOIN_CODE else "",
                    noticeAcknowledged = prev.noticeAcknowledged,
                    savedReceipts = prev.savedReceipts,
                    deviceHealth = deviceCareMonitor.inspect(),
                    isWindowFlagSecureActive = prev.isWindowFlagSecureActive,
                )
            }
        }
    }

    fun onAppBackgrounded() {
        if (_uiState.value.isExamInForegroundRoute) {
            backgroundedAtElapsedMs = SystemClock.elapsedRealtime()
            viewModelScope.launch {
                repository?.reportObservableEvent(
                    ObservableEventType.APP_BACKGROUNDED,
                    detail = "Activity moved to background",
                )
            }
        }
    }

    fun onAppForegrounded() {
        refreshDeviceHealth()
        if (_uiState.value.isExamInForegroundRoute) {
            val bgStart = backgroundedAtElapsedMs
            backgroundedAtElapsedMs = null
            val durationMs = bgStart?.let { (SystemClock.elapsedRealtime() - it).coerceAtLeast(0L) }
            viewModelScope.launch {
                repository?.reportObservableEvent(
                    ObservableEventType.APP_FOREGROUNDED,
                    detail = "Activity returned to foreground",
                    durationMs = durationMs,
                )
                handleHeartbeatResult()
            }
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    // Simulator controls for offline testing
    fun updateSimulatorConfig(transform: (FakeServerConfig) -> FakeServerConfig) {
        fakeServer.updateConfig(transform)
        val newConfig = fakeServer.config.value
        updateWindowFlagSecureStatus(!newConfig.forceFlagSecureFailure)
        if (_uiState.value.isExamInForegroundRoute) {
            viewModelScope.launch {
                if (!newConfig.isOffline) {
                    handleHeartbeatResult()
                }
            }
        }
    }

    fun extendServerTime(minutes: Int) {
        fakeServer.extendTimeMinutes(minutes)
        if (_uiState.value.isExamInForegroundRoute) {
            viewModelScope.launch { handleHeartbeatResult() }
        }
    }

    fun resolveSimulatorHelpRequest() {
        viewModelScope.launch {
            fakeServer.resolveHelpRequestForTest()
            if (_uiState.value.isExamInForegroundRoute) {
                handleHeartbeatResult()
            }
        }
    }

    fun sendSimulatorTeacherMessage(severity: TeacherMessageSeverity) {
        val ctx = getApplication<Application>()
        val text = if (severity == TeacherMessageSeverity.WARNING) {
            ctx.getString(R.string.sim_sample_warning_text)
        } else {
            ctx.getString(R.string.sim_sample_info_text)
        }
        viewModelScope.launch {
            fakeServer.sendTeacherMessageForTest(text = text, severity = severity)
            if (_uiState.value.isExamInForegroundRoute) {
                handleHeartbeatResult()
            }
        }
    }

    private suspend fun handleHeartbeatResult() {
        val repo = repository ?: return
        val result = repo.sendHeartbeat()
        result.onSuccess { snapshot ->
            _uiState.update { it.copy(clock = snapshot) }
            if (snapshot.examStatus == ExamStatus.ACTIVE) {
                _uiState.value.exam?.let { prefetchExamAssets(it) }
            }
            if (snapshot.examStatus == ExamStatus.ENDED &&
                _uiState.value.isExamInForegroundRoute &&
                !_uiState.value.isAutoFinalizingEndedExam
            ) {
                _uiState.update { it.copy(isAutoFinalizingEndedExam = true) }
                submitExam(serverFinalized = true)
            }
        }
    }

    private fun handleSessionExpiredFromServer() {
        val ctx = getApplication<Application>()
        stopExamLoops()
        viewModelScope.launch {
            repository?.clearExpiredSessionTokenOnly()
            _uiState.update { prev ->
                prev.copy(
                    currentRoute = ExamRoute.LOGIN,
                    pendingLoginMatch = null,
                    pinInput = "",
                    isAutoFinalizingEndedExam = false,
                    error = ClientError(
                        title = ctx.getString(R.string.login_headline),
                        message = ctx.getString(R.string.login_session_expired),
                        nextStep = ctx.getString(R.string.login_submit_button),
                        supportCode = "ERR-AUTH-EXPIRED",
                    ),
                )
            }
        }
    }

    private fun handleSessionForbiddenFromServer() {
        val ctx = getApplication<Application>()
        stopExamLoops()
        viewModelScope.launch {
            repository?.clearExpiredSessionTokenOnly()
            _uiState.update { prev ->
                prev.copy(
                    currentRoute = ExamRoute.LOGIN,
                    pendingLoginMatch = null,
                    pinInput = "",
                    isAutoFinalizingEndedExam = false,
                    error = ClientError(
                        title = ctx.getString(R.string.login_headline),
                        message = ctx.getString(R.string.login_session_forbidden),
                        nextStep = ctx.getString(R.string.login_submit_button),
                        supportCode = "ERR-AUTH-FORBIDDEN",
                    ),
                )
            }
        }
    }

    private fun prefetchExamAssets(exam: ExamPackage) {
        val repo = repository ?: return
        if (repo.serverClock.currentSnapshot().examStatus != ExamStatus.ACTIVE) return
        if (assetPrefetchJob?.isActive == true) return
        val assetIds = (exam.questions.flatMap { it.assetIds } +
            exam.questions.flatMap { q -> q.options.mapNotNull { it.assetId } }).distinct()
        if (assetIds.isEmpty()) return
        if (assetIds.all { _uiState.value.loadedAssets.containsKey(it) }) return

        assetPrefetchJob = viewModelScope.launch {
            for (assetId in assetIds) {
                if (!isActive || repo.serverClock.currentSnapshot().examStatus != ExamStatus.ACTIVE) break
                if (_uiState.value.loadedAssets.containsKey(assetId)) continue
                val res = repo.fetchAssetBytes(assetId)
                if (res.isSuccess) {
                    val bytes = res.getOrThrow()
                    _uiState.update { prev ->
                        prev.copy(loadedAssets = prev.loadedAssets + (assetId to bytes))
                    }
                } else {
                    val err = res.exceptionOrNull()
                    when {
                        err is TlsCertificateValidationException ||
                            err is SessionExpiredException ||
                            err is SessionForbiddenException -> break
                        err is ApiHttpException && err.httpCode == 409 -> break
                        err is ApiHttpException && err.httpCode == 429 -> {
                            delay((err.retryAfterMs ?: 2000L).coerceIn(500L, 60_000L))
                        }
                    }
                }
            }
        }
    }

    private fun startExamLoops() {
        val repo = repository ?: return
        countdownTickerJob?.cancel()
        countdownTickerJob = viewModelScope.launch {
            while (isActive && _uiState.value.isExamInForegroundRoute) {
                _uiState.update {
                    it.copy(clock = repo.serverClock.currentSnapshot())
                }
                delay(1000L)
            }
        }

        heartbeatJob?.cancel()
        heartbeatJob = viewModelScope.launch {
            var nextDelayMs = if (_uiState.value.useSimulator && serverConfig.value.useDemoFastHeartbeat) {
                5_000L
            } else {
                ExamRepository.DEFAULT_HEARTBEAT_INTERVAL_MS
            }
            while (isActive && _uiState.value.isExamInForegroundRoute) {
                delay(nextDelayMs)
                handleHeartbeatResult()
                refreshDeviceHealth()
                val baseIntervalMs = if (_uiState.value.useSimulator && serverConfig.value.useDemoFastHeartbeat) {
                    5_000L
                } else {
                    ExamRepository.DEFAULT_HEARTBEAT_INTERVAL_MS
                }
                nextDelayMs = maxOf(baseIntervalMs, repo.consumeHeartbeatRetryAfterMs() ?: 0L)
            }
        }

        liveEventsJob?.cancel()
        liveEventsJob = viewModelScope.launch {
            repo.observeLiveEvents().collect { liveEvent ->
                when (liveEvent) {
                    is LiveServerEvent.ExamStatusChanged -> {
                        val snapshot = repo.applyLiveTimingUpdate(
                            serverTimeMs = liveEvent.serverTimeMs,
                            deadlineEpochMs = liveEvent.studentDeadlineMs,
                            examStatus = liveEvent.status,
                        )
                        _uiState.update { it.copy(clock = snapshot) }
                        if (liveEvent.status == ExamStatus.ENDED &&
                            _uiState.value.isExamInForegroundRoute &&
                            !_uiState.value.isAutoFinalizingEndedExam
                        ) {
                            _uiState.update { it.copy(isAutoFinalizingEndedExam = true) }
                            submitExam(serverFinalized = true)
                        } else if (liveEvent.status == ExamStatus.ACTIVE) {
                            repo.resyncAfterReconnect()
                            _uiState.value.exam?.let { prefetchExamAssets(it) }
                        }
                    }

                    is LiveServerEvent.TimeSync -> {
                        val currentClock = repo.serverClock.currentSnapshot()
                        val snapshot = repo.applyLiveTimingUpdate(
                            serverTimeMs = liveEvent.serverTimeMs,
                            deadlineEpochMs = currentClock.deadlineEpochMs,
                            examStatus = currentClock.examStatus,
                        )
                        _uiState.update { it.copy(clock = snapshot) }
                    }

                    is LiveServerEvent.SessionRevoked -> {
                        when (liveEvent.reason) {
                            SessionRevokeReason.EXAM_ENDED -> {
                                _uiState.update { it.copy(isAutoFinalizingEndedExam = true) }
                                submitExam(serverFinalized = true)
                            }
                            SessionRevokeReason.FORBIDDEN -> {
                                handleSessionForbiddenFromServer()
                            }
                            else -> {
                                handleSessionExpiredFromServer()
                            }
                        }
                    }

                    is LiveServerEvent.TeacherMessageReceived -> {
                        if (_uiState.value.exam != null) {
                            repo.onLiveTeacherMessage(liveEvent.message)
                        }
                    }

                    is LiveServerEvent.ConnectionDegraded -> {
                        // Fall back to REST state/messages polling while WebSocket backs off or stopped (1008/1013)
                        repo.resyncAfterReconnect(flushPendingAfter = true)
                        handleHeartbeatResult()
                    }

                    is LiveServerEvent.TlsPinFailed -> {
                        repo.notifyTlsPairingRequired()
                    }

                    LiveServerEvent.Reconnected -> {
                        repo.resyncAfterReconnect()
                        repo.flushLifecycleEvents()
                        if (repo.serverClock.currentSnapshot().examStatus == ExamStatus.ACTIVE) {
                            _uiState.value.exam?.let { prefetchExamAssets(it) }
                        }
                    }
                }
            }
        }
    }

    private fun stopExamLoops() {
        countdownTickerJob?.cancel()
        heartbeatJob?.cancel()
        liveEventsJob?.cancel()
        retrySyncJob?.cancel()
        shortAnswerDebounceJob?.cancel()
        assetPrefetchJob?.cancel()
    }

    private fun buildTlsRescanClientError(ctx: Application, supportCode: String): ClientError =
        ClientError(
            title = ctx.getString(R.string.error_tls_rescan_title),
            message = ctx.getString(R.string.error_cert_mismatch),
            nextStep = ctx.getString(R.string.action_rescan_qr),
            supportCode = supportCode,
            isTlsRescanRequired = true,
        )

    private fun showTlsRescanError(supportCode: String) {
        val ctx = getApplication<Application>()
        _uiState.update {
            it.copy(
                error = buildTlsRescanClientError(ctx, supportCode),
                showSubmissionPendingDialog = false,
            )
        }
    }

    private fun formatSubmissionRateLimitMessage(ctx: Application, retryAfterMs: Long?): String {
        if (retryAfterMs != null && retryAfterMs > 0L) {
            val seconds = ((retryAfterMs + 999L) / 1000L).coerceAtLeast(1L)
            return ctx.getString(R.string.error_submission_rate_limited_seconds, seconds)
        }
        return ctx.getString(R.string.error_submission_rate_limited)
    }

    private fun showCryptoUnavailableError() {
        val ctx = getApplication<Application>()
        _uiState.update {
            it.copy(
                error = ClientError(
                    title = ctx.getString(R.string.error_crypto_unavailable_title),
                    message = ctx.getString(R.string.error_crypto_unavailable_body),
                    nextStep = ctx.getString(R.string.action_close),
                    supportCode = "ERR-CRYPTO-KEYSTORE",
                )
            )
        }
    }

    override fun onCleared() {
        stopExamLoops()
        super.onCleared()
    }
}
