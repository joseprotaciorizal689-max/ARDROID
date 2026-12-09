package com.example.ardroid.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.BuildConfig
import com.example.ardroid.boardmanager.BoardRepository
import com.example.ardroid.compiler.CompilerEngine
import com.example.ardroid.core.model.BoardPackageInfo
import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.BuildResult
import com.example.ardroid.core.model.LibraryInfo
import com.example.ardroid.core.model.OfflineComponentStatus
import com.example.ardroid.core.model.OfflineSetupReport
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ProjectBuildSystem
import com.example.ardroid.core.model.ProjectFileItem
import com.example.ardroid.core.model.SerialMessage
import com.example.ardroid.core.model.StorageSummary
import com.example.ardroid.core.model.ToolchainInfo
import com.example.ardroid.core.model.UsbDeviceEntry
import com.example.ardroid.editor.CodeEditorEngine
import com.example.ardroid.editor.EditorTab
import com.example.ardroid.librarymanager.LibraryRepository
import com.example.ardroid.project.ProjectManager
import com.example.ardroid.serialmonitor.SerialMonitorManager
import com.example.ardroid.storage.ArdroidDatabase
import com.example.ardroid.storage.IdeSettings
import com.example.ardroid.storage.InstalledLibraryEntity
import com.example.ardroid.storage.ProjectEntity
import com.example.ardroid.storage.SettingsRepository
import com.example.ardroid.storage.WorkspaceStorageManager
import com.example.ardroid.toolchain.Api36ExecutionPocReport
import com.example.ardroid.toolchain.EnvironmentCapabilityReport
import com.example.ardroid.toolchain.OfflineBootstrapManager
import com.example.ardroid.toolchain.ToolchainManager
import com.example.ardroid.uploader.FirmwareUploader
import com.example.ardroid.uploader.UploadResult
import com.example.ardroid.usb.UsbSerialManager
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

class ArdroidViewModel(application: Application) : AndroidViewModel(application) {

    private val db = ArdroidDatabase.getInstance(application)
    val storage = WorkspaceStorageManager(application)
    val settingsRepo = SettingsRepository(application)
    val projectManager = ProjectManager(db.projectDao(), storage)
    val boardRepo = BoardRepository(db.installedPackageDao(), storage)
    val libraryRepo = LibraryRepository(db.installedLibraryDao(), storage)
    val toolchainManager = ToolchainManager(application, db.installedToolchainDao(), storage)
    val offlineBootstrapManager = OfflineBootstrapManager(
        context = application,
        storage = storage,
        toolchainManager = toolchainManager,
        boardRepository = boardRepo,
        installedPackageDao = db.installedPackageDao(),
        installedToolchainDao = db.installedToolchainDao(),
    )
    private val jsonCodec = Json { ignoreUnknownKeys = true }
    val compilerEngine = CompilerEngine(
        storage = storage,
        boardRepository = boardRepo,
        libraryRepository = libraryRepo,
        installedLibraryDao = db.installedLibraryDao(),
        toolchainManager = toolchainManager,
        buildRecordDao = db.buildRecordDao(),
    )
    val usbManager = UsbSerialManager(application)
    val uploader = FirmwareUploader(application, usbManager)
    val serialMonitor = SerialMonitorManager(usbManager)

