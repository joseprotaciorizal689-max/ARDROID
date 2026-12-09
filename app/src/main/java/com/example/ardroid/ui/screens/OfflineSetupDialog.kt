package com.example.ardroid.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RocketLaunch
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import com.example.ardroid.core.model.OfflineComponentStatus
import com.example.ardroid.core.model.OfflineSetupReport
import com.example.ardroid.core.model.OfflineToolchainComponentReport
import com.example.ardroid.storage.WorkspaceStorageManager
import com.example.ui.theme.MonoFontFamily

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun OfflineSetupDialog(
    isRunning: Boolean,
    progress: Float,
    statusText: String,
    report: OfflineSetupReport?,
    onRetrySetup: () -> Unit,
    onContinueOffline: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = { if (!isRunning) onContinueOffline() },
        properties = DialogProperties(
            dismissOnBackPress = !isRunning,
            dismissOnClickOutside = !isRunning,
            usePlatformDefaultWidth = false,
        ),
        modifier = Modifier
            .fillMaxWidth(0.94f)
            .testTag("offline_setup_dialog"),
        icon = {
            Icon(
                Icons.Default.RocketLaunch,
                contentDescription = "Offline Setup",
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(28.dp),
            )
        },
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (isRunning) "Preparing Offline IDE Workspace" else "Offline Toolchain Verification",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = if (isRunning) {
                        "Verifying Bionic executables, unpacking SDKs & running compiler smoke tests..."
                    } else {
                        "Automatic first-launch inspection complete — ready for offline workflow"
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                if (isRunning) {
                    LinearProgressIndicator(
                        progress = { progress.coerceIn(0f, 1f) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("offline_setup_progress"),
                    )
                    Text(
                        text = statusText.ifBlank { "Initializing..." },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = MonoFontFamily,
                        color = MaterialTheme.colorScheme.primary,
                    )
                }

                if (report != null) {
                    val readyCount = report.components.count { it.status == OfflineComponentStatus.VERIFIED_READY }
                    val partialCount = report.components.count { it.status == OfflineComponentStatus.PARTIAL_MISSING_RESOURCES }
                    val unbundledCount = report.components.count { it.status == OfflineComponentStatus.NOT_BUNDLED_IN_APK }
                    val badCount = report.components.count { it.status == OfflineComponentStatus.INCOMPATIBLE }

                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.medium,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Text(
                                text = "Bundle ${report.bundleVersion} • Setup ${report.setupDurationMs} ms • Workspace ${WorkspaceStorageManager.formatBytes(report.totalWorkspaceBytes)}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                            )
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                                verticalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                SummaryPill("Full GNU Ready: $readyCount", readyCount > 0)
                                if (partialCount > 0) SummaryPill("Partial / NDK Built-in: $partialCount", true)
                                if (unbundledCount > 0) SummaryPill("Unbundled: $unbundledCount", false)
                                if (badCount > 0) SummaryPill("Incompatible ELF: $badCount", false)
                                SummaryPill(
                                    if (report.partitionTablesReady) "ESP32 Partitions CSV Ready" else "Partitions Missing",
                                    report.partitionTablesReady,
                                )
                            }
                        }
                    }

                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items(report.components, key = { it.targetId }) { item ->
                            OfflineComponentCard(item)
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = onContinueOffline,
                enabled = !isRunning,
                modifier = Modifier.testTag("offline_setup_continue_button"),
            ) {
                Text("Continue Offline")
            }
        },
        dismissButton = {
            OutlinedButton(
                onClick = onRetrySetup,
                enabled = !isRunning,
                modifier = Modifier.testTag("offline_setup_retry_button"),
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Re-verify", modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Re-verify")
            }
        },
    )
}

@Composable
private fun SummaryPill(text: String, positive: Boolean) {
    Surface(
        color = if (positive) {
            MaterialTheme.colorScheme.primaryContainer
        } else {
            MaterialTheme.colorScheme.surfaceContainerHighest
        },
        shape = MaterialTheme.shapes.small,
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelSmall,
            color = if (positive) {
                MaterialTheme.colorScheme.onPrimaryContainer
            } else {
                MaterialTheme.colorScheme.onSurfaceVariant
            },
            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun OfflineComponentCard(item: OfflineToolchainComponentReport) {
    val (icon, tint) = when (item.status) {
        OfflineComponentStatus.VERIFIED_READY -> Icons.Default.CheckCircle to MaterialTheme.colorScheme.primary
        OfflineComponentStatus.PARTIAL_MISSING_RESOURCES -> Icons.Default.Warning to MaterialTheme.colorScheme.tertiary
        OfflineComponentStatus.NOT_BUNDLED_IN_APK -> Icons.Default.CloudOff to MaterialTheme.colorScheme.onSurfaceVariant
        OfflineComponentStatus.INCOMPATIBLE -> Icons.Default.Error to MaterialTheme.colorScheme.error
    }
    Card(
        colors = CardDefaults.cardColors(
            containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        ),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("offline_component_${item.targetId}"),
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    Icon(icon, contentDescription = item.status.displayLabel, tint = tint, modifier = Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = item.displayName,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text(
                    text = item.status.displayLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = tint,
                )
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                FlagChip("Compiler", item.compilerReady)
                FlagChip("Sysroot", item.sysrootReady)
                FlagChip("Core", item.coreReady)
                if (item.targetId.startsWith("esp32")) {
                    FlagChip("Chip SDK", item.sdkLibsReady)
                }
                FlagChip("Smoke Test", item.smokeTestPassed)
            }

            if (item.smokeTestSummary.isNotBlank()) {
                Text(
                    text = item.smokeTestSummary,
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (item.detail.isNotBlank()) {
                Text(
                    text = item.detail,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
    }
}

@Composable
private fun FlagChip(label: String, ok: Boolean) {
    Surface(
        color = if (ok) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
        shape = MaterialTheme.shapes.extraSmall,
    ) {
        Text(
            text = "${if (ok) "OK" else "--"} $label",
            style = MaterialTheme.typography.labelSmall,
            color = if (ok) MaterialTheme.colorScheme.onSecondaryContainer else MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}
