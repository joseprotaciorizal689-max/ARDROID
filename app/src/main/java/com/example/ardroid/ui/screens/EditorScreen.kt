package com.example.ardroid.ui.screens

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Redo
import androidx.compose.material.icons.automirrored.filled.Undo
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Description
import androidx.compose.material.icons.filled.Error
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Memory
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.UnfoldLess
import androidx.compose.material.icons.filled.Upload
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.input.OffsetMapping
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TransformedText
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.BuildResult
import com.example.ardroid.core.model.DiagnosticSeverity
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ProjectFileItem
import com.example.ardroid.core.model.UsbDeviceEntry
import com.example.ardroid.editor.CodeEditorEngine
import com.example.ardroid.editor.EditorTab
import com.example.ardroid.storage.IdeSettings
import com.example.ardroid.storage.ProjectEntity
import com.example.ui.theme.MonoFontFamily
import com.example.ui.theme.SyntaxColorsDark
import com.example.ui.theme.SyntaxColorsLight

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun EditorScreen(
    project: ProjectEntity?,
    files: List<ProjectFileItem>,
    openTabs: List<EditorTab>,
    activeTabPath: String?,
    boards: List<BoardSpec>,
    usbDevices: List<UsbDeviceEntry>,
    selectedUsbDeviceId: Int?,
    settings: IdeSettings,
    isBuilding: Boolean,
    isUploading: Boolean,
    uploadProgress: Float,
    liveBuildLog: String,
    lastBuildResult: BuildResult?,
    onOpenTab: (String) -> Unit,
    onCloseTab: (String) -> Unit,
    onUpdateCode: (String, Int) -> Unit,
    onUndo: () -> Unit,
    onRedo: () -> Unit,
    onSaveAll: () -> Unit,
    onCreateFileOrFolder: (String, Boolean) -> Unit,
    onDeleteFile: (String) -> Unit,
    onSelectBoard: (BoardSpec) -> Unit,
    onCompile: () -> Unit,
    onStopBuild: () -> Unit,
    onUpload: (Uri?) -> Unit,
    onToggleFold: (Int) -> Unit,
) {
    if (project == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Open or create a project in the Projects tab to start coding.")
        }
        return
    }

    val activeBoard = boards.firstOrNull { it.id == project.targetBoardId }
    val activeTab = openTabs.firstOrNull { it.relativePath == activeTabPath }
    val connectedUsb = usbDevices.firstOrNull { it.deviceId == selectedUsbDeviceId }

    var showBoardPicker by remember { mutableStateOf(false) }
    var showSearchBar by remember { mutableStateOf(false) }
    var showExplorerSheet by remember { mutableStateOf(false) }
    var showConsoleSheet by remember { mutableStateOf(false) }
    var showNewFileDialog by remember { mutableStateOf<Boolean?>(null) } // true=dir, false=file

    val picoTreeLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { treeUri ->
        onUpload(treeUri)
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Top IDE Toolbar
        Surface(
            color = MaterialTheme.colorScheme.surface,
            tonalElevation = 2.dp,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    // Board Selector
                    Box {
                        AssistChip(
                            onClick = { showBoardPicker = true },
                            label = {
                                Text(
                                    activeBoard?.name ?: project.targetBoardId,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            },
                            leadingIcon = {
                                Icon(Icons.Default.Memory, contentDescription = "Select Target Board", modifier = Modifier.size(16.dp))
                            },
                            modifier = Modifier.testTag("select_board_chip"),
                        )
                        DropdownMenu(
                            expanded = showBoardPicker,
                            onDismissRequest = { showBoardPicker = false },
                        ) {
                            boards.forEach { b ->
                                DropdownMenuItem(
                                    text = {
                                        Text("${b.name} (${b.mcu} • ${if (b.isDefinitionInstalled) "Core Installed" else "Catalog"})")
                                    },
                                    onClick = {
                                        onSelectBoard(b)
                                        showBoardPicker = false
                                    },
                                )
                            }
                        }
                    }

                    // USB Status Pill
                    AssistChip(
                        onClick = {},
                        label = {
                            Text(
                                connectedUsb?.let { "${it.driverKind.label}: ${it.productName}" } ?: "No USB",
                                maxLines = 1,
                            )
                        },
                        leadingIcon = {
                            Icon(
                                Icons.Default.Usb,
                                contentDescription = "USB Connection",
                                modifier = Modifier.size(16.dp),
                                tint = if (connectedUsb != null) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        },
                    )

                    Spacer(Modifier.width(4.dp))

                    // Compile / Stop
                    if (isBuilding) {
                        Button(
                            onClick = onStopBuild,
                            modifier = Modifier.testTag("stop_compile_button"),
                        ) {
                            Icon(Icons.Default.Stop, contentDescription = "Stop Build", modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Stop")
                        }
                    } else {
                        Button(
                            onClick = {
                                onCompile()
                                showConsoleSheet = true
                            },
                            modifier = Modifier.testTag("compile_button"),
                        ) {
                            Icon(Icons.Default.Build, contentDescription = "Compile Firmware", modifier = Modifier.size(16.dp))
                            Spacer(Modifier.width(4.dp))
                            Text("Compile")
                        }
                    }

                    // Upload
                    AssistChip(
                        onClick = {
                            val isPico = activeBoard?.family == PlatformFamily.RP_PICO ||
                                activeBoard?.family == PlatformFamily.RP_PICO2
                            if (isPico) {
                                picoTreeLauncher.launch(null)
                            } else {
                                onUpload(null)
                            }
                        },
                        enabled = !isUploading && !isBuilding,
                        label = { Text(if (isUploading) "Uploading..." else "Upload") },
                        leadingIcon = {
                            Icon(Icons.Default.Upload, contentDescription = "Upload Firmware", modifier = Modifier.size(16.dp))
                        },
                        modifier = Modifier.testTag("upload_button"),
                    )

                    IconButton(onClick = onUndo, enabled = activeTab?.undoStack?.isNotEmpty() == true) {
                        Icon(Icons.AutoMirrored.Filled.Undo, contentDescription = "Undo")
                    }
                    IconButton(onClick = onRedo, enabled = activeTab?.redoStack?.isNotEmpty() == true) {
                        Icon(Icons.AutoMirrored.Filled.Redo, contentDescription = "Redo")
                    }
                    IconButton(onClick = onSaveAll) {
                        Icon(Icons.Default.Save, contentDescription = "Save All")
                    }
                    IconButton(onClick = { showSearchBar = !showSearchBar }) {
                        Icon(Icons.Default.FindReplace, contentDescription = "Search and Replace")
                    }
                }

                if (isBuilding || isUploading) {
                    LinearProgressIndicator(
                        progress = { if (isUploading) uploadProgress else 0.5f },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }

        // Open Tabs Bar
        if (openTabs.isNotEmpty()) {
            LazyRow(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f))
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                items(openTabs, key = { it.relativePath }) { tab ->
                    val selected = tab.relativePath == activeTabPath
                    Surface(
                        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.clickable { onOpenTab(tab.relativePath) },
                    ) {
                        Row(
                            modifier = Modifier.padding(start = 10.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                text = if (tab.isDirty) "${tab.fileName} *" else tab.fileName,
                                style = MaterialTheme.typography.labelMedium,
                                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface,
                            )
                            IconButton(
                                onClick = { onCloseTab(tab.relativePath) },
                                modifier = Modifier.size(28.dp),
                            ) {
                                Icon(Icons.Default.Close, contentDescription = "Close tab", modifier = Modifier.size(14.dp))
                            }
                        }
                    }
                }
            }
        }

        // Search & Replace Bar
        if (showSearchBar && activeTab != null) {
            SearchReplaceBar(
                source = activeTab.content,
                onReplaceAll = { find, replace ->
                    if (find.isNotEmpty()) {
                        onUpdateCode(activeTab.content.replace(find, replace), activeTab.cursorOffset)
                    }
                },
                onJumpToOffset = { offset ->
                    onUpdateCode(activeTab.content, offset)
                },
            )
        }

        // Responsive Multi-Pane Workspace (Tablet vs Phone)
        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            val isWideTablet = maxWidth >= 820.dp

            if (isWideTablet) {
                Row(modifier = Modifier.fillMaxSize()) {
                    // Left File Explorer Pane
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        modifier = Modifier
                            .width(230.dp)
                            .fillMaxHeight(),
                    ) {
                        FileExplorerPane(
                            projectName = project.name,
                            files = files,
                            activeFile = activeTabPath,
                            onSelectFile = onOpenTab,
                            onNewFile = { showNewFileDialog = false },
                            onNewFolder = { showNewFileDialog = true },
                            onDeleteFile = onDeleteFile,
                        )
                    }
                    HorizontalDivider(modifier = Modifier.width(1.dp).fillMaxHeight())

                    // Center Editor + Bottom Console
                    Column(modifier = Modifier.weight(1f).fillMaxHeight()) {
                        Box(modifier = Modifier.weight(1f)) {
                            CodeEditorPane(
                                tab = activeTab,
                                settings = settings,
                                onUpdateCode = onUpdateCode,
                                onToggleFold = onToggleFold,
                            )
                        }
                        HorizontalDivider()
                        Box(modifier = Modifier.height(210.dp).fillMaxWidth()) {
                            BuildConsolePane(
                                liveLog = liveBuildLog,
                                buildResult = lastBuildResult,
                                onDiagnosticClick = { file, line ->
                                    val match = files.firstOrNull { it.name == file || it.relativePath.endsWith(file) }
                                    if (match != null) onOpenTab(match.relativePath)
                                },
                            )
                        }
                    }
                }
            } else {
                // Phone Compact Layout with quick Explorer & Console triggers
                Column(modifier = Modifier.fillMaxSize()) {
                    Box(modifier = Modifier.weight(1f)) {
                        CodeEditorPane(
                            tab = activeTab,
                            settings = settings,
                            onUpdateCode = onUpdateCode,
                            onToggleFold = onToggleFold,
                        )
                    }
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = { showExplorerSheet = true },
                                modifier = Modifier.testTag("phone_files_button"),
                            ) {
                                Icon(Icons.Default.Folder, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                Text("Files (${files.size})")
                            }
                            TextButton(
                                onClick = { showConsoleSheet = true },
                                modifier = Modifier.testTag("phone_console_button"),
                            ) {
                                Icon(Icons.Default.Terminal, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(6.dp))
                                val diagCount = lastBuildResult?.diagnostics?.size ?: 0
                                Text(if (diagCount > 0) "Console ($diagCount issues)" else "Console")
                            }
                        }
                    }
                }
            }
        }
    }

    if (showExplorerSheet) {
        ModalBottomSheet(onDismissRequest = { showExplorerSheet = false }) {
            Box(modifier = Modifier.height(360.dp)) {
                FileExplorerPane(
                    projectName = project.name,
                    files = files,
                    activeFile = activeTabPath,
                    onSelectFile = {
                        onOpenTab(it)
                        showExplorerSheet = false
                    },
                    onNewFile = { showNewFileDialog = false },
                    onNewFolder = { showNewFileDialog = true },
                    onDeleteFile = onDeleteFile,
                )
            }
        }
    }

    if (showConsoleSheet) {
        ModalBottomSheet(onDismissRequest = { showConsoleSheet = false }) {
            Box(modifier = Modifier.height(380.dp)) {
                BuildConsolePane(
                    liveLog = liveBuildLog,
                    buildResult = lastBuildResult,
                    onDiagnosticClick = { file, _ ->
                        val match = files.firstOrNull { it.name == file || it.relativePath.endsWith(file) }
                        if (match != null) {
                            onOpenTab(match.relativePath)
                            showConsoleSheet = false
                        }
                    },
                )
            }
        }
    }

    showNewFileDialog?.let { isDir ->
        var pathInput by remember { mutableStateOf(if (isDir) "src" else "helpers.h") }
        AlertDialog(
            onDismissRequest = { showNewFileDialog = null },
            title = { Text(if (isDir) "New Folder" else "New Source / Header File") },
            text = {
                OutlinedTextField(
                    value = pathInput,
                    onValueChange = { pathInput = it },
                    label = { Text("Relative Path (e.g. sensor.cpp, include/cfg.h)") },
                    singleLine = true,
                )
            },
            confirmButton = {
                Button(onClick = {
                    onCreateFileOrFolder(pathInput, isDir)
                    showNewFileDialog = null
                }) {
                    Text("Create")
                }
            },
            dismissButton = {
                TextButton(onClick = { showNewFileDialog = null }) { Text("Cancel") }
            },
        )
    }
}

