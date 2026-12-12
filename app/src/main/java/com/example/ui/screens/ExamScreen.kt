package com.example.ui.screens

import android.graphics.BitmapFactory
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowForward
import androidx.compose.material.icons.filled.BatteryAlert
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.PauseCircle
import androidx.compose.material.icons.filled.Schedule
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Storage
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamPackage
import com.example.core.model.ExamStatus
import com.example.core.model.Question
import com.example.core.model.QuestionOption
import com.example.core.model.QuestionType
import com.example.core.model.SaveState
import com.example.ui.ExamUiState
import com.example.ui.components.ErrorBannerCard
import com.example.ui.components.NoticeDialog
import com.example.ui.components.SaveStateBadge
import com.example.ui.components.SecureAlertDialog
import com.example.ui.theme.ExamMakerTheme
import com.example.ui.theme.JetBrainsMonoFamily
import java.util.Locale

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ExamScreen(
    state: ExamUiState,
    onOpenSimulator: () -> Unit,
    onSelectQuestion: (Int) -> Unit,
    onDiscreteAnswer: (String, AnswerPayload) -> Unit,
    onShortAnswerChanged: (String, String) -> Unit,
    onClearAnswer: (String) -> Unit,
    onOpenReview: () -> Unit,
    onDismissReview: () -> Unit,
    onSubmitExam: () -> Unit,
    onOpenSyncDetails: () -> Unit,
    onDismissSyncDetails: () -> Unit,
    onRetrySync: () -> Unit,
    onDismissPendingDialog: () -> Unit,
    onAcknowledgeNotice: () -> Unit,
    onDismissNotice: () -> Unit,
    onDismissError: () -> Unit,
) {
    val exam = state.exam ?: return
    val currentQuestion = exam.questions.getOrNull(state.currentQuestionIndex) ?: return

    BackHandler {
        onOpenReview()
    }

    if (state.showNoticeDialog) {
        NoticeDialog(
            onAcknowledge = onAcknowledgeNotice,
            onDismiss = onDismissNotice,
            secureWindow = true,
        )
    }

    if (state.showSyncDetailsDialog) {
        SecureAlertDialog(
            onDismissRequest = onDismissSyncDetails,
            title = { Text(stringResource(R.string.sync_queue_details_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    SaveStateBadge(saveState = state.syncStatus.overallSaveState)
                    Text(
                        text = if (state.syncStatus.pendingEventCount > 0) {
                            stringResource(R.string.sync_queue_pending_count, state.syncStatus.pendingEventCount)
                        } else {
                            stringResource(R.string.sync_queue_all_synced)
                        },
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    state.syncStatus.lastSyncErrorCode?.let { code ->
                        Text(
                            text = stringResource(R.string.error_code_format, code),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    onRetrySync()
                    onDismissSyncDetails()
                }) {
                    Text(stringResource(R.string.sync_retry_now))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissSyncDetails) {
                    Text(stringResource(R.string.action_close))
                }
            },
        )
    }

    if (state.showReviewDialog) {
        val answeredCount = exam.questions.count { q ->
            val answer = state.answers[q.id]?.payload
            answer != null && !answer.isEmpty()
        }
        val unansweredCount = exam.questions.size - answeredCount

        SecureAlertDialog(
            onDismissRequest = onDismissReview,
            title = { Text(stringResource(R.string.review_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = stringResource(R.string.review_answered_summary, answeredCount, exam.questions.size),
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (unansweredCount > 0) {
                        Text(
                            text = stringResource(R.string.review_unanswered_warning, unansweredCount),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                        )
                    }
                    if (state.syncStatus.pendingEventCount > 0) {
                        Text(
                            text = stringResource(R.string.review_unsynced_note, state.syncStatus.pendingEventCount),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onSubmitExam,
                    modifier = Modifier.testTag("confirm_submit_exam_button"),
                ) {
                    Text(stringResource(R.string.review_confirm_submit))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissReview) {
                    Text(stringResource(R.string.review_go_back))
                }
            },
        )
    }

    if (state.showSubmissionPendingDialog) {
        SecureAlertDialog(
            onDismissRequest = onDismissPendingDialog,
            title = { Text(stringResource(R.string.submission_pending_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SaveStateBadge(saveState = SaveState.SUBMISSION_PENDING)
                    Text(
                        text = state.submissionPendingMessage ?: stringResource(R.string.submission_pending_body),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    state.submissionPendingSupportCode?.let { code ->
                        Text(
                            text = stringResource(R.string.error_code_format, code),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onSubmitExam,
                    modifier = Modifier.testTag("retry_submission_button"),
                ) {
                    Text(stringResource(R.string.submission_retry_button))
                }
            },
            dismissButton = {
                TextButton(onClick = onDismissPendingDialog) {
                    Text(stringResource(R.string.action_close))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = exam.title,
                            style = MaterialTheme.typography.titleMedium,
                            maxLines = 1,
                        )
                        Text(
                            text = "${state.studentName} (${state.studentId})",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                },
                actions = {
                    SaveStateBadge(
                        saveState = state.syncStatus.overallSaveState,
                        onClick = onOpenSyncDetails,
                        modifier = Modifier.testTag("save_state_badge"),
                    )
                    if (state.useSimulator) {
                        IconButton(
                            onClick = onOpenSimulator,
                            modifier = Modifier.testTag("exam_simulator_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = stringResource(R.string.cd_simulator_settings),
                            )
                        }
                    }
                },
            )
        },
        bottomBar = {
            Surface(
                tonalElevation = 3.dp,
                shadowElevation = 4.dp,
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .navigationBarsPadding()
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    OutlinedButton(
                        onClick = { onSelectQuestion(state.currentQuestionIndex - 1) },
                        enabled = state.currentQuestionIndex > 0,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("prev_question_button"),
                    ) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(stringResource(R.string.exam_previous))
                    }

                    Spacer(modifier = Modifier.weight(1f))

                    if (state.currentQuestionIndex < exam.questions.lastIndex) {
                        Button(
                            onClick = { onSelectQuestion(state.currentQuestionIndex + 1) },
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("next_question_button"),
                        ) {
                            Text(stringResource(R.string.exam_next))
                            Spacer(modifier = Modifier.width(4.dp))
                            Icon(Icons.AutoMirrored.Filled.ArrowForward, contentDescription = null)
                        }
                    } else {
                        Button(
                            onClick = onOpenReview,
                            enabled = state.clock.examStatus != ExamStatus.NOT_STARTED,
                            modifier = Modifier
                                .height(48.dp)
                                .testTag("review_submit_button"),
                        ) {
                            Text(stringResource(R.string.exam_review_submit))
                        }
                    }
                }
            }
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 640.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // Server Countdown + Status Strip
                ExamClockHeader(
                    remainingMs = state.clock.remainingMs,
                    examStatus = state.clock.examStatus,
                    extensionMinutes = state.clock.extensionMinutes,
                    isPracticeMode = state.isPracticeMode,
                    isFlagSecureActive = state.isWindowFlagSecureActive,
                )

                // Block exam content if FLAG_SECURE cannot be confirmed
                if (!state.isWindowFlagSecureActive) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("flag_secure_blocked_card"),
                    ) {
                        Column(
                            modifier = Modifier.padding(20.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(
                                    imageVector = Icons.Filled.Warning,
                                    contentDescription = stringResource(R.string.cd_security_warning),
                                )
                                Spacer(modifier = Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.flag_secure_blocked_title),
                                    style = MaterialTheme.typography.titleMedium,
                                )
                            }
                            Text(
                                text = stringResource(R.string.flag_secure_blocked_body),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                    return@Column
                }

                // Waiting for teacher start banner (OpenAPI ExamStatus.NOT_STARTED)
                if (state.clock.examStatus == ExamStatus.NOT_STARTED) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.secondaryContainer,
                            contentColor = MaterialTheme.colorScheme.onSecondaryContainer,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.HourglassEmpty,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.exam_not_started_banner),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                // Server-ended banner (DECISIONS.md Q10: editing locked, auto-confirming submission)
                if (state.clock.examStatus == ExamStatus.ENDED) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer,
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        ),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = stringResource(R.string.exam_ended_by_server_banner),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                // Device Care Warnings
                if (state.deviceHealth.isLowBattery) {
                    DeviceWarningBanner(
                        icon = Icons.Filled.BatteryAlert,
                        contentDescription = stringResource(R.string.cd_battery_warning),
                        text = stringResource(R.string.low_battery_warning, state.deviceHealth.batteryPercent),
                    )
                }
                if (state.deviceHealth.isLowStorage) {
                    DeviceWarningBanner(
                        icon = Icons.Filled.Storage,
                        contentDescription = stringResource(R.string.cd_storage_warning),
                        text = stringResource(R.string.low_storage_warning, state.deviceHealth.availableStorageMb),
                    )
                }

                state.error?.let { err ->
                    ErrorBannerCard(error = err, onDismiss = onDismissError)
                }

                if (!exam.instructions.isNullOrBlank()) {
                    Card(
                        colors = CardDefaults.cardColors(
                            containerColor = MaterialTheme.colorScheme.surfaceVariant,
                        ),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.exam_instructions_title),
                                style = MaterialTheme.typography.labelLarge,
                            )
                            Text(
                                text = exam.instructions,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }
                }

                // Question Navigator Strip
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(vertical = 4.dp),
                ) {
                    itemsIndexed(exam.questions) { index, q ->
                        val answerEntry = state.answers[q.id]
                        val isAnswered = answerEntry?.payload?.isEmpty() == false
                        val isRejected = answerEntry?.terminalStatus == AnswerAckStatus.REJECTED ||
                            answerEntry?.terminalStatus == AnswerAckStatus.LATE_REJECTED
                        val isSelected = index == state.currentQuestionIndex
                        FilterChip(
                            selected = isSelected,
                            onClick = { onSelectQuestion(index) },
                            label = { Text("${index + 1}") },
                            leadingIcon = when {
                                isRejected -> {
                                    {
                                        Icon(
                                            imageVector = Icons.Filled.Warning,
                                            contentDescription = stringResource(R.string.save_state_rejected),
                                            tint = MaterialTheme.colorScheme.error,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                                isAnswered -> {
                                    {
                                        Icon(
                                            imageVector = Icons.Filled.Check,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                        )
                                    }
                                }
                                else -> null
                            },
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .testTag("question_chip_${index + 1}"),
                        )
                    }
                }

                // Question Card
                val currentSaved = state.answers[currentQuestion.id]
                QuestionCard(
                    question = currentQuestion,
                    questionIndex = state.currentQuestionIndex,
                    totalQuestions = exam.questions.size,
                    savedAnswer = currentSaved?.payload,
                    questionSaveState = currentSaved?.saveState,
                    terminalStatus = currentSaved?.terminalStatus,
                    loadedAssets = state.loadedAssets,
                    enabled = state.clock.examStatus == ExamStatus.ACTIVE,
                    onDiscreteAnswer = { payload -> onDiscreteAnswer(currentQuestion.id, payload) },
                    onShortAnswerChanged = { text -> onShortAnswerChanged(currentQuestion.id, text) },
                    onClearAnswer = { onClearAnswer(currentQuestion.id) },
                )

                // Quick review link on any question
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    FilledTonalButton(
                        onClick = onOpenReview,
                        enabled = state.clock.examStatus != ExamStatus.NOT_STARTED,
                        modifier = Modifier.testTag("quick_review_button"),
                    ) {
                        Text(stringResource(R.string.exam_review_submit))
                    }
                }
            }
        }
    }
}

@Composable
private fun ExamClockHeader(
    remainingMs: Long,
    examStatus: ExamStatus,
    extensionMinutes: Int,
    isPracticeMode: Boolean,
    isFlagSecureActive: Boolean,
) {
    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = when (examStatus) {
                            ExamStatus.PAUSED -> Icons.Filled.PauseCircle
                            ExamStatus.NOT_STARTED -> Icons.Filled.HourglassEmpty
                            else -> Icons.Filled.Schedule
                        },
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Column {
                        Text(
                            text = stringResource(R.string.exam_time_remaining),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Text(
                            text = formatCountdown(remainingMs),
                            style = MaterialTheme.typography.headlineMedium.copy(
                                fontFamily = JetBrainsMonoFamily,
                                fontWeight = FontWeight.Bold,
                            ),
                            modifier = Modifier.testTag("exam_countdown_text"),
                        )
                    }
                }

                Column(
                    horizontalAlignment = Alignment.End,
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val statusLabel = when (examStatus) {
                        ExamStatus.NOT_STARTED -> stringResource(R.string.exam_status_not_started)
                        ExamStatus.ACTIVE -> if (extensionMinutes > 0) {
                            stringResource(R.string.exam_status_extended, extensionMinutes)
                        } else {
                            stringResource(R.string.exam_status_active)
                        }
                        ExamStatus.PAUSED -> stringResource(R.string.exam_status_paused)
                        ExamStatus.ENDED -> stringResource(R.string.exam_status_ended)
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        )
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        if (isPracticeMode) {
                            Surface(
                                color = MaterialTheme.colorScheme.tertiaryContainer,
                                shape = MaterialTheme.shapes.small,
                                modifier = Modifier.padding(end = 6.dp),
                            ) {
                                Text(
                                    text = stringResource(R.string.exam_practice_badge),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onTertiaryContainer,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                                )
                            }
                        }
                        if (isFlagSecureActive) {
                            Icon(
                                imageVector = Icons.Filled.Shield,
                                contentDescription = stringResource(R.string.cd_security_active),
                                tint = MaterialTheme.colorScheme.secondary,
                                modifier = Modifier.size(16.dp),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun DeviceWarningBanner(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    contentDescription: String,
    text: String,
) {
    Surface(
        color = MaterialTheme.colorScheme.tertiaryContainer,
        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(imageVector = icon, contentDescription = contentDescription, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text(text = text, style = MaterialTheme.typography.bodySmall)
        }
    }
}

@Composable
private fun QuestionCard(
    question: Question,
    questionIndex: Int,
    totalQuestions: Int,
    savedAnswer: AnswerPayload?,
    questionSaveState: SaveState?,
    terminalStatus: AnswerAckStatus?,
    loadedAssets: Map<String, ByteArray>,
    enabled: Boolean,
    onDiscreteAnswer: (AnswerPayload) -> Unit,
    onShortAnswerChanged: (String) -> Unit,
    onClearAnswer: () -> Unit,
) {
    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = stringResource(R.string.exam_question_progress, questionIndex + 1, totalQuestions),
                        style = MaterialTheme.typography.labelLarge,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    val typeRes = when (question.type) {
                        QuestionType.SINGLE_CHOICE -> R.string.exam_type_single
                        QuestionType.MULTIPLE_SELECT -> R.string.exam_type_multi
                        QuestionType.TRUE_FALSE -> R.string.exam_type_tf
                        QuestionType.SHORT_ANSWER -> R.string.exam_type_short
                    }
                    val typeLabel = stringResource(typeRes)
                    val subtitleText = question.points?.let { pts ->
                        val formatted = if (pts % 1.0 == 0.0) pts.toLong().toString() else pts.toString()
                        "$typeLabel · ${stringResource(R.string.exam_question_points, formatted)}"
                    } ?: typeLabel
                    Text(
                        text = subtitleText,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                questionSaveState?.let { SaveStateBadge(saveState = it) }
            }

            if (terminalStatus == AnswerAckStatus.LATE_REJECTED || terminalStatus == AnswerAckStatus.REJECTED) {
                val rejectionMessageRes = if (terminalStatus == AnswerAckStatus.LATE_REJECTED) {
                    R.string.answer_late_rejected_message
                } else {
                    R.string.answer_rejected_message
                }
                Surface(
                    color = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("question_rejected_notice_${question.id}"),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Warning,
                            contentDescription = stringResource(R.string.save_state_rejected),
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(rejectionMessageRes),
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                }
            }

            HorizontalDivider()

            Text(
                text = question.prompt,
                style = MaterialTheme.typography.titleMedium,
            )

            question.assetIds.forEachIndexed { idx, assetId ->
                loadedAssets[assetId]?.let { bytes ->
                    ExamAssetImage(
                        bytes = bytes,
                        contentDescription = "${question.prompt} (${idx + 1})",
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 220.dp),
                    )
                }
            }

            when (question.type) {
                QuestionType.SINGLE_CHOICE -> {
                    val selectedId = savedAnswer?.selectedOptionId
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        question.options.forEach { option ->
                            val isSelected = selectedId == option.id
                            OptionRowCard(
                                selected = isSelected,
                                enabled = enabled,
                                onClick = {
                                    onDiscreteAnswer(AnswerPayload(selectedOptionId = option.id))
                                },
                                role = Role.RadioButton,
                                tag = "option_${question.id}_${option.id}",
                            ) {
                                RadioButton(
                                    selected = isSelected,
                                    onClick = null,
                                    enabled = enabled,
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(text = option.label, style = MaterialTheme.typography.bodyLarge)
                                    option.assetId?.let { optAssetId ->
                                        loadedAssets[optAssetId]?.let { bytes ->
                                            ExamAssetImage(
                                                bytes = bytes,
                                                contentDescription = option.label,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(max = 140.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                QuestionType.MULTIPLE_SELECT -> {
                    val selectedSet = savedAnswer?.selectedOptionIds?.toSet().orEmpty()
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        question.options.forEach { option ->
                            val checked = option.id in selectedSet
                            OptionRowCard(
                                selected = checked,
                                enabled = enabled,
                                onClick = {
                                    val updated = if (checked) {
                                        selectedSet - option.id
                                    } else {
                                        selectedSet + option.id
                                    }
                                    onDiscreteAnswer(AnswerPayload(selectedOptionIds = updated.sorted()))
                                },
                                role = Role.Checkbox,
                                tag = "option_${question.id}_${option.id}",
                            ) {
                                Checkbox(
                                    checked = checked,
                                    onCheckedChange = null,
                                    enabled = enabled,
                                )
                                Spacer(modifier = Modifier.width(12.dp))
                                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                    Text(text = option.label, style = MaterialTheme.typography.bodyLarge)
                                    option.assetId?.let { optAssetId ->
                                        loadedAssets[optAssetId]?.let { bytes ->
                                            ExamAssetImage(
                                                bytes = bytes,
                                                contentDescription = option.label,
                                                modifier = Modifier
                                                    .fillMaxWidth()
                                                    .heightIn(max = 140.dp),
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }

                QuestionType.TRUE_FALSE -> {
                    val currentBool = savedAnswer?.booleanAnswer
                    val trueLabel = question.options.firstOrNull {
                        it.id.equals("true", ignoreCase = true) || it.id.equals("t", ignoreCase = true)
                    }?.label ?: question.options.getOrNull(0)?.label ?: stringResource(R.string.exam_true)
                    val falseLabel = question.options.firstOrNull {
                        it.id.equals("false", ignoreCase = true) || it.id.equals("f", ignoreCase = true)
                    }?.label ?: question.options.getOrNull(1)?.label ?: stringResource(R.string.exam_false)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        listOf(true to trueLabel, false to falseLabel)
                            .forEach { (value, label) ->
                                val selected = currentBool == value
                                Surface(
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.primaryContainer
                                    } else {
                                        MaterialTheme.colorScheme.surface
                                    },
                                    border = BorderStroke(
                                        width = if (selected) 2.dp else 1.dp,
                                        color = if (selected) {
                                            MaterialTheme.colorScheme.primary
                                        } else {
                                            MaterialTheme.colorScheme.outline
                                        },
                                    ),
                                    shape = MaterialTheme.shapes.medium,
                                    modifier = Modifier
                                        .weight(1f)
                                        .minimumInteractiveComponentSize()
                                        .clickable(enabled = enabled, role = Role.RadioButton) {
                                            onDiscreteAnswer(AnswerPayload(booleanAnswer = value))
                                        }
                                        .testTag("tf_${question.id}_$value"),
                                ) {
                                    Row(
                                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        RadioButton(selected = selected, onClick = null, enabled = enabled)
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(
                                            text = label,
                                            style = MaterialTheme.typography.titleMedium,
                                        )
                                    }
                                }
                            }
                    }
                }

                QuestionType.SHORT_ANSWER -> {
                    var localText by remember(question.id, savedAnswer?.textAnswer) {
                        mutableStateOf(savedAnswer?.textAnswer.orEmpty())
                    }
                    OutlinedTextField(
                        value = localText,
                        onValueChange = { updated ->
                            val clamped = if (updated.length > AnswerPayload.MAX_SHORT_ANSWER_CHARS) {
                                updated.take(AnswerPayload.MAX_SHORT_ANSWER_CHARS)
                            } else {
                                updated
                            }
                            localText = clamped
                            onShortAnswerChanged(clamped)
                        },
                        enabled = enabled,
                        placeholder = { Text(stringResource(R.string.exam_short_answer_hint)) },
                        supportingText = {
                            Text(
                                text = stringResource(
                                    R.string.exam_short_answer_counter,
                                    localText.length,
                                    AnswerPayload.MAX_SHORT_ANSWER_CHARS,
                                )
                            )
                        },
                        minLines = 4,
                        maxLines = 8,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("short_answer_${question.id}"),
                    )
                }
            }

            if (savedAnswer != null && !savedAnswer.isEmpty()) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.End,
                ) {
                    TextButton(
                        onClick = onClearAnswer,
                        enabled = enabled,
                        modifier = Modifier.testTag("clear_answer_${question.id}"),
                    ) {
                        Text(stringResource(R.string.exam_clear_answer))
                    }
                }
            }
        }
    }
}

@Composable
private fun ExamAssetImage(
    bytes: ByteArray,
    contentDescription: String,
    modifier: Modifier = Modifier,
) {
    val bitmap = remember(bytes) {
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
    }
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = contentDescription,
            contentScale = ContentScale.Fit,
            modifier = modifier.clip(MaterialTheme.shapes.small),
        )
    }
}

@Composable
private fun OptionRowCard(
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
    role: Role,
    tag: String,
    content: @Composable () -> Unit,
) {
    Surface(
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
        } else {
            MaterialTheme.colorScheme.surface
        },
        border = BorderStroke(
            width = if (selected) 2.dp else 1.dp,
            color = if (selected) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(enabled = enabled, role = role, onClick = onClick)
            .testTag(tag),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            content()
        }
    }
}

fun formatCountdown(remainingMs: Long): String {
    val totalSeconds = (remainingMs / 1000L).coerceAtLeast(0L)
    val hours = totalSeconds / 3600L
    val minutes = (totalSeconds % 3600L) / 60L
    val seconds = totalSeconds % 60L
    return if (hours > 0) {
        String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
    } else {
        String.format(Locale.US, "%02d:%02d", minutes, seconds)
    }
}

@Preview(showBackground = true)
@Composable
private fun ExamScreenPreview() {
    ExamMakerTheme {
        ExamScreen(
            state = ExamUiState(
                studentName = "Sara Ahmed",
                studentId = "S1001",
                isWindowFlagSecureActive = true,
                exam = ExamPackage(
                    examId = "exam_1",
                    sessionId = "sess_1",
                    title = "Biology 101 Midterm Exam",
                    isPracticeMode = false,
                    questions = listOf(
                        Question(
                            id = "q_1",
                            prompt = "Which organelle produces ATP?",
                            type = QuestionType.SINGLE_CHOICE,
                            options = listOf(
                                QuestionOption("a", "Golgi apparatus"),
                                QuestionOption("b", "Mitochondrion"),
                            ),
                        )
                    ),
                    serverTimeMs = 1000L,
                    deadlineEpochMs = 2_700_000L,
                    extensionMinutes = 0,
                    examStatus = ExamStatus.ACTIVE,
                ),
            ),
            onOpenSimulator = {},
            onSelectQuestion = {},
            onDiscreteAnswer = { _, _ -> },
            onShortAnswerChanged = { _, _ -> },
            onClearAnswer = {},
            onOpenReview = {},
            onDismissReview = {},
            onSubmitExam = {},
            onOpenSyncDetails = {},
            onDismissSyncDetails = {},
            onRetrySync = {},
            onDismissPendingDialog = {},
            onAcknowledgeNotice = {},
            onDismissNotice = {},
            onDismissError = {},
        )
    }
}
