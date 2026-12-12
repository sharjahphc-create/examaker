package com.example.ui.screens

import android.content.Context
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteSweep
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.model.ReceiptVerificationStatus
import com.example.core.model.SaveState
import com.example.core.model.SubmissionReceipt
import com.example.ui.components.SaveStateBadge
import com.example.ui.theme.ExamMakerTheme
import com.example.ui.theme.JetBrainsMonoFamily
import com.example.ui.theme.LocalExamSemanticColors
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ReceiptScreen(
    receipt: SubmissionReceipt,
    onMarkReceiptSaved: (String) -> Unit,
    onDone: () -> Unit,
) {
    val context = LocalContext.current
    val semantic = LocalExamSemanticColors.current
    var savedCopyNotice by remember { mutableStateOf(false) }

    val saveFileLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain"),
    ) { uri: Uri? ->
        if (uri != null) {
            writeReceiptToUri(context, uri, receipt)
            onMarkReceiptSaved(receipt.receiptId)
            savedCopyNotice = true
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = { Text(stringResource(R.string.receipt_title)) },
                actions = {
                    SaveStateBadge(saveState = SaveState.SUBMITTED)
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(
                modifier = Modifier.widthIn(max = 560.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                Surface(
                    color = semantic.savedServerBg,
                    contentColor = semantic.savedServerFg,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(28.dp),
                        )
                        Spacer(modifier = Modifier.width(12.dp))
                        Column {
                            Text(
                                text = stringResource(R.string.receipt_title),
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = stringResource(R.string.receipt_subtitle),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                    }
                }

                // DECISIONS.md Q11 & §6.4: Label simulator receipts honestly as unverified
                val (badgeLabel, isWarningBadge) = when (receipt.verificationStatus) {
                    ReceiptVerificationStatus.UNVERIFIED_SIMULATOR ->
                        stringResource(R.string.receipt_unverified_simulator) to true
                    ReceiptVerificationStatus.VERIFIED_ED25519 ->
                        stringResource(R.string.receipt_verified_ed25519) to false
                    ReceiptVerificationStatus.VERIFICATION_FAILED ->
                        stringResource(R.string.receipt_verification_failed) to true
                }
                Surface(
                    color = if (isWarningBadge) semantic.syncingBg else semantic.savedServerBg,
                    contentColor = if (isWarningBadge) semantic.syncingFg else semantic.savedServerFg,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("receipt_verification_status_badge"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = if (isWarningBadge) Icons.Filled.Warning else Icons.Filled.CheckCircle,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = badgeLabel,
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                }

                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ReceiptRow(
                            label = stringResource(R.string.receipt_id_label),
                            value = receipt.receiptId,
                            mono = true,
                        )
                        ReceiptRow(
                            label = stringResource(R.string.receipt_submission_id_label),
                            value = receipt.submissionId,
                            mono = true,
                        )
                        ReceiptRow(
                            label = stringResource(R.string.receipt_verification_label),
                            value = receipt.verificationShortCode,
                            mono = true,
                        )
                        HorizontalDivider()
                        ReceiptRow(
                            label = stringResource(R.string.receipt_student_label),
                            value = "${receipt.studentName} (${receipt.studentId})",
                        )
                        ReceiptRow(
                            label = stringResource(R.string.receipt_exam_label),
                            value = receipt.examTitle,
                        )
                        ReceiptRow(
                            label = stringResource(R.string.receipt_answered_label),
                            value = "${receipt.answeredCount} / ${receipt.totalQuestions}",
                        )
                        ReceiptRow(
                            label = stringResource(R.string.receipt_time_label),
                            value = DateFormat.getDateTimeInstance().format(Date(receipt.submittedAtServerMs)),
                        )
                        HorizontalDivider()
                        ReceiptRow(
                            label = stringResource(R.string.receipt_hash_label),
                            value = receipt.answersSha256Hex,
                            mono = true,
                        )
                        ReceiptRow(
                            label = stringResource(R.string.receipt_signature_label),
                            value = receipt.signature,
                            mono = true,
                        )
                    }
                }

                Surface(
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            imageVector = Icons.Filled.DeleteSweep,
                            contentDescription = null,
                            modifier = Modifier.size(18.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(
                            text = stringResource(R.string.receipt_cleanup_notice),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                if (savedCopyNotice) {
                    Text(
                        text = stringResource(R.string.receipt_saved_confirmation),
                        style = MaterialTheme.typography.labelLarge,
                        color = semantic.savedServerFg,
                    )
                }

                OutlinedButton(
                    onClick = { saveFileLauncher.launch("exammaker-receipt-${receipt.receiptId}.txt") },
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .testTag("save_receipt_button"),
                ) {
                    Icon(Icons.Filled.Download, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(stringResource(R.string.receipt_save_file))
                }

                Button(
                    onClick = onDone,
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(52.dp)
                        .testTag("receipt_done_button"),
                ) {
                    Text(stringResource(R.string.receipt_done_button))
                }
            }
        }
    }
}

@Composable
private fun ReceiptRow(
    label: String,
    value: String,
    mono: Boolean = false,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Text(
            text = value,
            style = if (mono) {
                MaterialTheme.typography.bodyMedium.copy(
                    fontFamily = JetBrainsMonoFamily,
                    fontWeight = FontWeight.Medium,
                )
            } else {
                MaterialTheme.typography.bodyLarge
            },
        )
    }
}

private fun writeReceiptToUri(context: Context, uri: Uri, receipt: SubmissionReceipt) {
    val content = buildString {
        appendLine("ExamMaker Submission Receipt")
        appendLine("Verification Status: ${receipt.verificationStatus.name}")
        appendLine("Receipt ID: ${receipt.receiptId}")
        appendLine("Submission ID: ${receipt.submissionId}")
        appendLine("Verification Code: ${receipt.verificationShortCode}")
        appendLine("Student: ${receipt.studentName} (${receipt.studentId})")
        appendLine("Exam: ${receipt.examTitle} (${receipt.examId})")
        appendLine("Answered: ${receipt.answeredCount}/${receipt.totalQuestions}")
        appendLine("Server Timestamp (ms): ${receipt.submittedAtServerMs}")
        appendLine("Answers SHA-256: ${receipt.answersSha256Hex}")
        appendLine("Signature: ${receipt.signature}")
    }
    runCatching {
        context.contentResolver.openOutputStream(uri)?.use { out ->
            out.write(content.toByteArray(Charsets.UTF_8))
        }
    }
}

@Preview(showBackground = true)
@Composable
private fun ReceiptScreenPreview() {
    ExamMakerTheme {
        ReceiptScreen(
            receipt = SubmissionReceipt(
                receiptId = "RCPT-A1B2C3D4",
                submissionId = "SUB-11223344",
                examId = "exam_bio_101",
                sessionId = "sess_S1001",
                studentId = "S1001",
                studentName = "Sara Ahmed",
                examTitle = "Biology 101 Midterm Exam",
                submittedAtServerMs = 1_765_500_000_000L,
                answeredCount = 4,
                totalQuestions = 4,
                answersSha256Hex = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
                signature = "SIM-UNVERIFIED-9A8B7C6D5E4F3A2B",
                verificationShortCode = "K7M2-QX4P",
                verificationStatus = ReceiptVerificationStatus.UNVERIFIED_SIMULATOR,
            ),
            onMarkReceiptSaved = {},
            onDone = {},
        )
    }
}
