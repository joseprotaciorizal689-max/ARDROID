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
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDropDown
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Tab
import androidx.compose.material3.TabRow
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.example.ardroid.boardmanager.PackageIndexParser
import com.example.ardroid.core.model.BoardPackageInfo
import com.example.ardroid.core.model.BoardPackageVersion
import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.storage.WorkspaceStorageManager

@Composable
fun BoardsScreen(
    packages: List<BoardPackageInfo>,
    boards: List<BoardSpec>,
    esp32MissingChipLibs: List<String>,
    activeBoardId: String?,
    isOnline: Boolean,
    taskProgress: Float?,
    taskStatus: String?,
    onRefreshIndexes: () -> Unit,
    onInstallPackage: (BoardPackageInfo, BoardPackageVersion?) -> Unit,
    onInstallMissingEsp32Libs: () -> Unit,
    onRemovePackage: (String) -> Unit,
    onSelectBoard: (BoardSpec) -> Unit,
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var searchQuery by remember { mutableStateOf("") }
    var familyFilter by remember { mutableStateOf<PlatformFamily?>(null) }
    var selectedVersionByPkg by remember { mutableStateOf<Map<String, String>>(emptyMap()) }
    var openVersionMenuPkgId by remember { mutableStateOf<String?>(null) }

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
                Text("Board Manager", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = if (isOnline) "Official Arduino, Espressif & RP2040/RP2350 package indexes"
                    else "Offline — showing cached indexes & installed cores",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = onRefreshIndexes,
                enabled = isOnline && taskProgress == null,
                modifier = Modifier.testTag("sync_board_indexes_button"),
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Refresh Indexes", modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Sync")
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
        OutlinedTextField(
            value = searchQuery,
            onValueChange = { searchQuery = it },
            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
            placeholder = { Text("Search boards, MCUs, or platforms...") },
            singleLine = true,
            modifier = Modifier.fillMaxWidth().testTag("board_search_input"),
        )

        Spacer(Modifier.height(8.dp))
        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Packages (${packages.size})") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1 }, text = { Text("Board Specs (${boards.size})") })
        }

        Spacer(Modifier.height(8.dp))

        if (selectedTab == 0) {
            val filteredPkgs = remember(packages, searchQuery) {
                val q = searchQuery.trim()
                if (q.isEmpty()) packages
                else packages.filter {
                    it.name.contains(q, true) || it.architecture.contains(q, true) ||
                        it.supportedBoardNames.any { b -> b.contains(q, true) }
                }
            }
            LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filteredPkgs, key = { it.packageId }) { pkg ->
                    val defaultVer = pkg.updateAvailableVersion
                        ?: pkg.availableVersions.firstOrNull()?.version
                        ?: pkg.version
                    val activeVerStr = selectedVersionByPkg[pkg.packageId] ?: defaultVer
                    val chosenVerObj = pkg.availableVersions.firstOrNull { it.version == activeVerStr }
                        ?: pkg.availableVersions.firstOrNull()
                    val displaySize = chosenVerObj?.archiveSizeBytes?.takeIf { it > 0L } ?: pkg.archiveSizeBytes
                    val displayTools = chosenVerObj?.requiredTools?.ifEmpty { pkg.requiredTools } ?: pkg.requiredTools
                    val needsActionForSelection = !pkg.isInstalled ||
                        (chosenVerObj != null && chosenVerObj.version != pkg.version)

                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(pkg.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "${pkg.maintainer} • ${pkg.architecture} • " +
                                            if (pkg.isInstalled) "Installed v${pkg.version}" else "Latest v${pkg.version}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                if (pkg.isInstalled) {
                                    AssistChip(
                                        onClick = {},
                                        label = { Text("Installed") },
                                        leadingIcon = { Icon(Icons.Default.CheckCircle, contentDescription = null, modifier = Modifier.size(16.dp)) },
                                    )
                                }
                            }
                            Spacer(Modifier.height(6.dp))
                            Text(chosenVerObj?.description?.ifBlank { pkg.description } ?: pkg.description, style = MaterialTheme.typography.bodySmall)
                            if (displayTools.isNotEmpty()) {
                                Spacer(Modifier.height(4.dp))
                                Text(
                                    "Required tools: ${displayTools.joinToString(", ")}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (displaySize > 0) {
                                Text(
                                    "Archive size: ${WorkspaceStorageManager.formatBytes(displaySize)}",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                            if (pkg.packageId == "esp32:esp32" && pkg.isInstalled) {
                                Spacer(Modifier.height(6.dp))
                                if (esp32MissingChipLibs.isNotEmpty()) {
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Icon(
                                            Icons.Default.Warning,
                                            contentDescription = null,
                                            modifier = Modifier.size(16.dp),
                                            tint = MaterialTheme.colorScheme.error,
                                        )
                                        Spacer(Modifier.width(6.dp))
                                        Text(
                                            "Missing target SDK libs: ${esp32MissingChipLibs.joinToString(", ")}",
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.error,
                                        )
                                    }
                                } else {
                                    Text(
                                        "Target SDK Libs: esp32s3-libs & esp32-libs installed locally",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.secondary,
                                    )
                                }
                            }
                            Spacer(Modifier.height(10.dp))
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (pkg.availableVersions.size > 1) {
                                    androidx.compose.foundation.layout.Box {
                                        OutlinedButton(
                                            onClick = { openVersionMenuPkgId = pkg.packageId },
                                            modifier = Modifier.testTag("version_picker_${pkg.packageId}"),
                                        ) {
                                            Text("v${chosenVerObj?.version ?: activeVerStr}")
                                            Icon(Icons.Default.ArrowDropDown, contentDescription = "Select core version", modifier = Modifier.size(18.dp))
                                        }
                                        DropdownMenu(
                                            expanded = openVersionMenuPkgId == pkg.packageId,
                                            onDismissRequest = { openVersionMenuPkgId = null },
                                        ) {
                                            pkg.availableVersions.forEachIndexed { idx, verOpt ->
                                                val isCurrInstalled = pkg.isInstalled && verOpt.version == pkg.version
                                                val suffix = buildString {
                                                    if (idx == 0) append(" (Latest)")
                                                    if (isCurrInstalled) append(" [Installed]")
                                                }
                                                DropdownMenuItem(
                                                    text = { Text("v${verOpt.version}$suffix") },
                                                    onClick = {
                                                        selectedVersionByPkg = selectedVersionByPkg + (pkg.packageId to verOpt.version)
                                                        openVersionMenuPkgId = null
                                                    },
                                                )
                                            }
                                        }
                                    }
                                }
                                if (needsActionForSelection) {
                                    val targetVerLabel = chosenVerObj?.version ?: activeVerStr
                                    val buttonText = when {
                                        !pkg.isInstalled -> "Install v$targetVerLabel"
                                        PackageIndexParser.compareVersions(targetVerLabel, pkg.version) > 0 -> "Update to v$targetVerLabel"
                                        else -> "Switch to v$targetVerLabel"
                                    }
                                    Button(
                                        onClick = { onInstallPackage(pkg, chosenVerObj) },
                                        enabled = isOnline && taskProgress == null,
                                        modifier = Modifier.testTag("install_pkg_${pkg.packageId}"),
                                    ) {
                                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(buttonText)
                                    }
                                }
                                if (pkg.packageId == "esp32:esp32" && pkg.isInstalled && esp32MissingChipLibs.isNotEmpty()) {
                                    Button(
                                        onClick = onInstallMissingEsp32Libs,
                                        enabled = isOnline && taskProgress == null,
                                        modifier = Modifier.testTag("install_missing_esp32_libs_button"),
                                    ) {
                                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Install SDK Libs")
                                    }
                                }
                                if (pkg.isInstalled) {
                                    OutlinedButton(onClick = { onRemovePackage(pkg.packageId) }) {
                                        Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text("Remove")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                FilterChip(
                    selected = familyFilter == null,
                    onClick = { familyFilter = null },
                    label = { Text("All") },
                )
                PlatformFamily.entries.forEach { fam ->
                    FilterChip(
                        selected = familyFilter == fam,
                        onClick = { familyFilter = fam },
                        label = { Text(fam.shortTag) },
                    )
                }
            }

            val filteredBoards = remember(boards, searchQuery, familyFilter) {
                val q = searchQuery.trim()
                boards.filter { b ->
                    (familyFilter == null || b.family == familyFilter) &&
                        (q.isEmpty() || b.name.contains(q, true) || b.mcu.contains(q, true))
                }
            }
            LazyColumn(
                contentPadding = PaddingValues(bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                items(filteredBoards, key = { it.id }) { board ->
                    val isSelected = board.id == activeBoardId
                    Card(
                        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(modifier = Modifier.padding(14.dp)) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                                    Icon(Icons.Default.Memory, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                                    Spacer(Modifier.width(8.dp))
                                    Column {
                                        Text(board.name, style = MaterialTheme.typography.titleMedium)
                                        Text(
                                            "${board.family.displayName} • MCU: ${board.mcu}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        )
                                    }
                                }
                                if (isSelected) {
                                    AssistChip(onClick = {}, label = { Text("Target") })
                                }
                            }
                            Spacer(Modifier.height(8.dp))
                            Text(
                                "CPU: ${board.cpuFreqMhz} MHz (${board.cores} core${if (board.cores > 1) "s" else ""}) • Flash: ${board.flashKb} KB • RAM: ${board.ramKb} KB" +
                                    if (board.psramKb > 0) " • PSRAM: ${board.psramKb} KB" else "",
                                style = MaterialTheme.typography.labelMedium,
                            )
                            Text("USB: ${board.usbSupport}", style = MaterialTheme.typography.bodySmall)
                            Text("Upload: ${board.supportedUploadMethods.joinToString(" | ")}", style = MaterialTheme.typography.bodySmall)
                            Text(
                                text = if (board.isDefinitionInstalled) "Status: Core boards.txt installed locally"
                                else "Status: Upstream specification (install '${board.packageId}' package for full core)",
                                style = MaterialTheme.typography.labelSmall,
                                color = if (board.isDefinitionInstalled) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.tertiary,
                            )
                            Spacer(Modifier.height(8.dp))
                            Button(onClick = { onSelectBoard(board) }) {
                                Text("Set as Target Board")
                            }
                        }
                    }
                }
            }
        }
    }
}
