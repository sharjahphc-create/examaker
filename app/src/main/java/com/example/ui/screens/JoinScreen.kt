package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.ReceiptLong
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CenterAlignedTopAppBar
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.core.model.SavedReceiptRecord
import com.example.core.model.SubmissionReceipt
import com.example.core.network.FakeExamServer
import com.example.ui.ExamUiState
import com.example.ui.components.ErrorBannerCard
import com.example.ui.components.NoticeDialog
import com.example.ui.components.QrScannerDialog
import com.example.ui.theme.ExamMakerTheme
import com.example.ui.theme.JetBrainsMonoFamily
import java.text.DateFormat
import java.util.Date

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinScreen(
    state: ExamUiState,
    onToggleSimulatorMode: (Boolean) -> Unit,
    onOpenSimulator: () -> Unit,
    onOpenNotice: () -> Unit,
    onAcknowledgeNotice: () -> Unit,
    onDismissNotice: () -> Unit,
    onManualFieldsChanged: (String, String, String) -> Unit,
    onConnectManual: () -> Unit,
    onQrScanned: (String) -> Unit,
    onVerificationConfirmed: (Boolean) -> Unit,
    onOpenMyReceipts: () -> Unit,
    onDismissMyReceipts: () -> Unit,
    onOpenSavedReceipt: (SavedReceiptRecord) -> Unit,
    onDeleteSavedReceipt: (String) -> Unit,
    onDismissError: () -> Unit,
) {
    var showQrScanner by rememberSaveable { mutableStateOf(false) }
    var showManualForm by rememberSaveable { mutableStateOf(true) }

    if (showQrScanner) {
        QrScannerDialog(
            showDemoButton = state.useSimulator,
            onQrDetected = { raw ->
                showQrScanner = false
                onQrScanned(raw)
            },
            onDismiss = { showQrScanner = false },
        )
    }

    if (state.showNoticeDialog) {
        NoticeDialog(
            onAcknowledge = onAcknowledgeNotice,
            onDismiss = onDismissNotice,
            secureWindow = state.requiresScreenProtection,
        )
    }

    if (state.showMyReceiptsDialog) {
        MyReceiptsDialog(
            receipts = state.savedReceipts,
            onOpenReceipt = onOpenSavedReceipt,
            onDeleteReceipt = onDeleteSavedReceipt,
            onDismiss = onDismissMyReceipts,
        )
    }

    if (state.pendingVerificationCode != null) {
        AlertDialog(
            onDismissRequest = { onVerificationConfirmed(false) },
            title = {
                Text(
                    text = stringResource(R.string.join_verification_title),
                    style = MaterialTheme.typography.titleLarge,
                )
            },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        text = stringResource(R.string.join_verification_body),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    Surface(
                        color = MaterialTheme.colorScheme.primaryContainer,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            text = state.pendingVerificationCode,
                            style = MaterialTheme.typography.headlineMedium.copy(
                                fontFamily = JetBrainsMonoFamily,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = MaterialTheme.colorScheme.onPrimaryContainer,
                            modifier = Modifier.padding(16.dp),
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.tertiaryContainer,
                        contentColor = MaterialTheme.colorScheme.onTertiaryContainer,
                        shape = MaterialTheme.shapes.small,
                    ) {
                        Row(
                            modifier = Modifier.padding(10.dp),
                            verticalAlignment = Alignment.Top,
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Warning,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(R.string.join_verification_weaker_warning),
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                    }
                }
            },
            confirmButton = {
                Button(
                    onClick = { onVerificationConfirmed(true) },
                    modifier = Modifier.testTag("verify_code_match_button"),
                ) {
                    Text(stringResource(R.string.join_verification_confirm))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { onVerificationConfirmed(false) },
                    modifier = Modifier.testTag("verify_code_mismatch_button"),
                ) {
                    Text(stringResource(R.string.join_verification_mismatch))
                }
            },
        )
    }

    Scaffold(
        topBar = {
            CenterAlignedTopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.app_name),
                        style = MaterialTheme.typography.titleLarge,
                    )
                },
                actions = {
                    IconButton(
                        onClick = onOpenNotice,
                        modifier = Modifier.testTag("notice_info_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Info,
                            contentDescription = stringResource(R.string.notice_view_button),
                        )
                    }
                    if (state.useSimulator) {
                        IconButton(
                            onClick = onOpenSimulator,
                            modifier = Modifier.testTag("simulator_settings_button"),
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
                Text(
                    text = stringResource(R.string.join_headline),
                    style = MaterialTheme.typography.headlineLarge,
                )
                Text(
                    text = stringResource(R.string.join_subtitle),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                state.error?.let { err ->
                    ErrorBannerCard(
                        error = err,
                        onDismiss = onDismissError,
                        onRescanQr = { showQrScanner = true },
                    )
                }

                // Live classroom server vs offline simulator selector
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    FilterChip(
                        selected = !state.useSimulator,
                        onClick = { onToggleSimulatorMode(false) },
                        label = { Text(stringResource(R.string.join_mode_live_server)) },
                        leadingIcon = if (!state.useSimulator) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("mode_live_server_chip"),
                    )
                    FilterChip(
                        selected = state.useSimulator,
                        onClick = { onToggleSimulatorMode(true) },
                        label = { Text(stringResource(R.string.join_mode_simulator)) },
                        leadingIcon = if (state.useSimulator) {
                            { Icon(Icons.Filled.Check, contentDescription = null, modifier = Modifier.size(16.dp)) }
                        } else {
                            null
                        },
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("mode_simulator_chip"),
                    )
                }

                // Primary QR Join Card
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.primaryContainer,
                    ),
                ) {
                    Column(
                        modifier = Modifier.padding(20.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Button(
                            onClick = { showQrScanner = true },
                            enabled = !state.isLoading,
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(52.dp)
                                .testTag("scan_qr_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Filled.QrCodeScanner,
                                contentDescription = null,
                                modifier = Modifier.size(20.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(stringResource(R.string.join_scan_qr_button))
                        }

                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Icon(
                                imageVector = Icons.Filled.Shield,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.onPrimaryContainer,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    if (state.useSimulator) {
                                        R.string.join_pinning_simulator_note
                                    } else {
                                        R.string.join_pinning_todo_note
                                    }
                                ),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }
                }

                // Typed Address Fallback
                Card(
                    colors = CardDefaults.cardColors(
                        containerColor = MaterialTheme.colorScheme.surface,
                    ),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        TextButton(
                            onClick = { showManualForm = !showManualForm },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(
                                text = stringResource(R.string.join_manual_toggle),
                                modifier = Modifier.weight(1f),
                            )
                            Icon(
                                imageVector = if (showManualForm) {
                                    Icons.Filled.ExpandLess
                                } else {
                                    Icons.Filled.ExpandMore
                                },
                                contentDescription = null,
                            )
                        }

                        AnimatedVisibility(visible = showManualForm) {
                            Column(
                                modifier = Modifier.padding(top = 8.dp),
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                OutlinedTextField(
                                    value = state.manualHost,
                                    onValueChange = { host ->
                                        onManualFieldsChanged(host, state.manualPort, state.manualJoinCode)
                                    },
                                    label = { Text(stringResource(R.string.join_host_label)) },
                                    singleLine = true,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("manual_host_input"),
                                )
                                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                    OutlinedTextField(
                                        value = state.manualPort,
                                        onValueChange = { port ->
                                            onManualFieldsChanged(state.manualHost, port, state.manualJoinCode)
                                        },
                                        label = { Text(stringResource(R.string.join_port_label)) },
                                        singleLine = true,
                                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                        modifier = Modifier
                                            .weight(0.4f)
                                            .testTag("manual_port_input"),
                                    )
                                    OutlinedTextField(
                                        value = state.manualJoinCode,
                                        onValueChange = { code ->
                                            onManualFieldsChanged(state.manualHost, state.manualPort, code)
                                        },
                                        label = { Text(stringResource(R.string.join_code_label)) },
                                        singleLine = true,
                                        modifier = Modifier
                                            .weight(0.6f)
                                            .testTag("manual_code_input"),
                                    )
                                }

                                OutlinedButton(
                                    onClick = onConnectManual,
                                    enabled = !state.isLoading,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .height(48.dp)
                                        .testTag("connect_manual_button"),
                                ) {
                                    if (state.isLoading) {
                                        CircularProgressIndicator(
                                            modifier = Modifier.size(18.dp),
                                            strokeWidth = 2.dp,
                                        )
                                        Spacer(modifier = Modifier.width(8.dp))
                                        Text(stringResource(R.string.join_connecting))
                                    } else {
                                        Text(stringResource(R.string.join_connect_button))
                                    }
                                }
                            }
                        }
                    }
                }

                if (state.savedReceipts.isNotEmpty()) {
                    OutlinedButton(
                        onClick = onOpenMyReceipts,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(48.dp)
                            .testTag("my_receipts_button"),
                    ) {
                        Icon(Icons.Filled.ReceiptLong, contentDescription = null)
                        Spacer(modifier = Modifier.width(8.dp))
                        Text(stringResource(R.string.my_receipts_button, state.savedReceipts.size))
                    }
                }

                TextButton(
                    onClick = onOpenNotice,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                ) {
                    Text(stringResource(R.string.notice_view_button))
                }

                Text(
                    text = stringResource(
                        R.string.client_version_label,
                        "1.0",
                        FakeExamServer.CLIENT_API_VERSION,
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.align(Alignment.CenterHorizontally),
                )
            }
        }
    }
}

