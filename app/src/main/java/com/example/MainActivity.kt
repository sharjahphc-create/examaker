package com.example

import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.ui.ExamRoute
import com.example.ui.ExamViewModel
import com.example.ui.components.QrScannerDialog
import com.example.ui.components.SimulatorControlsDialog
import com.example.ui.screens.ConfirmIdentityScreen
import com.example.ui.screens.DatabaseRecoveryScreen
import com.example.ui.screens.ExamScreen
import com.example.ui.screens.JoinScreen
import com.example.ui.screens.LoginScreen
import com.example.ui.screens.ReceiptScreen
import com.example.ui.screens.ReviewAnswersScreen
import com.example.ui.theme.ExamMakerTheme

class MainActivity : ComponentActivity() {

    private val viewModel: ExamViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        // Apply FLAG_SECURE before any sensitive content renders if resuming an exam window
        applyFlagSecureIfNeeded(shouldProtect = true)
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            val uiState by viewModel.uiState.collectAsStateWithLifecycle()
            val simConfig by viewModel.serverConfig.collectAsStateWithLifecycle()
            var showSimulatorDialog by remember { mutableStateOf(false) }
            var showRescanQrDialog by remember { mutableStateOf(false) }

            // Re-apply and verify FLAG_SECURE BEFORE rendering any sensitive screen
            val protectionVerified = applyFlagSecureIfNeeded(uiState.requiresScreenProtection)
            LaunchedEffect(protectionVerified, uiState.requiresScreenProtection, simConfig.forceFlagSecureFailure) {
                viewModel.updateWindowFlagSecureStatus(protectionVerified)
            }

