package com.example.ui.components

import android.view.WindowManager
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDone
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.CloudSync
import androidx.compose.material.icons.filled.ErrorOutline
import androidx.compose.material.icons.filled.HourglassTop
import androidx.compose.material.icons.filled.Save
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.DialogWindowProvider
import com.example.R
import com.example.core.model.ClientError
import com.example.core.model.ExamStatus
import com.example.core.model.SaveState
import com.example.core.model.TeacherMessageSeverity
import com.example.core.network.FakeServerConfig
import com.example.ui.theme.LocalExamSemanticColors

/**
 * Ensures any Compose Dialog/AlertDialog window shown during an exam also inherits FLAG_SECURE.
 */
@Composable
fun ApplySecureDialogFlag(enabled: Boolean = true) {
    if (!enabled) return
    val view = LocalView.current
    SideEffect {
        val window = (view.parent as? DialogWindowProvider)?.window
        window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
    }
}

@Composable
fun SecureAlertDialog(
    onDismissRequest: () -> Unit,
    confirmButton: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    dismissButton: @Composable (() -> Unit)? = null,
    title: @Composable (() -> Unit)? = null,
    text: @Composable (() -> Unit)? = null,
    secureWindow: Boolean = true,
    properties: DialogProperties = DialogProperties(),
) {
    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = confirmButton,
        modifier = modifier,
        dismissButton = dismissButton,
        title = title,
        text = {
            ApplySecureDialogFlag(enabled = secureWindow)
            text?.invoke()
        },
        properties = properties,
    )
}

@Composable
fun SaveStateBadge(
    saveState: SaveState,
    modifier: Modifier = Modifier,
    onClick: (() -> Unit)? = null,
) {
    val semantic = LocalExamSemanticColors.current
    val (labelRes, icon, fg, bg) = when (saveState) {
        SaveState.SAVED_ON_DEVICE -> Quad(
            R.string.save_state_saved_device,
            Icons.Filled.Save,
            semantic.savedDeviceFg,
            semantic.savedDeviceBg,
        )
        SaveState.SYNCING -> Quad(
            R.string.save_state_syncing,
            Icons.Filled.CloudSync,
            semantic.syncingFg,
            semantic.syncingBg,
        )
        SaveState.SAVED_ON_SERVER -> Quad(
            R.string.save_state_saved_server,
            Icons.Filled.CloudDone,
            semantic.savedServerFg,
            semantic.savedServerBg,
        )
        SaveState.NOT_CONNECTED -> Quad(
            R.string.save_state_not_connected,
            Icons.Filled.CloudOff,
            semantic.dangerFg,
            semantic.dangerBg,
        )
        SaveState.REJECTED -> Quad(
            R.string.save_state_rejected,
            Icons.Filled.ErrorOutline,
            semantic.dangerFg,
            semantic.dangerBg,
        )
        SaveState.SUBMITTING -> Quad(
            R.string.save_state_submitting,
            Icons.Filled.HourglassTop,
            semantic.syncingFg,
            semantic.syncingBg,
        )
        SaveState.SUBMISSION_PENDING -> Quad(
            R.string.save_state_submission_pending,
            Icons.Filled.HourglassTop,
            semantic.dangerFg,
            semantic.dangerBg,
        )
        SaveState.SUBMITTED -> Quad(
            R.string.save_state_submitted,
            Icons.Filled.CheckCircle,
            semantic.savedServerFg,
            semantic.savedServerBg,
        )
    }

    val clickableModifier = if (onClick != null) {
        Modifier
            .minimumInteractiveComponentSize()
            .clickable(onClick = onClick)
    } else {
        Modifier
    }

    Surface(
        color = bg,
        contentColor = fg,
        shape = MaterialTheme.shapes.small,
        modifier = modifier
            .then(clickableModifier)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier.size(16.dp),
            )
            Spacer(modifier = Modifier.width(6.dp))
            Text(
                text = stringResource(labelRes),
                style = MaterialTheme.typography.labelMedium,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

private data class Quad<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

@Composable
fun ErrorBannerCard(
    error: ClientError,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
    onRescanQr: (() -> Unit)? = null,
) {
    Card(
        modifier = modifier
            .fillMaxWidth()
            .semantics { liveRegion = LiveRegionMode.Assertive }
            .testTag("error_banner"),
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.errorContainer,
            contentColor = MaterialTheme.colorScheme.onErrorContainer,
        ),
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.error.copy(alpha = 0.4f)),
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(
                    imageVector = Icons.Filled.ErrorOutline,
                    contentDescription = null,
                    modifier = Modifier.size(20.dp),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = error.title,
                    style = MaterialTheme.typography.titleMedium,
                )
            }
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = error.message,
                style = MaterialTheme.typography.bodyMedium,
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = stringResource(R.string.error_code_format, error.supportCode),
                style = MaterialTheme.typography.labelMedium,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (error.isTlsRescanRequired && onRescanQr != null) {
                    OutlinedButton(
                        onClick = onRescanQr,
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .testTag("error_rescan_qr_button"),
                    ) {
                        Text(stringResource(R.string.action_rescan_qr))
                    }
                    Spacer(modifier = Modifier.width(8.dp))
                }
                TextButton(
                    onClick = onDismiss,
                    modifier = Modifier.testTag("error_dismiss_button"),
                ) {
                    Text(stringResource(R.string.action_close))
                }
            }
        }
    }
}

