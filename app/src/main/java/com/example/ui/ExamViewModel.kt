package com.example.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.R
import com.example.core.data.DeviceCareMonitor
import com.example.core.data.DeviceHealthStatus
import com.example.core.data.ExamDatabase
import com.example.core.data.ExamRepository
import com.example.core.data.NoticePreferences
import com.example.core.data.PersistedSubmissionState
import com.example.core.data.SyncStatusSnapshot
import com.example.core.model.AnswerPayload
import com.example.core.model.ClientError
import com.example.core.model.ExamPackage
import com.example.core.model.ExamServerEndpoint
import com.example.core.model.ExamStatus
import com.example.core.model.ObservableEventType
import com.example.core.model.SaveState
import com.example.core.model.ServerConnectionResult
import com.example.core.model.StudentLoginResult
import com.example.core.model.SubmissionReceipt
import com.example.core.model.SubmissionResult
import com.example.core.network.FakeExamServer
import com.example.core.network.FakeServerConfig
import com.example.core.network.QrPayloadParser
import com.example.core.security.KeystoreCryptoManager
import com.example.core.time.ExamClockSnapshot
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

enum class ExamRoute {
    JOIN,
    LOGIN,
    CONFIRM_IDENTITY,
    EXAM,
    RECEIPT,
}

data class ExamUiState(
    val currentRoute: ExamRoute = ExamRoute.JOIN,
    val isLoading: Boolean = false,
    val noticeAcknowledged: Boolean = false,
    val showNoticeDialog: Boolean = false,

    // Join screen state
    val manualHost: String = "192.168.1.40",
    val manualPort: String = "8443",
    val manualJoinCode: String = FakeExamServer.SAMPLE_JOIN_CODE,
    val pendingEndpoint: ExamServerEndpoint? = null,
    val pendingVerificationCode: String? = null,
    val connectedServerName: String = "",
    val connectedExamTitle: String = "",
    val isPracticeMode: Boolean = false,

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
    val answers: Map<String, Pair<AnswerPayload, SaveState>> = emptyMap(),
    val clock: ExamClockSnapshot = ExamClockSnapshot(),
    val syncStatus: SyncStatusSnapshot = SyncStatusSnapshot(),
    val showReviewDialog: Boolean = false,
    val showSyncDetailsDialog: Boolean = false,
    val showSubmissionPendingDialog: Boolean = false,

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
            currentRoute == ExamRoute.RECEIPT
}

class ExamViewModel(application: Application) : AndroidViewModel(application) {

    private val database = ExamDatabase.getInstance(application)
    private val crypto = KeystoreCryptoManager()
    val fakeServer = FakeExamServer()
    private val repository = ExamRepository(
        dao = database.examDao(),
        serverApi = fakeServer,
        crypto = crypto,
    )
    private val noticePrefs = NoticePreferences(application)
    private val deviceCareMonitor = DeviceCareMonitor(application)

    private val _uiState = MutableStateFlow(ExamUiState())
    val uiState: StateFlow<ExamUiState> = _uiState.asStateFlow()

