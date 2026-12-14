package com.example.ui.screens

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.Flag
import androidx.compose.material.icons.filled.RadioButtonUnchecked
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.model.AnswerAckStatus
import com.example.core.model.AnswerPayload
import com.example.core.model.ExamPackage
import com.example.core.model.ExamStatus
import com.example.core.model.LocalAnswerState
import com.example.core.model.Question
import com.example.core.model.QuestionOption
import com.example.core.model.QuestionType
import com.example.core.model.ReviewQuestionStatus
import com.example.core.model.SaveState
import com.example.ui.ExamUiState
import com.example.ui.components.ErrorBannerCard
import com.example.ui.components.SaveStateBadge
import com.example.ui.components.SecureAlertDialog
import com.example.ui.theme.ExamMakerTheme
import com.example.ui.theme.LocalExamSemanticColors

data class ReviewQuestionSummary(
    val notAnsweredCount: Int,
    val flaggedCount: Int,
    val answeredCount: Int,
    val notCountedCount: Int,
)

fun computeReviewStatusForQuestion(
    answerState: LocalAnswerState?,
): ReviewQuestionStatus {
    val isTerminallyRejected = answerState?.terminalStatus == AnswerAckStatus.REJECTED ||
        answerState?.terminalStatus == AnswerAckStatus.LATE_REJECTED ||
        answerState?.saveState == SaveState.REJECTED
    if (isTerminallyRejected) {
        return ReviewQuestionStatus.NOT_COUNTED
    }
    val payload = answerState?.payload
    return if (payload != null && !payload.isEmpty()) {
        ReviewQuestionStatus.ANSWERED
    } else {
        ReviewQuestionStatus.NOT_ANSWERED
    }
}

fun summarizeReviewQuestions(
    questions: List<Question>,
    answers: Map<String, LocalAnswerState>,
    flaggedQuestionIds: Set<String>,
): ReviewQuestionSummary {
    var answered = 0
    var notAnswered = 0
    var notCounted = 0
    for (q in questions) {
        when (computeReviewStatusForQuestion(answers[q.id])) {
            ReviewQuestionStatus.ANSWERED -> answered += 1
            ReviewQuestionStatus.NOT_ANSWERED -> notAnswered += 1
            ReviewQuestionStatus.NOT_COUNTED -> notCounted += 1
        }
    }
    val validFlagged = questions.count { it.id in flaggedQuestionIds }
    return ReviewQuestionSummary(
        notAnsweredCount = notAnswered,
        flaggedCount = validFlagged,
        answeredCount = answered,
        notCountedCount = notCounted,
    )
}