@Composable
private fun CodeEditorPane(
    tab: EditorTab?,
    settings: IdeSettings,
    onUpdateCode: (String, Int) -> Unit,
    onToggleFold: (Int) -> Unit,
) {
    if (tab == null) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("Select a file from the explorer to edit.")
        }
        return
    }

    val dark = settings.darkTheme
    val editorBg = if (dark) SyntaxColorsDark.EditorBg else SyntaxColorsLight.EditorBg
    val gutterBg = if (dark) SyntaxColorsDark.GutterBg else SyntaxColorsLight.GutterBg
    val plainColor = if (dark) SyntaxColorsDark.Plain else SyntaxColorsLight.Plain
    val commentColor = if (dark) SyntaxColorsDark.Comment else SyntaxColorsLight.Comment

    val (highlighted, folds) = remember(tab.content, dark) {
        CodeEditorEngine.highlightCode(tab.content, dark)
    }
    val matchingBracket = remember(tab.content, tab.cursorOffset) {
        CodeEditorEngine.findMatchingBracketIndex(tab.content, tab.cursorOffset)
    }
    val suggestions = remember(tab.content, tab.cursorOffset) {
        CodeEditorEngine.suggestCompletions(tab.content, tab.cursorOffset)
    }

    val visualTransformation = remember(highlighted) {
        VisualTransformation {
            TransformedText(highlighted, OffsetMapping.Identity)
        }
    }

    var textFieldValue by remember(tab.relativePath, tab.content) {
        mutableStateOf(TextFieldValue(tab.content, TextRange(tab.cursorOffset.coerceIn(0, tab.content.length))))
    }

    Column(modifier = Modifier.fillMaxSize().background(editorBg)) {
        // Autocomplete + Fold Quick Strip
        if (suggestions.isNotEmpty() || folds.isNotEmpty() || matchingBracket != null) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState())
                    .background(gutterBg)
                    .padding(horizontal = 8.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (matchingBracket != null) {
                    val matchLine = tab.content.substring(0, matchingBracket).count { it == '\n' } + 1
                    Text(
                        text = "Match L$matchLine",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.secondary,
                    )
                }
                if (folds.isNotEmpty()) {
                    Icon(
                        Icons.Default.UnfoldLess,
                        contentDescription = "Code fold blocks",
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    folds.take(5).forEach { f ->
                        val collapsed = f.startLine in tab.collapsedFoldStartLines
                        AssistChip(
                            onClick = { onToggleFold(f.startLine) },
                            label = { Text("${if (collapsed) "+" else "-"} L${f.startLine + 1}..${f.endLine + 1}") },
                        )
                    }
                }
                suggestions.forEach { comp ->
                    AssistChip(
                        onClick = {
                            val cur = textFieldValue.selection.start.coerceIn(0, tab.content.length)
                            var start = cur
                            while (start > 0 && (tab.content[start - 1].isLetterOrDigit() || tab.content[start - 1] in "_.#")) {
                                start--
                            }
                            val replaced = tab.content.substring(0, start) + comp + tab.content.substring(cur)
                            val nextCursor = start + comp.length
                            textFieldValue = TextFieldValue(replaced, TextRange(nextCursor))
                            onUpdateCode(replaced, nextCursor)
                        },
                        label = { Text(comp, fontFamily = MonoFontFamily) },
                    )
                }
            }
        }

        val lines = remember(tab.content) { tab.content.split('\n') }
        val scrollV = rememberScrollState()
        val scrollH = rememberScrollState()
        val fontSize = settings.editorFontSizeSp.sp
        val lineHeight = (settings.editorFontSizeSp + 6).sp

        Row(
            modifier = Modifier
                .weight(1f)
                .verticalScroll(scrollV),
        ) {
            if (settings.showLineNumbers) {
                Column(
                    modifier = Modifier
                        .background(gutterBg)
                        .padding(horizontal = 8.dp, vertical = 10.dp),
                    horizontalAlignment = Alignment.End,
                ) {
                    lines.forEachIndexed { idx, _ ->
                        Text(
                            text = "${idx + 1}",
                            style = TextStyle(
                                fontFamily = MonoFontFamily,
                                fontSize = fontSize,
                                lineHeight = lineHeight,
                                color = commentColor,
                            ),
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .horizontalScroll(scrollH)
                    .padding(10.dp),
            ) {
                BasicTextField(
                    value = textFieldValue,
                    onValueChange = { nextVal ->
                        textFieldValue = nextVal
                        onUpdateCode(nextVal.text, nextVal.selection.start)
                    },
                    textStyle = TextStyle(
                        fontFamily = MonoFontFamily,
                        fontSize = fontSize,
                        lineHeight = lineHeight,
                        color = plainColor,
                    ),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    visualTransformation = visualTransformation,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("code_editor_textfield"),
                )
            }
        }
    }
}

@Composable
private fun FileExplorerPane(
    projectName: String,
    files: List<ProjectFileItem>,
    activeFile: String?,
    onSelectFile: (String) -> Unit,
    onNewFile: () -> Unit,
    onNewFolder: () -> Unit,
    onDeleteFile: (String) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = projectName,
                style = MaterialTheme.typography.titleSmall,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row {
                IconButton(onClick = onNewFile, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.Add, contentDescription = "New File", modifier = Modifier.size(18.dp))
                }
                IconButton(onClick = onNewFolder, modifier = Modifier.size(36.dp)) {
                    Icon(Icons.Default.CreateNewFolder, contentDescription = "New Folder", modifier = Modifier.size(18.dp))
                }
            }
        }
        HorizontalDivider()
        LazyColumn(modifier = Modifier.weight(1f)) {
            items(files, key = { it.relativePath }) { item ->
                val selected = item.relativePath == activeFile
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable(enabled = !item.isDirectory) { onSelectFile(item.relativePath) }
                        .background(
                            if (selected) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
                            else MaterialTheme.colorScheme.surface.copy(alpha = 0f),
                        )
                        .padding(horizontal = 8.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(
                        if (item.isDirectory) Icons.Default.Folder else Icons.Default.Description,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                        tint = if (item.isDirectory) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        text = item.relativePath,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    IconButton(
                        onClick = { onDeleteFile(item.relativePath) },
                        modifier = Modifier.size(28.dp),
                    ) {
                        Icon(Icons.Default.Delete, contentDescription = "Delete file", modifier = Modifier.size(14.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun BuildConsolePane(
    liveLog: String,
    buildResult: BuildResult?,
    onDiagnosticClick: (String, Int) -> Unit,
) {
    Column(modifier = Modifier.fillMaxSize().padding(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("Build Output & Diagnostics", style = MaterialTheme.typography.titleSmall)
            if (buildResult != null) {
                Text(
                    text = if (buildResult.success) "SUCCEEDED (${buildResult.durationMs} ms)"
                    else "FAILED (exit ${buildResult.exitCode}, ${buildResult.durationMs} ms)",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (buildResult.success) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.error,
                )
            }
        }
        Spacer(Modifier.height(6.dp))

        if (buildResult != null && buildResult.diagnostics.isNotEmpty()) {
            LazyColumn(modifier = Modifier.height(72.dp)) {
                items(buildResult.diagnostics) { diag ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable { onDiagnosticClick(diag.file, diag.line) }
                            .padding(vertical = 3.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (diag.severity == DiagnosticSeverity.ERROR) Icons.Default.Error else Icons.Default.Warning,
                            contentDescription = null,
                            modifier = Modifier.size(14.dp),
                            tint = if (diag.severity == DiagnosticSeverity.ERROR) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.tertiary,
                        )
                        Spacer(Modifier.width(6.dp))
                        Text(
                            text = "${diag.file}:${diag.line}: ${diag.message}",
                            style = MaterialTheme.typography.bodySmall,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
            HorizontalDivider(modifier = Modifier.padding(vertical = 4.dp))
        }

        val consoleScroll = rememberScrollState()
        Text(
            text = liveLog.ifBlank { "Press Compile to run the local ARDROID build pipeline." },
            style = TextStyle(
                fontFamily = MonoFontFamily,
                fontSize = 11.sp,
                lineHeight = 16.sp,
                color = MaterialTheme.colorScheme.onSurface,
            ),
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .verticalScroll(consoleScroll)
                .testTag("build_console_output"),
        )
    }
}

@Composable
private fun SearchReplaceBar(
    source: String,
    onReplaceAll: (String, String) -> Unit,
    onJumpToOffset: (Int) -> Unit,
) {
    var findQuery by remember { mutableStateOf("") }
    var replaceQuery by remember { mutableStateOf("") }
    val matches = remember(source, findQuery) { CodeEditorEngine.findMatches(source, findQuery) }

    Surface(color = MaterialTheme.colorScheme.surfaceVariant, modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = findQuery,
                onValueChange = { findQuery = it },
                label = { Text("Find (${matches.size})") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            OutlinedTextField(
                value = replaceQuery,
                onValueChange = { replaceQuery = it },
                label = { Text("Replace") },
                singleLine = true,
                modifier = Modifier.weight(1f),
            )
            IconButton(
                onClick = { matches.firstOrNull()?.let { onJumpToOffset(it.start) } },
                enabled = matches.isNotEmpty(),
            ) {
                Icon(Icons.Default.PlayArrow, contentDescription = "Find next")
            }
            TextButton(onClick = { onReplaceAll(findQuery, replaceQuery) }, enabled = matches.isNotEmpty()) {
                Text("Replace")
            }
        }
    }
}