            ExamMakerTheme {
                if (showRescanQrDialog) {
                    QrScannerDialog(
                        showDemoButton = uiState.useSimulator,
                        onQrDetected = { raw ->
                            showRescanQrDialog = false
                            viewModel.rescanQrForCertificateRotation(raw)
                        },
                        onDismiss = { showRescanQrDialog = false },
                        secureWindow = uiState.requiresScreenProtection,
                    )
                }

                if (showSimulatorDialog) {
                    SimulatorControlsDialog(
                        config = simConfig,
                        onUpdate = viewModel::updateSimulatorConfig,
                        onExtendTime = viewModel::extendServerTime,
                        onResolveHelp = viewModel::resolveSimulatorHelpRequest,
                        onSendTeacherMessage = viewModel::sendSimulatorTeacherMessage,
                        onDismiss = { showSimulatorDialog = false },
                        secureWindow = uiState.requiresScreenProtection,
                    )
                }

                when (uiState.currentRoute) {
                    ExamRoute.DATABASE_RECOVERY -> {
                        DatabaseRecoveryScreen(
                            supportCode = uiState.databaseErrorCode ?: "ERR-DB-MIGRATION",
                            isLoading = uiState.isLoading,
                            onConfirmEraseLocalData = viewModel::eraseLocalDatabaseAndReinitialize,
                        )
                    }

                    ExamRoute.JOIN -> {
                        JoinScreen(
                            state = uiState,
                            onToggleSimulatorMode = viewModel::setSimulatorMode,
                            onOpenSimulator = { showSimulatorDialog = true },
                            onOpenNotice = viewModel::openNoticeDialog,
                            onAcknowledgeNotice = viewModel::acknowledgeNotice,
                            onDismissNotice = viewModel::dismissNoticeDialog,
                            onManualFieldsChanged = viewModel::updateManualFields,
                            onConnectManual = viewModel::onConnectManual,
                            onQrScanned = viewModel::onQrCodeScanned,
                            onVerificationConfirmed = viewModel::confirmVerificationCode,
                            onOpenMyReceipts = viewModel::openMyReceiptsDialog,
                            onDismissMyReceipts = viewModel::dismissMyReceiptsDialog,
                            onOpenSavedReceipt = viewModel::openSavedReceipt,
                            onDeleteSavedReceipt = viewModel::deleteSavedReceipt,
                            onDismissError = viewModel::dismissError,
                        )
                    }

                    ExamRoute.LOGIN -> {
                        LoginScreen(
                            state = uiState,
                            onBackToJoin = viewModel::navigateBackToJoin,
                            onOpenSimulator = { showSimulatorDialog = true },
                            onInputsChanged = viewModel::updateLoginInputs,
                            onSubmitLogin = viewModel::submitLogin,
                            onDismissError = viewModel::dismissError,
                            onRescanQr = { showRescanQrDialog = true },
                        )
                    }

                    ExamRoute.CONFIRM_IDENTITY -> {
                        val match = uiState.pendingLoginMatch
                        if (match != null) {
                            ConfirmIdentityScreen(
                                state = uiState,
                                match = match,
                                onConfirmYes = { viewModel.confirmIdentity(true) },
                                onNotMe = { viewModel.confirmIdentity(false) },
                                onDismissError = viewModel::dismissError,
                                onRescanQr = { showRescanQrDialog = true },
                            )
                        }
                    }

                    ExamRoute.EXAM -> {
                        ExamScreen(
                            state = uiState,
                            onOpenSimulator = { showSimulatorDialog = true },
                            onSelectQuestion = viewModel::selectQuestion,
                            onDiscreteAnswer = viewModel::saveDiscreteAnswer,
                            onShortAnswerChanged = viewModel::updateShortAnswer,
                            onClearAnswer = viewModel::clearAnswer,
                            onToggleFlag = viewModel::toggleQuestionFlag,
                            onOpenReview = viewModel::openReviewScreen,
                            onSubmitExam = { viewModel.submitExam(false) },
                            onOpenHelpDialog = viewModel::openHelpDialog,
                            onDismissHelpDialog = viewModel::dismissHelpDialog,
                            onSubmitHelpRequest = viewModel::submitHelpRequest,
                            onDismissHelpCooldownNotice = viewModel::dismissHelpCooldownNotice,
                            onOpenMessagesDialog = viewModel::openMessagesDialog,
                            onDismissMessagesDialog = viewModel::dismissMessagesDialog,
                            onDismissMessageBanner = viewModel::dismissTeacherMessageBanner,
                            onOpenSyncDetails = viewModel::openSyncDetailsDialog,
                            onDismissSyncDetails = viewModel::dismissSyncDetailsDialog,
                            onRetrySync = viewModel::triggerManualSync,
                            onDismissPendingDialog = viewModel::dismissSubmissionPendingDialog,
                            onAcknowledgeNotice = viewModel::acknowledgeNotice,
                            onDismissNotice = viewModel::dismissNoticeDialog,
                            onDismissError = viewModel::dismissError,
                            onRescanQr = { showRescanQrDialog = true },
                        )
                    }

                    ExamRoute.REVIEW_ANSWERS -> {
                        ReviewAnswersScreen(
                            state = uiState,
                            onBackToExam = viewModel::closeReviewScreen,
                            onJumpToQuestion = viewModel::openQuestionFromReview,
                            onRequestSubmitConfirm = viewModel::openSubmitConfirmDialog,
                            onDismissSubmitConfirm = viewModel::dismissSubmitConfirmDialog,
                            onConfirmSubmitExam = { viewModel.submitExam(false) },
                            onDismissPendingDialog = viewModel::dismissSubmissionPendingDialog,
                            onDismissError = viewModel::dismissError,
                            onRescanQr = { showRescanQrDialog = true },
                        )
                    }

                    ExamRoute.RECEIPT -> {
                        uiState.receipt?.let { receipt ->
                            ReceiptScreen(
                                receipt = receipt,
                                onMarkReceiptSaved = viewModel::markReceiptSaved,
                                onDone = viewModel::finishAndReturnHome,
                            )
                        }
                    }
                }
            }
        }
    }

    override fun onStart() {
        super.onStart()
        viewModel.onAppForegrounded()
    }

    override fun onStop() {
        super.onStop()
        viewModel.onAppBackgrounded()
    }

    override fun onResume() {
        super.onResume()
        val active = applyFlagSecureIfNeeded(viewModel.uiState.value.requiresScreenProtection)
        viewModel.updateWindowFlagSecureStatus(active)
    }

    private fun applyFlagSecureIfNeeded(shouldProtect: Boolean): Boolean {
        if (shouldProtect) {
            window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
        return (window.attributes.flags and WindowManager.LayoutParams.FLAG_SECURE) != 0
    }
}
