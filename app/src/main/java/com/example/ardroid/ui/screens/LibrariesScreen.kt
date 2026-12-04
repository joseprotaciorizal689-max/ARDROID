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
import androidx.compose.material.icons.filled.CloudDownload
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Icon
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
import com.example.ardroid.core.model.LibraryInfo
import com.example.ardroid.storage.InstalledLibraryEntity
import com.example.ardroid.storage.WorkspaceStorageManager

@Composable
fun LibrariesScreen(
    installedLibraries: List<InstalledLibraryEntity>,
    arduinoSearchResults: List<LibraryInfo>,
    gitHubResults: List<LibraryInfo>,
    indexCached: Boolean,
    targetArchitecture: String,
    isOnline: Boolean,
    taskStatus: String?,
    onSyncIndex: () -> Unit,
    onSearchArduino: (String) -> Unit,
    onSearchGitHub: (String) -> Unit,
    onInstallLibrary: (LibraryInfo) -> Unit,
    onRemoveLibrary: (InstalledLibraryEntity) -> Unit,
) {
    var selectedTab by remember { mutableIntStateOf(0) }
    var query by remember { mutableStateOf("") }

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
                Text("Library Manager", style = MaterialTheme.typography.headlineMedium)
                Text(
                    text = if (indexCached) "Arduino library index cached offline • Target arch: $targetArchitecture"
                    else "Sync Arduino index or search GitHub repositories",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Button(
                onClick = onSyncIndex,
                enabled = isOnline,
                modifier = Modifier.testTag("sync_library_index_button"),
            ) {
                Icon(Icons.Default.Refresh, contentDescription = "Sync Library Index", modifier = Modifier.size(18.dp))
                Spacer(Modifier.width(6.dp))
                Text("Sync")
            }
        }

        if (taskStatus != null) {
            Spacer(Modifier.height(6.dp))
            Text(taskStatus, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }

        Spacer(Modifier.height(10.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = query,
                onValueChange = {
                    query = it
                    if (selectedTab == 1) onSearchArduino(it)
                },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null) },
                placeholder = { Text("Search libraries (e.g. FastLED, WiFi, Servo)...") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("library_search_input"),
            )
            if (selectedTab == 2) {
                Button(
                    onClick = { onSearchGitHub(query) },
                    enabled = isOnline,
                    modifier = Modifier.testTag("github_search_button"),
                ) {
                    Text("GitHub")
                }
            }
        }

        Spacer(Modifier.height(8.dp))
        TabRow(selectedTabIndex = selectedTab) {
            Tab(selected = selectedTab == 0, onClick = { selectedTab = 0 }, text = { Text("Installed (${installedLibraries.size})") })
            Tab(selected = selectedTab == 1, onClick = { selectedTab = 1; onSearchArduino(query) }, text = { Text("Arduino Index") })
            Tab(selected = selectedTab == 2, onClick = { selectedTab = 2 }, text = { Text("GitHub") })
        }

        Spacer(Modifier.height(10.dp))

        when (selectedTab) {
            0 -> {
                if (installedLibraries.isEmpty()) {
                    Text(
                        "No third-party libraries installed yet. Sync the Arduino Index or search GitHub to install libraries for offline compilation.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(installedLibraries, key = { it.libraryId }) { lib ->
                            val archList = lib.architectures.split(',').map { it.trim().lowercase() }
                            val compatible = archList.isEmpty() || archList.contains("*") || archList.contains(targetArchitecture.lowercase())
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
                                            Text(lib.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                            Text("v${lib.version} • ${lib.author} • License: ${lib.license}", style = MaterialTheme.typography.bodySmall)
                                        }
                                        AssistChip(
                                            onClick = {},
                                            label = { Text(if (compatible) "Compatible" else "Arch Mismatch") },
                                        )
                                    }
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        "Arch: ${lib.architectures} • Size: ${WorkspaceStorageManager.formatBytes(lib.sizeBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                    if (lib.dependencies.isNotBlank()) {
                                        Text("Dependencies: ${lib.dependencies}", style = MaterialTheme.typography.labelSmall)
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    OutlinedButton(onClick = { onRemoveLibrary(lib) }) {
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
            else -> {
                val list = if (selectedTab == 1) arduinoSearchResults else gitHubResults
                if (list.isEmpty()) {
                    Text(
                        if (selectedTab == 1 && !indexCached) "Tap Sync above to download Arduino library_index.json.gz for offline browsing."
                        else if (selectedTab == 2) "Enter a query and tap GitHub to search repositories."
                        else "No matching libraries found.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    LazyColumn(
                        contentPadding = PaddingValues(bottom = 24.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        items(list, key = { "${it.id}_${it.version}" }) { lib ->
                            Card(
                                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.65f)),
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Column(modifier = Modifier.padding(14.dp)) {
                                    Text(lib.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                                    Text(
                                        "v${lib.version} • ${lib.author} • ${lib.category} • License: ${lib.license}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                    Spacer(Modifier.height(4.dp))
                                    Text(lib.sentence, style = MaterialTheme.typography.bodySmall)
                                    if (lib.dependencies.isNotEmpty()) {
                                        Text(
                                            "Depends: ${lib.dependencies.joinToString(", ")}",
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.tertiary,
                                        )
                                    }
                                    Spacer(Modifier.height(8.dp))
                                    Button(
                                        onClick = { onInstallLibrary(lib) },
                                        enabled = isOnline,
                                    ) {
                                        Icon(Icons.Default.CloudDownload, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(6.dp))
                                        Text(if (lib.isInstalled) "Reinstall / Update" else "Install Offline")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
