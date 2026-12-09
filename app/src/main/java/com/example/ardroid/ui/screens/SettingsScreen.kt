package com.example.ardroid.ui.screens

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.ardroid.core.model.StorageSummary
import com.example.ardroid.storage.IdeSettings
import com.example.ardroid.storage.WorkspaceStorageManager

@Composable
fun SettingsScreen(
    settings: IdeSettings,
    storageSummary: StorageSummary?,
    onSetDarkTheme: (Boolean) -> Unit,
    onSetEditorFontSize: (Int) -> Unit,
    onSetSerialFontSize: (Int) -> Unit,
    onSetTabSize: (Int) -> Unit,
    onSetLineNumbers: (Boolean) -> Unit,
    onSetAutoSave: (Boolean) -> Unit,
    onSetAutoIndent: (Boolean) -> Unit,
    onSetCustomToolchainDir: (String) -> Unit,
    onReRunOfflineSetup: () -> Unit = {},
    onClearBuildArtifacts: () -> Unit,
    onClearTempCache: () -> Unit,
) {
    var toolchainPathDraft by remember(settings.customToolchainDir) {
        mutableStateOf(settings.customToolchainDir)
    }

    LazyColumn(
        modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
        contentPadding = PaddingValues(top = 12.dp, bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Text("IDE & Storage Settings", style = MaterialTheme.typography.headlineMedium)
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text("Appearance & Editor", style = MaterialTheme.typography.titleMedium)
                    SettingSwitchRow(
                        label = "Dark IDE Theme",
                        checked = settings.darkTheme,
                        onCheckedChange = onSetDarkTheme,
                        tag = "dark_theme_switch",
                    )
                    SettingSwitchRow(
                        label = "Show Line Numbers",
                        checked = settings.showLineNumbers,
                        onCheckedChange = onSetLineNumbers,
                        tag = "line_numbers_switch",
                    )
                    SettingSwitchRow(
                        label = "Auto-Save Files on Edit",
                        checked = settings.autoSave,
                        onCheckedChange = onSetAutoSave,
                        tag = "auto_save_switch",
                    )
                    SettingSwitchRow(
                        label = "Auto-Indent on Newline",
                        checked = settings.autoIndent,
                        onCheckedChange = onSetAutoIndent,
                        tag = "auto_indent_switch",
                    )
                    HorizontalDivider()
                    Text("Editor Font Size: ${settings.editorFontSizeSp} sp", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = settings.editorFontSizeSp.toFloat(),
                        onValueChange = { onSetEditorFontSize(it.toInt()) },
                        valueRange = 10f..24f,
                    )
                    Text("Tab Indentation Width: ${settings.tabSize} spaces", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = settings.tabSize.toFloat(),
                        onValueChange = { onSetTabSize(it.toInt()) },
                        valueRange = 2f..8f,
                        steps = 2,
                    )
                    Text("Serial Monitor Font Size: ${settings.serialFontSizeSp} sp", style = MaterialTheme.typography.bodyMedium)
                    Slider(
                        value = settings.serialFontSizeSp.toFloat(),
                        onValueChange = { onSetSerialFontSize(it.toInt()) },
                        valueRange = 10f..22f,
                    )
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Custom Toolchain Binary Path", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Optional directory containing Android-compatible Bionic compiler binaries (e.g., avr-gcc, arm-none-eabi-gcc, cmake).",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = toolchainPathDraft,
                            onValueChange = { toolchainPathDraft = it },
                            label = { Text("Toolchain Directory") },
                            singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(8.dp))
                        Button(onClick = { onSetCustomToolchainDir(toolchainPathDraft) }) {
                            Text("Save")
                        }
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("Download & Storage Manager", style = MaterialTheme.typography.titleMedium)
                    if (storageSummary != null) {
                        StorageRow("Projects", storageSummary.projectsBytes)
                        StorageRow("Board Packages & Cores", storageSummary.boardPackagesBytes)
                        StorageRow("Installed Libraries", storageSummary.librariesBytes)
                        StorageRow("Compiler Toolchains", storageSummary.toolchainsBytes)
                        StorageRow("Build Artifacts (.elf/.hex/.uf2)", storageSummary.buildArtifactsBytes)
                        StorageRow("Indexes & Temp Cache", storageSummary.cacheBytes)
                        HorizontalDivider()
                        StorageRow("Total ARDROID Workspace", storageSummary.totalIdeBytes)
                        StorageRow("Device Free Storage", storageSummary.availableDeviceBytes)
                    }
                    Spacer(Modifier.height(4.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(
                            onClick = onClearBuildArtifacts,
                            modifier = Modifier.testTag("clear_builds_button"),
                        ) {
                            Text("Clean Builds")
                        }
                        OutlinedButton(
                            onClick = onClearTempCache,
                            modifier = Modifier.testTag("clear_cache_button"),
                        ) {
                            Text("Clear Temp Cache")
                        }
                    }
                    Button(
                        onClick = onReRunOfflineSetup,
                        modifier = Modifier.fillMaxWidth().testTag("rerun_offline_setup_button"),
                    ) {
                        Text("Re-run Offline Bundle Setup & Smoke Tests")
                    }
                }
            }
        }

        item {
            Card(
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(modifier = Modifier.padding(14.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text("App Build & Upgrade Identity", style = MaterialTheme.typography.titleMedium)
                    Text(
                        "Package ID: ${BuildConfig.APPLICATION_ID}",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    Text(
                        "Version: ${BuildConfig.VERSION_NAME} (versionCode ${BuildConfig.VERSION_CODE})",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.primary,
                    )
                    Text(
                        "Projects, board packages, libraries, toolchains, and settings are preserved across same-key APK upgrades.",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }
}

@Composable
private fun SettingSwitchRow(
    label: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    tag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = MaterialTheme.typography.bodyLarge)
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            modifier = Modifier.testTag(tag),
        )
    }
}

@Composable
private fun StorageRow(label: String, bytes: Long) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(label, style = MaterialTheme.typography.bodySmall)
        Text(
            WorkspaceStorageManager.formatBytes(bytes),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.primary,
        )
    }
}