@Composable
fun NoticeDialog(
    onAcknowledge: () -> Unit,
    onDismiss: () -> Unit,
    secureWindow: Boolean,
) {
    SecureAlertDialog(
        onDismissRequest = onDismiss,
        secureWindow = secureWindow,
        title = {
            Text(
                text = stringResource(R.string.notice_title),
                style = MaterialTheme.typography.titleLarge,
            )
        },
        text = {
            Text(
                text = stringResource(R.string.notice_body),
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            Button(
                onClick = onAcknowledge,
                modifier = Modifier.testTag("notice_ack_button"),
            ) {
                Text(stringResource(R.string.notice_acknowledge))
            }
        },
    )
}

@Composable
fun SimulatorControlsDialog(
    config: FakeServerConfig,
    onUpdate: ((FakeServerConfig) -> FakeServerConfig) -> Unit,
    onExtendTime: (Int) -> Unit,
    onResolveHelp: () -> Unit = {},
    onSendTeacherMessage: (TeacherMessageSeverity) -> Unit = {},
    onDismiss: () -> Unit,
    secureWindow: Boolean,
) {
    SecureAlertDialog(
        onDismissRequest = onDismiss,
        secureWindow = secureWindow,
        title = {
            Column {
                Text(
                    text = stringResource(R.string.sim_title),
                    style = MaterialTheme.typography.titleLarge,
                )
                Text(
                    text = stringResource(R.string.sim_subtitle),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SimSwitchRow(
                    label = stringResource(R.string.sim_offline_mode),
                    checked = config.isOffline,
                    onCheckedChange = { v -> onUpdate { it.copy(isOffline = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_drop_submit),
                    checked = config.dropOnSubmit,
                    onCheckedChange = { v -> onUpdate { it.copy(dropOnSubmit = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_duplicate_acks),
                    checked = config.simulateDuplicateAcks,
                    onCheckedChange = { v -> onUpdate { it.copy(simulateDuplicateAcks = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_wrong_fingerprint),
                    checked = config.simulateWrongCertificate,
                    onCheckedChange = { v -> onUpdate { it.copy(simulateWrongCertificate = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_incompatible_version),
                    checked = config.simulateIncompatibleVersion,
                    onCheckedChange = { v -> onUpdate { it.copy(simulateIncompatibleVersion = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_force_flag_secure_fail),
                    checked = config.forceFlagSecureFailure,
                    onCheckedChange = { v -> onUpdate { it.copy(forceFlagSecureFailure = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_practice_mode),
                    checked = config.isPracticeMode,
                    onCheckedChange = { v -> onUpdate { it.copy(isPracticeMode = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_fast_heartbeat),
                    checked = config.useDemoFastHeartbeat,
                    onCheckedChange = { v -> onUpdate { it.copy(useDemoFastHeartbeat = v) } },
                )
                SimSwitchRow(
                    label = stringResource(R.string.sim_pause_exam),
                    checked = config.examStatus == ExamStatus.PAUSED,
                    onCheckedChange = { paused ->
                        onUpdate {
                            it.copy(examStatus = if (paused) ExamStatus.PAUSED else ExamStatus.ACTIVE)
                        }
                    },
                )
                Text(
                    text = stringResource(R.string.sim_delay_label, config.artificialDelayMs),
                    style = MaterialTheme.typography.bodySmall,
                )
                Slider(
                    value = config.artificialDelayMs.toFloat(),
                    onValueChange = { value ->
                        onUpdate { it.copy(artificialDelayMs = value.toLong()) }
                    },
                    valueRange = 0f..2000f,
                )
                HorizontalDivider()
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { onExtendTime(5) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.sim_extend_time))
                    }
                    OutlinedButton(
                        onClick = { onUpdate { it.copy(examStatus = ExamStatus.ENDED) } },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.sim_end_exam))
                    }
                }
                OutlinedButton(
                    onClick = onResolveHelp,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(stringResource(R.string.sim_resolve_help))
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    OutlinedButton(
                        onClick = { onSendTeacherMessage(TeacherMessageSeverity.INFO) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.sim_send_teacher_info))
                    }
                    OutlinedButton(
                        onClick = { onSendTeacherMessage(TeacherMessageSeverity.WARNING) },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(stringResource(R.string.sim_send_teacher_warning))
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = onDismiss) {
                Text(stringResource(R.string.action_close))
            }
        },
    )
}

@Composable
private fun SimSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodyMedium,
            modifier = Modifier
                .weight(1f)
                .padding(end = 8.dp),
        )
        Switch(checked = checked, onCheckedChange = onCheckedChange)
    }
}