    val settings: StateFlow<IdeSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), IdeSettings())

    val projects: StateFlow<List<ProjectEntity>> = projectManager.projectsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val installedLibraries: StateFlow<List<InstalledLibraryEntity>> = libraryRepo.installedLibrariesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val boardPackages: StateFlow<List<BoardPackageInfo>> = boardRepo.packagesFlow
    val boards: StateFlow<List<BoardSpec>> = boardRepo.boardsFlow
    val esp32MissingChipLibs: StateFlow<List<String>> = boardRepo.esp32MissingChipLibsFlow
    val librarySearchResults: StateFlow<List<LibraryInfo>> = libraryRepo.searchResultsFlow
    val gitHubResults: StateFlow<List<LibraryInfo>> = libraryRepo.gitHubResultsFlow
    val libraryIndexCached: StateFlow<Boolean> = libraryRepo.indexCachedFlow
    val toolchains: StateFlow<List<ToolchainInfo>> = toolchainManager.toolchainsFlow
    val capabilityReport: StateFlow<EnvironmentCapabilityReport?> = toolchainManager.capabilityReportFlow
    val usbDevices: StateFlow<List<UsbDeviceEntry>> = usbManager.devicesFlow
    val selectedUsbDeviceId: StateFlow<Int?> = usbManager.selectedDeviceIdFlow
    val serialMessages: StateFlow<List<SerialMessage>> = serialMonitor.messagesFlow
    val serialConnected: StateFlow<Boolean> = serialMonitor.connectedFlow
    val serialPaused: StateFlow<Boolean> = serialMonitor.pausedFlow
    val serialStatus: StateFlow<String?> = serialMonitor.statusMessageFlow

    private val _isOnline = MutableStateFlow(storage.isOnline())
    val isOnline: StateFlow<Boolean> = _isOnline.asStateFlow()

    private val _activeProject = MutableStateFlow<ProjectEntity?>(null)
    val activeProject: StateFlow<ProjectEntity?> = _activeProject.asStateFlow()

    private val _projectFiles = MutableStateFlow<List<ProjectFileItem>>(emptyList())
    val projectFiles: StateFlow<List<ProjectFileItem>> = _projectFiles.asStateFlow()

    private val _openTabs = MutableStateFlow<List<EditorTab>>(emptyList())
    val openTabs: StateFlow<List<EditorTab>> = _openTabs.asStateFlow()

    private val _activeTabPath = MutableStateFlow<String?>(null)
    val activeTabPath: StateFlow<String?> = _activeTabPath.asStateFlow()

    private val _isBuilding = MutableStateFlow(false)
    val isBuilding: StateFlow<Boolean> = _isBuilding.asStateFlow()

    private val _liveBuildLog = MutableStateFlow("")
    val liveBuildLog: StateFlow<String> = _liveBuildLog.asStateFlow()

    private val _lastBuildResult = MutableStateFlow<BuildResult?>(null)
    val lastBuildResult: StateFlow<BuildResult?> = _lastBuildResult.asStateFlow()

    private val _isUploading = MutableStateFlow(false)
    val isUploading: StateFlow<Boolean> = _isUploading.asStateFlow()

    private val _uploadProgress = MutableStateFlow(0f)
    val uploadProgress: StateFlow<Float> = _uploadProgress.asStateFlow()

    private val _lastUploadResult = MutableStateFlow<UploadResult?>(null)
    val lastUploadResult: StateFlow<UploadResult?> = _lastUploadResult.asStateFlow()

    private val _packageTaskStatus = MutableStateFlow<String?>(null)
    val packageTaskStatus: StateFlow<String?> = _packageTaskStatus.asStateFlow()

    private val _packageTaskProgress = MutableStateFlow<Float?>(null)
    val packageTaskProgress: StateFlow<Float?> = _packageTaskProgress.asStateFlow()

    private val _storageSummary = MutableStateFlow<StorageSummary?>(null)
    val storageSummary: StateFlow<StorageSummary?> = _storageSummary.asStateFlow()

    private val _snackbarMessage = MutableStateFlow<String?>(null)
    val snackbarMessage: StateFlow<String?> = _snackbarMessage.asStateFlow()

    private val _api36PocReport = MutableStateFlow<Api36ExecutionPocReport?>(null)
    val api36PocReport: StateFlow<Api36ExecutionPocReport?> = _api36PocReport.asStateFlow()

    private val _isRunningPoc = MutableStateFlow(false)
    val isRunningPoc: StateFlow<Boolean> = _isRunningPoc.asStateFlow()

    private val _isRunningOfflineSetup = MutableStateFlow(false)
    val isRunningOfflineSetup: StateFlow<Boolean> = _isRunningOfflineSetup.asStateFlow()

    private val _offlineSetupProgress = MutableStateFlow(0f)
    val offlineSetupProgress: StateFlow<Float> = _offlineSetupProgress.asStateFlow()

    private val _offlineSetupStatusText = MutableStateFlow("")
    val offlineSetupStatusText: StateFlow<String> = _offlineSetupStatusText.asStateFlow()

    private val _offlineSetupReport = MutableStateFlow<OfflineSetupReport?>(null)
    val offlineSetupReport: StateFlow<OfflineSetupReport?> = _offlineSetupReport.asStateFlow()

    private val _showOfflineSetupDialog = MutableStateFlow(false)
    val showOfflineSetupDialog: StateFlow<Boolean> = _showOfflineSetupDialog.asStateFlow()

    private var buildJob: Job? = null

    init {
        usbManager.register()
        serialMonitor.attachLifecycleScope(viewModelScope)
        viewModelScope.launch {
            projectManager.ensureStarterProjectsIfEmpty()
            boardRepo.loadCachedIndexesAndInstalledBoards()
            libraryRepo.initialize()
            val curSettings = settingsRepo.settingsFlow.first()
            if (curSettings.lastOfflineReportJson.isNotBlank()) {
                _offlineSetupReport.value = runCatching {
                    jsonCodec.decodeFromString<OfflineSetupReport>(curSettings.lastOfflineReportJson)
                }.getOrNull()
            }

            if (curSettings.offlineSetupVersionCode != BuildConfig.VERSION_CODE) {
                executeOfflineSetup(
                    customToolchainDir = curSettings.customToolchainDir,
                    forceReextract = false,
                    openDialog = true,
                )
            } else {
                toolchainManager.refreshToolchainInventory(
                    boardRepo.indexToolchainsFlow.value,
                    curSettings.customToolchainDir,
                    curSettings.verifiedToolchains,
                )
                refreshStorageSummary()
            }

            val allProjects = projectManager.projectsFlow.first()
            val target = allProjects.firstOrNull { it.id == curSettings.lastProjectId } ?: allProjects.firstOrNull()
            if (target != null) {
                openProject(target)
            }
        }
    }

    fun openOfflineSetupDialog() {
        _showOfflineSetupDialog.value = true
    }

    fun dismissOfflineSetupDialog() {
        if (!_isRunningOfflineSetup.value) {
            _showOfflineSetupDialog.value = false
        }
    }

    fun reRunOfflineSetup(forceReextract: Boolean = true) {
        if (_isRunningOfflineSetup.value) return
        viewModelScope.launch {
            val curSettings = settingsRepo.settingsFlow.first()
            executeOfflineSetup(
                customToolchainDir = curSettings.customToolchainDir,
                forceReextract = forceReextract,
                openDialog = true,
            )
        }
    }

    private suspend fun executeOfflineSetup(
        customToolchainDir: String,
        forceReextract: Boolean,
        openDialog: Boolean,
    ) {
        if (openDialog) _showOfflineSetupDialog.value = true
        _isRunningOfflineSetup.value = true
        _offlineSetupProgress.value = 0.02f
        _offlineSetupStatusText.value = "Starting offline bundle verification..."
        runCatching {
            offlineBootstrapManager.runFirstLaunchSetup(
                customToolchainDir = customToolchainDir,
                forceReextract = forceReextract,
            ) { pct, msg ->
                _offlineSetupProgress.value = pct
                _offlineSetupStatusText.value = msg
            }
        }.onSuccess { report ->
            _offlineSetupReport.value = report
            report.components.filter { it.smokeTestPassed }.forEach { comp ->
                val tcId = when (comp.targetId) {
                    "avr" -> if (comp.status == OfflineComponentStatus.VERIFIED_READY) "arduino:avr-gcc" else "ardroid:builtin-avrcc"
                    "esp32", "esp32s2", "esp32s3" -> "esp32:xtensa-esp32-elf-gcc"
                    "esp32c3", "esp32c6" -> "esp32:riscv32-esp-elf-gcc"
                    "rp2040", "rp2350" -> if (comp.status == OfflineComponentStatus.VERIFIED_READY) "rp2040:arm-none-eabi-gcc" else "ardroid:builtin-avrcc"
                    else -> null
                }
                if (tcId != null && comp.smokeTestSummary.isNotBlank()) {
                    settingsRepo.recordVerifiedToolchainCompilation(tcId, comp.smokeTestSummary)
                }
            }
            val encoded = runCatching { jsonCodec.encodeToString(report) }.getOrDefault("")
            settingsRepo.recordOfflineSetupState(BuildConfig.VERSION_CODE, report.completedAtMs, encoded)

            val updatedSettings = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                updatedSettings.customToolchainDir,
                updatedSettings.verifiedToolchains,
            )
            refreshStorageSummary()
        }.onFailure { err ->
            _offlineSetupStatusText.value = "Offline setup error: ${err.message}"
            _snackbarMessage.value = "Offline setup failed: ${err.message}"
        }
        _isRunningOfflineSetup.value = false
    }

    override fun onCleared() {
        super.onCleared()
        serialMonitor.disconnect()
        usbManager.unregister()
    }

    fun refreshConnectivity() {
        _isOnline.value = storage.isOnline()
    }

    fun clearSnackbar() {
        _snackbarMessage.value = null
    }

    fun notifyMessage(msg: String) {
        _snackbarMessage.value = msg
    }

    fun refreshStorageSummary() {
        viewModelScope.launch {
            _storageSummary.value = storage.computeStorageSummary()
        }
    }

    // --- Project Management ---

    fun openProject(project: ProjectEntity) {
        viewModelScope.launch {
            _activeProject.value = project
            settingsRepo.setLastProjectId(project.id)
            val files = projectManager.listProjectFiles(project)
            _projectFiles.value = files
            val defaultFile = files.firstOrNull { it.relativePath == project.activeFileRelativePath && !it.isDirectory }
                ?: files.firstOrNull { !it.isDirectory }
            _openTabs.value = emptyList()
            _activeTabPath.value = null
            if (defaultFile != null) {
                openFileTab(defaultFile.relativePath)
            }
        }
    }

    fun createProject(
        name: String,
        family: PlatformFamily,
        buildSystem: ProjectBuildSystem,
        boardId: String,
    ) {
        viewModelScope.launch {
            val created = projectManager.createProject(name, family, buildSystem, boardId)
            openProject(created)
            refreshStorageSummary()
            _snackbarMessage.value = "Created ${created.name}"
        }
    }

    fun renameProject(project: ProjectEntity, newName: String) {
        viewModelScope.launch {
            val updated = projectManager.renameProject(project, newName)
            if (_activeProject.value?.id == project.id) _activeProject.value = updated
            _snackbarMessage.value = "Renamed to ${updated.name}"
        }
    }

    fun duplicateProject(project: ProjectEntity) {
        viewModelScope.launch {
            val copy = projectManager.duplicateProject(project)
            openProject(copy)
            refreshStorageSummary()
            _snackbarMessage.value = "Duplicated as ${copy.name}"
        }
    }

    fun deleteProject(project: ProjectEntity) {
        viewModelScope.launch {
            projectManager.deleteProject(project)
            if (_activeProject.value?.id == project.id) {
                val next = projectManager.projectsFlow.first().firstOrNull()
                if (next != null) openProject(next)
                else {
                    _activeProject.value = null
                    _projectFiles.value = emptyList()
                    _openTabs.value = emptyList()
                    _activeTabPath.value = null
                }
            }
            refreshStorageSummary()
            _snackbarMessage.value = "Deleted ${project.name}"
        }
    }

    fun selectProjectBoard(board: BoardSpec) {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            val updated = projectManager.updateTargetBoard(proj, board.id, board.family)
            _activeProject.value = updated
            _snackbarMessage.value = "Target board: ${board.name}"
        }
    }

    fun exportActiveProject(uri: Uri) {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            runCatching {
                getApplication<Application>().contentResolver.openOutputStream(uri)?.use { out ->
                    projectManager.exportProjectZip(proj, out)
                } ?: error("Cannot open destination URI")
            }.onSuccess {
                _snackbarMessage.value = "Exported ${proj.name}.zip"
            }.onFailure {
                _snackbarMessage.value = "Export failed: ${it.message}"
            }
        }
    }

    fun importProjectFromZip(name: String, uri: Uri) {
        viewModelScope.launch {
            runCatching {
                getApplication<Application>().contentResolver.openInputStream(uri)?.use { input ->
                    projectManager.importProjectZip(name, input)
                } ?: error("Cannot open source ZIP")
            }.onSuccess { imported ->
                openProject(imported)
                refreshStorageSummary()
                _snackbarMessage.value = "Imported ${imported.name}"
            }.onFailure {
                _snackbarMessage.value = "Import failed: ${it.message}"
            }
        }
    }

    // --- Editor & File Operations ---

    fun openFileTab(relativePath: String) {
        val proj = _activeProject.value ?: return
        val existing = _openTabs.value.firstOrNull { it.relativePath == relativePath }
        if (existing != null) {
            _activeTabPath.value = relativePath
            return
        }
        viewModelScope.launch {
            val text = projectManager.readFile(proj, relativePath)
            val tab = EditorTab(
                relativePath = relativePath,
                fileName = relativePath.substringAfterLast('/'),
                content = text,
                isDirty = false,
            )
            _openTabs.value = _openTabs.value + tab
            _activeTabPath.value = relativePath
        }
    }

    fun closeFileTab(relativePath: String) {
        val current = _openTabs.value
        val tab = current.firstOrNull { it.relativePath == relativePath }
        if (tab != null && tab.isDirty) {
            saveTab(tab)
        }
        val remaining = current.filterNot { it.relativePath == relativePath }
        _openTabs.value = remaining
        if (_activeTabPath.value == relativePath) {
            _activeTabPath.value = remaining.lastOrNull()?.relativePath
        }
    }

    fun updateActiveTabContent(newContent: String, newCursorOffset: Int) {
        val activePath = _activeTabPath.value ?: return
        val tabs = _openTabs.value.toMutableList()
        val idx = tabs.indexOfFirst { it.relativePath == activePath }
        if (idx < 0) return
        val old = tabs[idx]
        if (old.content == newContent) {
            tabs[idx] = old.copy(cursorOffset = newCursorOffset)
            _openTabs.value = tabs
            return
        }

        val curSettings = settings.value
        var finalText = newContent
        var finalCursor = newCursorOffset
        if (curSettings.autoIndent) {
            CodeEditorEngine.applyAutoIndentOnNewline(old.content, newContent, newCursorOffset, curSettings.tabSize)?.let {
                finalText = it.first
                finalCursor = it.second
            }
        }

        val undo = (old.undoStack + old.content).takeLast(40)
        tabs[idx] = old.copy(
            content = finalText,
            isDirty = true,
            cursorOffset = finalCursor,
            undoStack = undo,
            redoStack = emptyList(),
        )
        _openTabs.value = tabs

        if (curSettings.autoSave) {
            saveTab(tabs[idx])
        }
    }

    fun undoActiveTab() {
        val activePath = _activeTabPath.value ?: return
        val tabs = _openTabs.value.toMutableList()
        val idx = tabs.indexOfFirst { it.relativePath == activePath }
        if (idx < 0) return
        val tab = tabs[idx]
        val prev = tab.undoStack.lastOrNull() ?: return
        tabs[idx] = tab.copy(
            content = prev,
            isDirty = true,
            undoStack = tab.undoStack.dropLast(1),
            redoStack = (tab.redoStack + tab.content).takeLast(40),
        )
        _openTabs.value = tabs
        if (settings.value.autoSave) saveTab(tabs[idx])
    }

    fun redoActiveTab() {
        val activePath = _activeTabPath.value ?: return
        val tabs = _openTabs.value.toMutableList()
        val idx = tabs.indexOfFirst { it.relativePath == activePath }
        if (idx < 0) return
        val tab = tabs[idx]
        val next = tab.redoStack.lastOrNull() ?: return
        tabs[idx] = tab.copy(
            content = next,
            isDirty = true,
            undoStack = (tab.undoStack + tab.content).takeLast(40),
            redoStack = tab.redoStack.dropLast(1),
        )
        _openTabs.value = tabs
        if (settings.value.autoSave) saveTab(tabs[idx])
    }

    fun toggleFoldLine(startLine: Int) {
        val activePath = _activeTabPath.value ?: return
        val tabs = _openTabs.value.toMutableList()
        val idx = tabs.indexOfFirst { it.relativePath == activePath }
        if (idx < 0) return
        val tab = tabs[idx]
        val nextFolds = if (startLine in tab.collapsedFoldStartLines) {
            tab.collapsedFoldStartLines - startLine
        } else {
            tab.collapsedFoldStartLines + startLine
        }
        tabs[idx] = tab.copy(collapsedFoldStartLines = nextFolds)
        _openTabs.value = tabs
    }

    fun saveAllOpenTabs() {
        _openTabs.value.filter { it.isDirty }.forEach { saveTab(it) }
    }

    private fun saveTab(tab: EditorTab) {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            projectManager.writeFile(proj, tab.relativePath, tab.content)
            _openTabs.value = _openTabs.value.map {
                if (it.relativePath == tab.relativePath) it.copy(isDirty = false) else it
            }
            _projectFiles.value = projectManager.listProjectFiles(proj)
        }
    }

    fun createFileOrFolder(relativePath: String, isDirectory: Boolean) {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            val defaultContent = if (!isDirectory && relativePath.endsWith(".h") || relativePath.endsWith(".hpp")) {
                "#pragma once\n\n"
            } else ""
            projectManager.createFileOrFolder(proj, relativePath, isDirectory, defaultContent)
            _projectFiles.value = projectManager.listProjectFiles(proj)
            if (!isDirectory) openFileTab(relativePath.trimStart('/'))
        }
    }

    fun deleteProjectFile(relativePath: String) {
        val proj = _activeProject.value ?: return
        viewModelScope.launch {
            projectManager.deleteFile(proj, relativePath)
            _openTabs.value = _openTabs.value.filterNot { it.relativePath == relativePath }
            if (_activeTabPath.value == relativePath) {
                _activeTabPath.value = _openTabs.value.lastOrNull()?.relativePath
            }
            _projectFiles.value = projectManager.listProjectFiles(proj)
        }
    }

    // --- Compilation & Upload ---

    fun startBuild() {
        val proj = _activeProject.value ?: return
        val board = boardRepo.getBoardById(proj.targetBoardId) ?: boards.value.firstOrNull() ?: return
        if (_isBuilding.value) return

        saveAllOpenTabs()
        _isBuilding.value = true
        _liveBuildLog.value = ""
        _lastBuildResult.value = null

        buildJob = viewModelScope.launch {
            val result = compilerEngine.compileProject(
                project = proj,
                board = board,
                customToolchainDir = settings.value.customToolchainDir,
            ) { line ->
                _liveBuildLog.value = _liveBuildLog.value + line + "\n"
            }
            _lastBuildResult.value = result
            _isBuilding.value = false
            if (result.success && result.verifiedToolchainId != null && result.verifiedCompilationSummary != null) {
                settingsRepo.recordVerifiedToolchainCompilation(
                    result.verifiedToolchainId,
                    result.verifiedCompilationSummary,
                )
                result.verifiedDependencyIds.forEach { depId ->
                    settingsRepo.recordVerifiedToolchainCompilation(depId, result.verifiedCompilationSummary)
                }
            }
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            refreshStorageSummary()
        }
    }

    fun stopBuild() {
        compilerEngine.cancelCurrentBuild()
        buildJob?.cancel()
        _isBuilding.value = false
        _liveBuildLog.value += "\n[STOPPED] Compilation aborted.\n"
    }

    fun uploadLastBuild(picoMountTreeUri: Uri? = null) {
        val proj = _activeProject.value ?: return
        val board = boardRepo.getBoardById(proj.targetBoardId) ?: return
        val validArtifacts = _lastBuildResult.value?.artifacts?.filter { it.isValid }.orEmpty()
        val artifact = validArtifacts.firstOrNull { it.format in setOf("IHEX", "BIN", "UF2") }
            ?: validArtifacts.firstOrNull()
        if (artifact == null) {
            _snackbarMessage.value = "No valid compiled firmware artifact (.hex/.bin/.uf2) ready to upload."
            return
        }
        if (_isUploading.value) return
        _isUploading.value = true
        _uploadProgress.value = 0f

        viewModelScope.launch {
            val res = uploader.uploadFirmware(
                board = board,
                artifact = artifact,
                deviceId = selectedUsbDeviceId.value,
                picoMountTreeUri = picoMountTreeUri,
            ) { pct, msg ->
                _uploadProgress.value = pct
                _liveBuildLog.value += "[UPLOAD] $msg\n"
            }
            _lastUploadResult.value = res
            _isUploading.value = false
            _snackbarMessage.value = res.message
        }
    }

    // --- Board, Library, Toolchain Managers ---

    fun syncBoardIndexes() {
        refreshConnectivity()
        viewModelScope.launch {
            _packageTaskProgress.value = 0.1f
            val res = boardRepo.refreshRemoteIndexes { status ->
                _packageTaskStatus.value = status
            }
            _packageTaskProgress.value = null
            _packageTaskStatus.value = null
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            res.onSuccess { count ->
                _snackbarMessage.value = "Refreshed $count board package index(es)"
            }.onFailure { err ->
                _snackbarMessage.value = err.message ?: "Index refresh failed"
            }
        }
    }

    fun installBoardPackage(
        pkg: BoardPackageInfo,
        selectedVersion: com.example.ardroid.core.model.BoardPackageVersion? = null,
    ) {
        refreshConnectivity()
        viewModelScope.launch {
            val res = boardRepo.installOrUpdatePackage(pkg, selectedVersion) { pct, msg ->
                _packageTaskProgress.value = pct
                _packageTaskStatus.value = msg
            }
            _packageTaskProgress.value = null
            _packageTaskStatus.value = null
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            refreshStorageSummary()
            res.onSuccess {
                _snackbarMessage.value = "Installed ${pkg.name} v${it.version}"
            }.onFailure {
                _snackbarMessage.value = it.message ?: "Install failed"
            }
        }
    }

    fun installMissingEsp32SdkLibs() {
        refreshConnectivity()
        viewModelScope.launch {
            val res = boardRepo.installMissingEsp32ChipLibs { pct, msg ->
                _packageTaskProgress.value = pct
                _packageTaskStatus.value = msg
            }
            _packageTaskProgress.value = null
            _packageTaskStatus.value = null
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            refreshStorageSummary()
            res.onSuccess { count ->
                _snackbarMessage.value = if (count > 0) {
                    "Installed $count ESP32 SDK library package(s)"
                } else {
                    "All ESP32 SDK libraries are already installed"
                }
            }.onFailure {
                _snackbarMessage.value = it.message ?: "ESP32 SDK libs install failed"
            }
        }
    }

    fun removeBoardPackage(packageId: String) {
        viewModelScope.launch {
            boardRepo.removePackage(packageId)
            if (packageId == "esp32:esp32") {
                settingsRepo.clearVerifiedToolchainCompilation("esp32:esp32s3-libs")
                settingsRepo.clearVerifiedToolchainCompilation("esp32:xtensa-esp32-elf-gcc")
            }
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            refreshStorageSummary()
            _snackbarMessage.value = "Removed package $packageId"
        }
    }

    fun syncLibraryIndex() {
        refreshConnectivity()
        viewModelScope.launch {
            _packageTaskProgress.value = 0.2f
            val res = libraryRepo.syncArduinoLibraryIndex { msg ->
                _packageTaskStatus.value = msg
            }
            _packageTaskProgress.value = null
            _packageTaskStatus.value = null
            res.onSuccess { count ->
                _snackbarMessage.value = "Indexed $count Arduino libraries offline"
            }.onFailure {
                _snackbarMessage.value = it.message ?: "Library index sync failed"
            }
        }
    }

    fun searchLibraries(query: String) {
        viewModelScope.launch {
            libraryRepo.searchLocalIndex(query)
        }
    }

    fun searchGitHubLibraries(query: String) {
        refreshConnectivity()
        viewModelScope.launch {
            _packageTaskStatus.value = "Searching GitHub..."
            val res = libraryRepo.searchGitHubRepositories(query)
            _packageTaskStatus.value = null
            res.onFailure {
                _snackbarMessage.value = it.message ?: "GitHub search failed"
            }
        }
    }

    fun installLibrary(lib: LibraryInfo) {
        refreshConnectivity()
        viewModelScope.launch {
            val res = libraryRepo.installLibrary(lib) { msg ->
                _packageTaskStatus.value = msg
            }
            _packageTaskStatus.value = null
            libraryRepo.searchLocalIndex("")
            refreshStorageSummary()
            res.onSuccess {
                _snackbarMessage.value = "Installed ${it.name} v${it.version}"
            }.onFailure {
                _snackbarMessage.value = it.message ?: "Library install failed"
            }
        }
    }

    fun removeLibrary(lib: InstalledLibraryEntity) {
        viewModelScope.launch {
            libraryRepo.removeLibrary(lib)
            libraryRepo.searchLocalIndex("")
            refreshStorageSummary()
            _snackbarMessage.value = "Removed ${lib.name}"
        }
    }

    fun installToolchain(tc: ToolchainInfo) {
        refreshConnectivity()
        viewModelScope.launch {
            var targetTc = tc
            if (targetTc.downloadUrl.isBlank() && storage.isOnline()) {
                _packageTaskProgress.value = 0.03f
                _packageTaskStatus.value = "Syncing board indexes to resolve download URL..."
                boardRepo.refreshRemoteIndexes { status -> _packageTaskStatus.value = status }
                targetTc = toolchainManager.toolchainsFlow.value.firstOrNull { it.id == tc.id }
                    ?: boardRepo.indexToolchainsFlow.value.firstOrNull {
                        ToolchainManager.canonicalIdFor(it.id) == tc.id
                    } ?: tc
            }
            val res = toolchainManager.installToolchain(targetTc) { pct, msg ->
                _packageTaskProgress.value = pct
                _packageTaskStatus.value = msg
            }
            _packageTaskProgress.value = null
            _packageTaskStatus.value = null
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            refreshStorageSummary()
            res.onSuccess {
                _snackbarMessage.value = "Extracted ${targetTc.name}. ${it.probeDiagnostic}"
            }.onFailure {
                _snackbarMessage.value = it.message ?: "Toolchain install failed"
            }
        }
    }

    fun installBionicSysroot(tc: ToolchainInfo) {
        refreshConnectivity()
        viewModelScope.launch {
            val res = toolchainManager.installBionicSysroot(tc) { pct, msg ->
                _packageTaskProgress.value = pct
                _packageTaskStatus.value = msg
            }
            _packageTaskProgress.value = null
            _packageTaskStatus.value = null
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            refreshStorageSummary()
            res.onSuccess {
                _snackbarMessage.value = "Installed ${it.name}: ${it.probeDiagnostic}"
            }.onFailure {
                _snackbarMessage.value = it.message ?: "Bionic sysroot install failed"
            }
        }
    }

    fun removeToolchain(toolchainId: String) {
        viewModelScope.launch {
            toolchainManager.removeToolchain(toolchainId)
            settingsRepo.clearVerifiedToolchainCompilation(toolchainId)
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            refreshStorageSummary()
            _snackbarMessage.value = "Removed toolchain"
        }
    }

    fun reProbeToolchains() {
        viewModelScope.launch {
            val cur = settingsRepo.settingsFlow.first()
            toolchainManager.refreshToolchainInventory(
                boardRepo.indexToolchainsFlow.value,
                cur.customToolchainDir,
                cur.verifiedToolchains,
            )
            _snackbarMessage.value = "Re-probed local toolchain executables"
        }
    }

    fun runApi36ExecutionPoc() {
        if (_isRunningPoc.value) return
        viewModelScope.launch {
            _isRunningPoc.value = true
            runCatching {
                toolchainManager.runApi36ExecutionPoc(settings.value.customToolchainDir)
            }.onSuccess { report ->
                _api36PocReport.value = report
                val compileCheck = report.checks.firstOrNull { it.id == "subprocess_compile" }
                if (compileCheck?.passed == true) {
                    settingsRepo.recordVerifiedToolchainCompilation(
                        "ardroid:builtin-avrcc",
                        compileCheck.summary,
                    )
                }
                val cur = settingsRepo.settingsFlow.first()
                toolchainManager.refreshToolchainInventory(
                    boardRepo.indexToolchainsFlow.value,
                    cur.customToolchainDir,
                    cur.verifiedToolchains,
                )
                val passedCount = report.checks.count { it.passed }
                _snackbarMessage.value = "API ${report.sdkInt} PoC complete: $passedCount/${report.checks.size} checks passed"
            }.onFailure { err ->
                _snackbarMessage.value = "API PoC failed: ${err.message}"
            }
            _isRunningPoc.value = false
        }
    }

    // --- USB & Serial Monitor ---

    fun refreshUsbDevices() = usbManager.refreshDevices()
    fun selectUsbDevice(deviceId: Int) = usbManager.selectDevice(deviceId)
    fun requestUsbPermission(deviceId: Int) = usbManager.requestPermission(deviceId)

    fun connectSerial(baudRate: Int) {
        val devId = selectedUsbDeviceId.value ?: usbDevices.value.firstOrNull()?.deviceId
        if (devId == null) {
            _snackbarMessage.value = "No USB serial device detected"
            return
        }
        serialMonitor.connect(devId, baudRate, viewModelScope)
    }

    fun disconnectSerial() = serialMonitor.disconnect()
    fun sendSerialText(text: String) = serialMonitor.sendText(text, settings.value.serialSendNewline, viewModelScope)

    // --- Storage Cleanup ---

    fun clearBuildArtifacts() {
        viewModelScope.launch {
            val freed = storage.clearBuildArtifacts()
            refreshStorageSummary()
            _snackbarMessage.value = "Cleared ${WorkspaceStorageManager.formatBytes(freed)} of build artifacts"
        }
    }

    fun clearTempCache() {
        viewModelScope.launch {
            val freed = storage.clearTempCache()
            refreshStorageSummary()
            _snackbarMessage.value = "Cleared ${WorkspaceStorageManager.formatBytes(freed)} of temp cache"
        }
    }
}