    val serverConfig: StateFlow<FakeServerConfig> = fakeServer.config
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), FakeServerConfig())

    private var heartbeatJob: Job? = null
    private var retrySyncJob: Job? = null
    private var countdownTickerJob: Job? = null
    private var shortAnswerDebounceJob: Job? = null

    init {
        viewModelScope.launch {
            noticePrefs.isNoticeAcknowledged.collect { acked ->
                _uiState.update { it.copy(noticeAcknowledged = acked) }
            }
        }
        viewModelScope.launch {
            repository.answersFlow.collect { map ->
                _uiState.update { it.copy(answers = map) }
            }
        }
        viewModelScope.launch {
            repository.syncStatusFlow.collect { sync ->
                _uiState.update { it.copy(syncStatus = sync) }
            }
        }
        viewModelScope.launch {
            repository.confirmedReceipt.collect { receipt ->
                if (receipt != null) {
                    stopExamLoops()
                    _uiState.update {
                        it.copy(
                            currentRoute = ExamRoute.RECEIPT,
                            receipt = receipt,
                            showReviewDialog = false,
                            showSubmissionPendingDialog = false,
                        )
                    }
                }
            }
        }
        restoreIfProcessKilled()
        refreshDeviceHealth()
    }

    private fun restoreIfProcessKilled() {
        viewModelScope.launch {
            val restored = repository.restoreSessionIfPresent() ?: return@launch
            _uiState.update {
                it.copy(
                    currentRoute = ExamRoute.EXAM,
                    pendingEndpoint = restored.endpoint,
                    connectedServerName = "Room 204 Server (${restored.endpoint.host}:${restored.endpoint.port})",
                    connectedExamTitle = restored.exam.title,
                    isPracticeMode = restored.exam.isPracticeMode,
                    studentId = restored.studentId,
                    studentName = restored.studentName,
                    exam = restored.exam,
                    clock = repository.serverClock.currentSnapshot(),
                    showSubmissionPendingDialog = restored.submissionState == PersistedSubmissionState.SUBMISSION_PENDING,
                )
            }
            startExamLoops()
            repository.resyncAfterReconnect()
        }
    }

    fun refreshDeviceHealth() {
        _uiState.update { it.copy(deviceHealth = deviceCareMonitor.inspect()) }
    }

    fun updateWindowFlagSecureStatus(active: Boolean) {
        val simulatedFail = serverConfig.value.forceFlagSecureFailure
        val effectiveActive = active && !simulatedFail
        _uiState.update { it.copy(isWindowFlagSecureActive = effectiveActive) }
        if (!effectiveActive && _uiState.value.requiresScreenProtection) {
            viewModelScope.launch {
                repository.reportObservableEvent(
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

    fun updateManualFields(host: String, port: String, joinCode: String) {
        _uiState.update {
            it.copy(manualHost = host, manualPort = port, manualJoinCode = joinCode, error = null)
        }
    }

    fun onQrCodeScanned(rawPayload: String) {
        val endpoint = QrPayloadParser.parse(rawPayload)
        if (endpoint == null) {
            val ctx = getApplication<Application>()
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
            return
        }
        connectEndpoint(endpoint)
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
        connectEndpoint(endpoint)
    }

    private fun connectEndpoint(endpoint: ExamServerEndpoint) {
        val ctx = getApplication<Application>()
        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            when (val res = repository.connectToServer(endpoint, FakeExamServer.SUPPORTED_API_VERSION)) {
                is ServerConnectionResult.Connected -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pendingEndpoint = endpoint,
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
                            error = ClientError(
                                title = ctx.getString(R.string.join_headline),
                                message = ctx.getString(R.string.error_cert_mismatch),
                                nextStep = ctx.getString(R.string.join_scan_qr_button),
                                supportCode = res.supportCode,
                            ),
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

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null, notMeAlertSent = false) }
            when (val res = repository.login(endpoint, state.studentIdInput, state.pinInput)) {
                is StudentLoginResult.RosterMatch -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            pendingLoginMatch = res,
                            pinInput = "", // Clear PIN from UI memory immediately after use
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

                is StudentLoginResult.NetworkError -> {
                    _uiState.update {
                        it.copy(
                            isLoading = false,
                            error = ClientError(
                                title = ctx.getString(R.string.login_headline),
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

    fun confirmIdentity(isMe: Boolean) {
        val ctx = getApplication<Application>()
        val state = _uiState.value
        val endpoint = state.pendingEndpoint ?: return
        val match = state.pendingLoginMatch ?: return

        viewModelScope.launch {
            _uiState.update { it.copy(isLoading = true, error = null) }
            val result = repository.confirmIdentityAndLoadExam(endpoint, match, isMe)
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
                        _uiState.update {
                            it.copy(
                                isLoading = false,
                                pendingLoginMatch = null,
                                studentId = match.studentId,
                                studentName = match.displayName,
                                exam = exam,
                                isPracticeMode = exam.isPracticeMode,
                                currentQuestionIndex = 0,
                                clock = repository.serverClock.currentSnapshot(),
                                currentRoute = ExamRoute.EXAM,
                                showNoticeDialog = !it.noticeAcknowledged,
                            )
                        }
                        startExamLoops()
                    }
                },
                onFailure = {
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
                },
            )
        }
    }

    fun navigateBackToJoin() {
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
        shortAnswerDebounceJob?.cancel()
        viewModelScope.launch {
            repository.saveAnswerLocally(
                examId = exam.examId,
                sessionId = exam.sessionId,
                questionId = questionId,
                payload = payload,
            )
            triggerSyncWithBackoff()
        }
    }

    fun updateShortAnswer(questionId: String, text: String) {
        val exam = _uiState.value.exam ?: return
        val payload = AnswerPayload(textAnswer = text)
        shortAnswerDebounceJob?.cancel()
        shortAnswerDebounceJob = viewModelScope.launch {
            repository.saveAnswerLocally(
                examId = exam.examId,
                sessionId = exam.sessionId,
                questionId = questionId,
                payload = payload,
            )
            delay(450L)
            triggerSyncWithBackoff()
        }
    }

    fun triggerManualSync() {
        triggerSyncWithBackoff()
    }

    private fun triggerSyncWithBackoff() {
        retrySyncJob?.cancel()
        retrySyncJob = viewModelScope.launch {
            var attempt = 0
            while (isActive && _uiState.value.currentRoute == ExamRoute.EXAM) {
                val ok = repository.flushQueue()
                if (ok) break
                attempt += 1
                val waitMs = repository.computeBackoffMs(attempt)
                delay(waitMs)
            }
        }
    }

    fun openReviewDialog() {
        _uiState.update { it.copy(showReviewDialog = true) }
    }

    fun dismissReviewDialog() {
        _uiState.update { it.copy(showReviewDialog = false) }
    }

    fun openSyncDetailsDialog() {
        _uiState.update { it.copy(showSyncDetailsDialog = true) }
    }

    fun dismissSyncDetailsDialog() {
        _uiState.update { it.copy(showSyncDetailsDialog = false) }
    }

    fun submitExam() {
        viewModelScope.launch {
            _uiState.update { it.copy(showReviewDialog = false) }
            when (val result = repository.submitExam()) {
                is SubmissionResult.Confirmed -> {
                    // Handled reactively by confirmedReceipt collector
                }

                is SubmissionResult.PendingConnection -> {
                    _uiState.update { it.copy(showSubmissionPendingDialog = true) }
                }

                is SubmissionResult.ServerRejected -> {
                    val ctx = getApplication<Application>()
                    _uiState.update {
                        it.copy(
                            showSubmissionPendingDialog = true,
                            error = ClientError(
                                title = ctx.getString(R.string.submission_pending_title),
                                message = result.message,
                                nextStep = ctx.getString(R.string.submission_retry_button),
                                supportCode = result.supportCode,
                            ),
                        )
                    }
                }
            }
        }
    }

    fun dismissSubmissionPendingDialog() {
        _uiState.update { it.copy(showSubmissionPendingDialog = false) }
    }

    fun finishAndReturnHome() {
        viewModelScope.launch {
            repository.clearAfterDismissingReceipt()
            _uiState.value = ExamUiState(
                noticeAcknowledged = _uiState.value.noticeAcknowledged,
                deviceHealth = deviceCareMonitor.inspect(),
                isWindowFlagSecureActive = _uiState.value.isWindowFlagSecureActive,
            )
        }
    }

    fun onAppBackgrounded() {
        if (_uiState.value.currentRoute == ExamRoute.EXAM) {
            viewModelScope.launch {
                repository.reportObservableEvent(
                    ObservableEventType.APP_BACKGROUNDED,
                    detail = "Activity moved to background",
                )
            }
        }
    }

    fun onAppForegrounded() {
        refreshDeviceHealth()
        if (_uiState.value.currentRoute == ExamRoute.EXAM) {
            viewModelScope.launch {
                repository.reportObservableEvent(
                    ObservableEventType.APP_FOREGROUNDED,
                    detail = "Activity returned to foreground",
                )
                repository.sendHeartbeat()
            }
        }
    }

    fun dismissError() {
        _uiState.update { it.copy(error = null) }
    }

    // Simulator controls for Milestone 1 verification
    fun updateSimulatorConfig(transform: (FakeServerConfig) -> FakeServerConfig) {
        fakeServer.updateConfig(transform)
        val newConfig = fakeServer.config.value
        updateWindowFlagSecureStatus(!newConfig.forceFlagSecureFailure)
        if (_uiState.value.currentRoute == ExamRoute.EXAM) {
            viewModelScope.launch {
                if (!newConfig.isOffline) {
                    repository.sendHeartbeat()
                }
            }
        }
    }

    fun extendServerTime(minutes: Int) {
        fakeServer.extendTimeMinutes(minutes)
        if (_uiState.value.currentRoute == ExamRoute.EXAM) {
            viewModelScope.launch { repository.sendHeartbeat() }
        }
    }

    private fun startExamLoops() {
        countdownTickerJob?.cancel()
        countdownTickerJob = viewModelScope.launch {
            while (isActive && _uiState.value.currentRoute == ExamRoute.EXAM) {
                _uiState.update {
                    it.copy(clock = repository.serverClock.currentSnapshot())
                }
                delay(1000L)
            }
        }

        heartbeatJob?.cancel()
        heartbeatJob = viewModelScope.launch {
            while (isActive && _uiState.value.currentRoute == ExamRoute.EXAM) {
                delay(5000L)
                repository.sendHeartbeat()
                refreshDeviceHealth()
            }
        }
    }

    private fun stopExamLoops() {
        countdownTickerJob?.cancel()
        heartbeatJob?.cancel()
        retrySyncJob?.cancel()
        shortAnswerDebounceJob?.cancel()
    }

    override fun onCleared() {
        stopExamLoops()
        super.onCleared()
    }
}
