package com.example.ardroid.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BuildCircle
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.CloudOff
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.Pending
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Science
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.AssistChipDefaults
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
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
import com.example.ardroid.core.model.OfflineComponentStatus
import com.example.ardroid.core.model.OfflineSetupReport
import com.example.ardroid.core.model.ToolchainInfo
import com.example.ardroid.core.model.ToolchainStatus
import com.example.ardroid.storage.WorkspaceStorageManager
import com.example.ardroid.toolchain.Api36ExecutionPocReport
import com.example.ardroid.toolchain.EnvironmentCapabilityReport
import com.example.ui.theme.MonoFontFamily

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ToolchainsScreen(
    toolchains: List<ToolchainInfo>,
    capabilityReport: EnvironmentCapabilityReport?,
    api36PocReport: Api36ExecutionPocReport?,
    offlineSetupReport: OfflineSetupReport? = null,
    isRunningPoc: Boolean,
    isOnline: Boolean,
    taskProgress: Float?,
    taskStatus: String?,
    onReProbe: () -> Unit,
    onRunApi36Poc: () -> Unit,
    onOpenOfflineSetup: () -> Unit = {},
    onInstallToolchain: (ToolchainInfo) -> Unit,
    onInstallSysroot: (ToolchainInfo) -> Unit = {},
    onRemoveToolchain: (String) -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Local Toolchains", style = MaterialTheme.typography.headlineMedium)
                Text(
                    "NDK C++20 engine, ELF64 Bionic inspector & 6-state verification",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            OutlinedButton(
                onClick = onReProbe,
                modifier = Modifier.testTag("reprobe_toolchains_button"),
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Re-probe", modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
                Text("Probe")
            }
        }

        if (taskProgress != null) {
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { taskProgress }, modifier = Modifier.fillMaxWidth())
            if (taskStatus != null) {
                Text(taskStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
            }
        }

        Spacer(Modifier.height(10.dp))

        LazyColumn(
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            item {
                val counts = ToolchainStatus.entries.mapNotNull { st ->
                    val n = toolchains.count { it.status == st }
                    if (n > 0) "${st.displayLabel}: $n" else null
                }
                if (counts.isNotEmpty()) {
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        counts.forEach { label ->
                            Surface(
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                shape = MaterialTheme.shapes.small,
                            ) {
                                Text(
                                    label,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                                )
                            }
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.tertiaryContainer.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text("Offline Distribution Bundle", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                            val summaryText = if (offlineSetupReport != null) {
                                val fullReady = offlineSetupReport.components.count { it.status == OfflineComponentStatus.VERIFIED_READY }
                                val smokeOk = offlineSetupReport.components.count { it.smokeTestPassed }
                                "${offlineSetupReport.bundleVersion} • Full GNU: $fullReady/8 • Smoke Verified: $smokeOk/8"
                            } else {
                                "Run automatic first-launch setup & ELF verification"
                            }
                            Text(
                                summaryText,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                        Spacer(Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = onOpenOfflineSetup,
                            modifier = Modifier.testTag("open_offline_setup_button"),
                        ) {
                            Text("Inspect")
                        }
                    }
                }
            }

            if (capabilityReport != null) {
                item {
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.25f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Icon(Icons.Default.BuildCircle, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                Spacer(Modifier.width(8.dp))
                                Text("Native Runtime Diagnostics", style = MaterialTheme.typography.titleMedium)
                            }
                            Text(
                                "JNI Status: ${if (capabilityReport.nativeBridgeLoaded) "LOADED (${capabilityReport.nativeEngineVersion})" else "UNAVAILABLE"}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                            )
                            Text(
                                "Native IHEX+UF2 Self-Test (19+23): ${capabilityReport.nativeSelfTestResult}",
                                style = MaterialTheme.typography.bodySmall,
                                fontFamily = MonoFontFamily,
                            )
                            Text(
                                "Device ABIs: ${capabilityReport.deviceAbis.joinToString(", ")}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Text(
                                "Target SDK ${capabilityReport.targetSdkVersion} W^X SELinux: ${if (capabilityReport.wxRestrictionActive) "Active (only nativeLibraryDir / Bionic exec permitted)" else "Permissive"}",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.tertiary,
                            )
                            Text(
                                "nativeLibraryDir: ${capabilityReport.nativeLibraryDir}",
                                style = MaterialTheme.typography.labelSmall,
                                fontFamily = MonoFontFamily,
                            )
                        }
                    }
                }
            }

            item {
                Card(
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.35f)),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                Icon(Icons.Default.Science, contentDescription = null, tint = MaterialTheme.colorScheme.secondary)
                                Spacer(Modifier.width(8.dp))
                                Column {
                                    Text("API 36 Native Exec PoC", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "Empirical test: jniLibs nativeLibraryDir PIE vs filesDir SELinux W^X",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                            Button(
                                onClick = onRunApi36Poc,
                                enabled = !isRunningPoc,
                                modifier = Modifier.testTag("run_api36_poc_button"),
                            ) {
                                if (isRunningPoc) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                } else {
                                    Icon(Icons.Default.PlayArrow, contentDescription = null, modifier = Modifier.size(16.dp))
                                }
                                Spacer(Modifier.width(6.dp))
                                Text(if (isRunningPoc) "Running..." else "Run PoC")
                            }
                        }

                        if (api36PocReport != null) {
                            HorizontalDivider()
                            Text(
                                "Android ${api36PocReport.androidRelease} (SDK ${api36PocReport.sdkInt}, targetSdk=${api36PocReport.targetSdk})",
                                style = MaterialTheme.typography.labelMedium,
                                fontFamily = MonoFontFamily,
                                color = MaterialTheme.colorScheme.primary,
                            )
                            api36PocReport.checks.forEach { chk ->
                                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            if (chk.passed) Icons.Default.CheckCircle else Icons.Default.Warning,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = if (chk.passed) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            chk.title,
                                            style = MaterialTheme.typography.labelLarge,
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                    Text(
                                        chk.summary,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = if (chk.passed) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.error,
                                    )
                                    Text(
                                        chk.detail,
                                        style = MaterialTheme.typography.labelSmall,
                                        fontFamily = MonoFontFamily,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            items(toolchains, key = { it.id }) { tc ->
                ToolchainStatusCard(
                    tc = tc,
                    isOnline = isOnline,
                    isRunningPoc = isRunningPoc,
                    taskProgress = taskProgress,
                    onRunApi36Poc = onRunApi36Poc,
                    onInstallToolchain = onInstallToolchain,
                    onInstallSysroot = onInstallSysroot,
                    onRemoveToolchain = onRemoveToolchain,
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun ToolchainStatusCard(
    tc: ToolchainInfo,
    isOnline: Boolean,
    isRunningPoc: Boolean,
    taskProgress: Float?,
    onRunApi36Poc: () -> Unit,
    onInstallToolchain: (ToolchainInfo) -> Unit,
    onInstallSysroot: (ToolchainInfo) -> Unit,
    onRemoveToolchain: (String) -> Unit,
) {
    val (statusIcon, containerColor, contentColor) = when (tc.status) {
        ToolchainStatus.VERIFIED_COMPILATION -> Triple(
            Icons.Default.CheckCircle,
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        ToolchainStatus.VERIFIED_EXECUTABLE -> Triple(
            Icons.Default.Terminal,
            MaterialTheme.colorScheme.secondaryContainer,
            MaterialTheme.colorScheme.onSecondaryContainer,
        )
        ToolchainStatus.INSTALLED_UNVERIFIED -> Triple(
            Icons.Default.Pending,
            MaterialTheme.colorScheme.surfaceContainerHighest,
            MaterialTheme.colorScheme.onSurface,
        )
        ToolchainStatus.MISSING_DEPENDENCIES -> Triple(
            Icons.Default.Warning,
            MaterialTheme.colorScheme.tertiaryContainer,
            MaterialTheme.colorScheme.onTertiaryContainer,
        )
        ToolchainStatus.DOWNLOADED_INCOMPATIBLE -> Triple(
            Icons.Default.Error,
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
        ToolchainStatus.NOT_DOWNLOADED -> Triple(
            Icons.Default.CloudOff,
            MaterialTheme.colorScheme.surfaceVariant,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }

    Card(
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
        modifier = Modifier.fillMaxWidth().testTag("toolchain_card_${tc.id}"),
    ) {
        Column(modifier = Modifier.padding(14.dp)) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(tc.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    Text(
                        "v${tc.version} • ${tc.targetArch}",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (tc.isDesktopGlibcArchive) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                    )
                }
                AssistChip(
                    onClick = {},
                    colors = AssistChipDefaults.assistChipColors(
                        containerColor = containerColor,
                        labelColor = contentColor,
                        leadingIconContentColor = contentColor,
                    ),
                    label = { Text(tc.status.displayLabel, style = MaterialTheme.typography.labelSmall) },
                    leadingIcon = {
                        Icon(
                            statusIcon,
                            contentDescription = tc.status.displayLabel,
                            modifier = Modifier.size(16.dp),
                        )
                    },
                )
            }

            Spacer(Modifier.height(6.dp))
            Text(tc.description, style = MaterialTheme.typography.bodySmall)
            Text(
                "Binaries / Artifacts: ${tc.binaries.joinToString(", ")}",
                style = MaterialTheme.typography.labelSmall,
                fontFamily = MonoFontFamily,
            )
            if (tc.sizeBytes > 0) {
                Text(
                    "Upstream Index Size: ${WorkspaceStorageManager.formatBytes(tc.sizeBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                )
            }
            if (!tc.installedPath.isNullOrBlank()) {
                Text(
                    "Path: ${tc.installedPath}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            if (!tc.sysrootInstalledPath.isNullOrBlank()) {
                Text(
                    "Sysroot: ${tc.sysrootInstalledPath}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.primary,
                )
            }
            if (tc.isDesktopGlibcArchive) {
                Text(
                    "Upstream host archive is desktop glibc (blocked by Android W^X). Android execution requires Bionic PIE jniLibs.",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.error,
                )
            }
            if (tc.missingDependencies.isNotEmpty()) {
                Text(
                    "Missing Dependencies: ${tc.missingDependencies.joinToString(", ")}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (tc.elfInspectionSummary.isNotBlank()) {
                Text(
                    "ELF / Layout: ${tc.elfInspectionSummary}",
                    style = MaterialTheme.typography.labelSmall,
                    fontFamily = MonoFontFamily,
                    color = MaterialTheme.colorScheme.secondary,
                )
            }
            if (tc.probeDiagnostic.isNotBlank()) {
                val diagColor = when (tc.status) {
                    ToolchainStatus.VERIFIED_COMPILATION,
                    ToolchainStatus.VERIFIED_EXECUTABLE -> MaterialTheme.colorScheme.primary
                    ToolchainStatus.DOWNLOADED_INCOMPATIBLE -> MaterialTheme.colorScheme.error
                    ToolchainStatus.MISSING_DEPENDENCIES -> MaterialTheme.colorScheme.tertiary
                    else -> MaterialTheme.colorScheme.onSurfaceVariant
                }
                Text(
                    "Probe: ${tc.probeDiagnostic}",
                    style = MaterialTheme.typography.labelSmall,
                    color = diagColor,
                )
            }
            if (tc.compilationVerificationSummary.isNotBlank()) {
                Text(
                    "Verified Build: ${tc.compilationVerificationSummary}",
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.primary,
                )
            }

            Spacer(Modifier.height(10.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val isBuiltin = tc.id == "ardroid:builtin-avrcc"
                val hasSysrootOption = tc.bionicSysrootUrl.isNotBlank() &&
                    (tc.isDesktopGlibcArchive || tc.downloadUrl.isBlank() || tc.installedPath?.contains("/lib/") == true || tc.sysrootInstalledPath.isNullOrBlank())
                val canDownloadDirect = !tc.isDesktopGlibcArchive && (tc.downloadUrl.isNotBlank() || tc.id == "esp32:esp32s3-libs")
                Button(
                    onClick = {
                        when {
                            isBuiltin -> onRunApi36Poc()
                            hasSysrootOption && !tc.id.endsWith("-libs") -> onInstallSysroot(tc)
                            else -> onInstallToolchain(tc)
                        }
                    },
                    enabled = when {
                        isBuiltin -> !isRunningPoc
                        hasSysrootOption && !tc.id.endsWith("-libs") -> isOnline && taskProgress == null
                        else -> isOnline && taskProgress == null && canDownloadDirect
                    },
                ) {
                    Icon(
                        if (isBuiltin) Icons.Default.Science else Icons.Default.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        when {
                            isBuiltin -> "Verify Build PoC"
                            hasSysrootOption && !tc.id.endsWith("-libs") ->
                                if (tc.sysrootInstalledPath != null) "Reinstall Bionic Sysroot" else "Download Bionic Sysroot"
                            tc.id == "esp32:esp32s3-libs" -> "Sync & Download SDK Libs"
                            tc.isDesktopGlibcArchive -> "Desktop glibc Blocked"
                            tc.downloadUrl.isNotBlank() -> "Download & Probe"
                            else -> "Sync Board Index First"
                        }
                    )
                }
                if (tc.status != ToolchainStatus.NOT_DOWNLOADED && !isBuiltin) {
                    OutlinedButton(onClick = { onRemoveToolchain(tc.id) }) {
                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                        Spacer(Modifier.width(6.dp))
                        Text(if (tc.status == ToolchainStatus.DOWNLOADED_INCOMPATIBLE) "Remove Incompatible" else "Remove")
                    }
                }
            }
        }
    }
}