fun formatSubmitConfirmationMessage(
    resources: android.content.res.Resources,
    notAnsweredCount: Int,
    flaggedCount: Int,
): String {
    val notAnsweredPhrase = if (notAnsweredCount > 0) {
        resources.getQuantityString(R.plurals.review_not_answered_phrase, notAnsweredCount, notAnsweredCount)
    } else {
        null
    }
    val flaggedPhrase = if (flaggedCount > 0) {
        resources.getQuantityString(R.plurals.review_flagged_phrase, flaggedCount, flaggedCount)
    } else {
        null
    }
    return when {
        notAnsweredPhrase != null && flaggedPhrase != null ->
            resources.getString(R.string.review_submit_confirm_both, notAnsweredPhrase, flaggedPhrase)
        notAnsweredPhrase != null ->
            resources.getString(R.string.review_submit_confirm_single, notAnsweredPhrase)
        flaggedPhrase != null ->
            resources.getString(R.string.review_submit_confirm_single, flaggedPhrase)
        else ->
            resources.getString(R.string.review_submit_confirm_all_ready)
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReviewAnswersScreen(
    state: ExamUiState,
    onBackToExam: () -> Unit,
    onJumpToQuestion: (Int) -> Unit,
    onRequestSubmitConfirm: () -> Unit,
    onDismissSubmitConfirm: () -> Unit,
    onConfirmSubmitExam: () -> Unit,
    onDismissPendingDialog: () -> Unit,
    onDismissError: () -> Unit = {},
    onRescanQr: (() -> Unit)? = null,
) {
    val exam = state.exam ?: return
    val resources = LocalContext.current.resources
    val summary = summarizeReviewQuestions(
        questions = exam.questions,
        answers = state.answers,
        flaggedQuestionIds = state.flaggedQuestionIds,
    )

    BackHandler {
        onBackToExam()
    }

    if (state.showSubmitConfirmDialog) {
        val confirmBody = formatSubmitConfirmationMessage(
            resources = resources,
            notAnsweredCount = summary.notAnsweredCount,
            flaggedCount = summary.flaggedCount,
        )
        SecureAlertDialog(
            onDismissRequest = onDismissSubmitConfirm,
            title = { Text(stringResource(R.string.review_submit_confirm_dialog_title)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = confirmBody,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.testTag("submit_confirm_counts_text"),
                    )
                    if (state.syncStatus.pendingEventCount > 0) {
                        Text(
                            text = stringResource(
                                R.string.review_unsynced_note,
                                state.syncStatus.pendingEventCount,
                            ),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.testTag("submit_confirm_unsynced_text"),
                        )
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onConfirmSubmitExam,
                    modifier = Modifier.testTag("confirm_submit_exam_button"),
                ) {
                    Text(stringResource(R.string.review_confirm_submit))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = onDismissSubmitConfirm,
                    modifier = Modifier.testTag("cancel_submit_exam_button"),
                ) {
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
                    if (state.submissionPendingSupportCode == "ERR-TLS-02" && onRescanQr != null) {
                        OutlinedButton(
                            onClick = {
                                onDismissPendingDialog()
                                onRescanQr()
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("pending_rescan_qr_button"),
                        ) {
                            Text(stringResource(R.string.action_rescan_qr))
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = onConfirmSubmitExam,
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
                navigationIcon = {
                    IconButton(
                        onClick = onBackToExam,
                        modifier = Modifier.testTag("review_back_button"),
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                            contentDescription = stringResource(R.string.cd_back),
                        )
                    }
                },
                title = {
                    Column {
                        Text(
                            text = stringResource(R.string.review_answers_title),
                            style = MaterialTheme.typography.titleMedium,
                        )
                        Text(
                            text = exam.title,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                },
                actions = {
                    SaveStateBadge(
                        saveState = state.syncStatus.overallSaveState,
                        modifier = Modifier.testTag("review_save_state_badge"),
                    )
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
                        onClick = onBackToExam,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("review_return_to_exam_button"),
                    ) {
                        Text(stringResource(R.string.review_go_back))
                    }
                    Spacer(modifier = Modifier.weight(1f))
                    Button(
                        onClick = onRequestSubmitConfirm,
                        enabled = state.isWindowFlagSecureActive &&
                            state.clock.examStatus != ExamStatus.NOT_STARTED &&
                            state.syncStatus.overallSaveState != SaveState.SUBMITTING,
                        modifier = Modifier
                            .height(48.dp)
                            .testTag("open_submit_confirm_button"),
                    ) {
                        Text(stringResource(R.string.review_confirm_submit))
                    }
                }
            }
        },
    ) { innerPadding ->
        if (!state.isWindowFlagSecureActive) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(innerPadding)
                    .padding(16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.errorContainer,
                        contentColor = MaterialTheme.colorScheme.onErrorContainer,
                    ),
                    modifier = Modifier.widthIn(max = 640.dp),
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
            }
            return@Scaffold
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            LazyColumn(
                modifier = Modifier.widthIn(max = 640.dp),
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                state.error?.let { err ->
                    item {
                        ErrorBannerCard(
                            error = err,
                            onDismiss = onDismissError,
                            onRescanQr = onRescanQr,
                        )
                    }
                }
                item {
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(14.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Text(
                                text = stringResource(
                                    R.string.review_summary_counts,
                                    summary.answeredCount,
                                    summary.notAnsweredCount,
                                    summary.flaggedCount,
                                ),
                                style = MaterialTheme.typography.titleSmall,
                                modifier = Modifier.testTag("review_summary_text"),
                            )
                            if (state.syncStatus.pendingEventCount > 0) {
                                Text(
                                    text = stringResource(
                                        R.string.review_unsynced_note,
                                        state.syncStatus.pendingEventCount,
                                    ),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                    }
                }

                itemsIndexed(exam.questions, key = { _, q -> q.id }) { index, question ->
                    val answerState = state.answers[question.id]
                    val reviewStatus = computeReviewStatusForQuestion(answerState)
                    val isFlagged = question.id in state.flaggedQuestionIds
                    ReviewQuestionRow(
                        questionNumber = index + 1,
                        question = question,
                        reviewStatus = reviewStatus,
                        isFlagged = isFlagged,
                        onClick = { onJumpToQuestion(index) },
                    )
                }
            }
        }
    }
}

@Composable
private fun ReviewQuestionRow(
    questionNumber: Int,
    question: Question,
    reviewStatus: ReviewQuestionStatus,
    isFlagged: Boolean,
    onClick: () -> Unit,
) {
    val semantic = LocalExamSemanticColors.current
    val statusLabel = when (reviewStatus) {
        ReviewQuestionStatus.ANSWERED -> stringResource(R.string.review_status_answered)
        ReviewQuestionStatus.NOT_ANSWERED -> stringResource(R.string.review_status_not_answered)
        ReviewQuestionStatus.NOT_COUNTED -> stringResource(R.string.review_status_not_counted)
    }
    val rowAccessibilityText = if (isFlagged) {
        stringResource(R.string.review_question_row_cd_flagged, questionNumber, statusLabel)
    } else {
        stringResource(R.string.review_question_row_cd_plain, questionNumber, statusLabel)
    }

    val (badgeFg, badgeBg, statusIcon) = when (reviewStatus) {
        ReviewQuestionStatus.ANSWERED -> Triple(
            semantic.savedServerFg,
            semantic.savedServerBg,
            Icons.Filled.CheckCircle,
        )
        ReviewQuestionStatus.NOT_ANSWERED -> Triple(
            MaterialTheme.colorScheme.onSurfaceVariant,
            MaterialTheme.colorScheme.surfaceVariant,
            Icons.Filled.RadioButtonUnchecked,
        )
        ReviewQuestionStatus.NOT_COUNTED -> Triple(
            semantic.dangerFg,
            semantic.dangerBg,
            Icons.Filled.ErrorOutline,
        )
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.medium,
        border = BorderStroke(
            width = if (reviewStatus == ReviewQuestionStatus.NOT_COUNTED) 1.5.dp else 1.dp,
            color = if (reviewStatus == ReviewQuestionStatus.NOT_COUNTED) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.5f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
        ),
        modifier = Modifier
            .fillMaxWidth()
            .minimumInteractiveComponentSize()
            .clickable(role = Role.Button, onClick = onClick)
            .semantics(mergeDescendants = true) {
                contentDescription = rowAccessibilityText
            }
            .testTag("review_question_row_$questionNumber"),
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    text = stringResource(R.string.review_question_item_title, questionNumber),
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                )
                Text(
                    text = question.prompt,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (isFlagged) {
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.testTag("review_flagged_badge_$questionNumber"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Flag,
                                contentDescription = null,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text(
                                text = stringResource(R.string.review_flagged_badge),
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }

                Surface(
                    color = badgeBg,
                    contentColor = badgeFg,
                    shape = MaterialTheme.shapes.small,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = statusIcon,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                        )
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = statusLabel,
                            style = MaterialTheme.typography.labelSmall,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }
            }
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun ReviewAnswersScreenPreview() {
    ExamMakerTheme {
        ReviewAnswersScreen(
            state = ExamUiState(
                isWindowFlagSecureActive = true,
                flaggedQuestionIds = setOf("q_2"),
                answers = mapOf(
                    "q_1" to LocalAnswerState(AnswerPayload(selectedOptionId = "b"), SaveState.SAVED_ON_SERVER),
                    "q_3" to LocalAnswerState(
                        AnswerPayload(booleanAnswer = true),
                        SaveState.REJECTED,
                        terminalStatus = AnswerAckStatus.LATE_REJECTED,
                    ),
                ),
                exam = ExamPackage(
                    examId = "exam_1",
                    sessionId = "sess_1",
                    title = "Biology 101 Midterm",
                    isPracticeMode = false,
                    questions = listOf(
                        Question("q_1", "Powerhouse of cell?", QuestionType.SINGLE_CHOICE, listOf(QuestionOption("b", "Mitochondrion"))),
                        Question("q_2", "Factors affecting enzymes?", QuestionType.MULTIPLE_SELECT),
                        Question("q_3", "DNA replicates semi-conservatively.", QuestionType.TRUE_FALSE),
                    ),
                    serverTimeMs = 1000L,
                    deadlineEpochMs = 2_000_000L,
                    extensionMinutes = 0,
                    examStatus = ExamStatus.ACTIVE,
                ),
            ),
            onBackToExam = {},
            onJumpToQuestion = {},
            onRequestSubmitConfirm = {},
            onDismissSubmitConfirm = {},
            onConfirmSubmitExam = {},
            onDismissPendingDialog = {},
        )
    }
}