@Composable
private fun MyReceiptsDialog(
    receipts: List<SavedReceiptRecord>,
    onOpenReceipt: (SavedReceiptRecord) -> Unit,
    onDeleteReceipt: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(stringResource(R.string.my_receipts_title)) },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Text(
                    text = stringResource(R.string.my_receipts_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                receipts.forEach { record ->
                    Surface(
                        shape = MaterialTheme.shapes.small,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onOpenReceipt(record) },
                    ) {
                        Row(
                            modifier = Modifier.padding(12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = record.receipt.examTitle,
                                    style = MaterialTheme.typography.titleSmall,
                                )
                                Text(
                                    text = record.receipt.receiptId,
                                    style = MaterialTheme.typography.bodySmall.copy(fontFamily = JetBrainsMonoFamily),
                                )
                                Text(
                                    text = DateFormat.getDateTimeInstance()
                                        .format(Date(record.receipt.submittedAtServerMs)),
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (record.markedSavedByStudent) {
                                    Text(
                                        text = stringResource(R.string.my_receipts_saved_tag),
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                            }
                            IconButton(onClick = { onDeleteReceipt(record.receipt.receiptId) }) {
                                Icon(
                                    imageVector = Icons.Filled.Delete,
                                    contentDescription = stringResource(R.string.my_receipts_delete),
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text(stringResource(R.string.action_close))
            }
        },
    )
}

@Preview(showBackground = true)
@Composable
private fun JoinScreenPreview() {
    ExamMakerTheme {
        JoinScreen(
            state = ExamUiState(),
            onToggleSimulatorMode = {},
            onOpenSimulator = {},
            onOpenNotice = {},
            onAcknowledgeNotice = {},
            onDismissNotice = {},
            onManualFieldsChanged = { _, _, _ -> },
            onConnectManual = {},
            onQrScanned = {},
            onVerificationConfirmed = {},
            onOpenMyReceipts = {},
            onDismissMyReceipts = {},
            onOpenSavedReceipt = {},
            onDeleteSavedReceipt = {},
            onDismissError = {},
        )
    }
}
