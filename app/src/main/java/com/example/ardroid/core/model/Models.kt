package com.example.ardroid.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class PlatformFamily(val displayName: String, val shortTag: String) {
    ARDUINO_AVR("Arduino AVR", "AVR"),
    ESP32("Espressif ESP32", "ESP32"),
    RP_PICO("Raspberry Pi Pico", "RP2040"),
    RP_PICO2("Raspberry Pi Pico 2", "RP2350"),
}

@Serializable
enum class ProjectBuildSystem(val label: String) {
    ARDUINO_SKETCH("Arduino Sketch (.ino)"),
    ESP_IDF_CMAKE("ESP-IDF (CMake)"),
    PICO_SDK_CMAKE("Pico SDK (CMake)"),
}

@Serializable
data class BoardSpec(
    val id: String,
    val name: String,
    val family: PlatformFamily,
    val packageId: String,
    val architecture: String,
    val mcu: String,
    val cpuFreqMhz: Int,
    val cores: Int,
    val flashKb: Int,
    val ramKb: Int,
    val psramKb: Int = 0,
    val usbSupport: String,
    val uploadProtocol: String,
    val uploadSpeed: Int,
    val buildBoard: String,
    val buildCore: String,
    val buildVariant: String,
    val supportedUploadMethods: List<String>,
    val vendorIds: List<Int> = emptyList(),
    val uf2FamilyId: Long = 0L,
    val isDefinitionInstalled: Boolean = false,
)

@Serializable
data class BoardPackageVersion(
    val version: String,
    val archiveUrl: String,
    val archiveSizeBytes: Long,
    val sha256: String,
    val requiredTools: List<String>,
    val supportedBoardNames: List<String>,
    val description: String = "",
)

@Serializable
data class BoardPackageInfo(
    val packageId: String,
    val maintainer: String,
    val name: String,
    val architecture: String,
    val version: String,
    val description: String,
    val indexUrl: String,
    val archiveUrl: String,
    val archiveSizeBytes: Long,
    val sha256: String,
    val requiredTools: List<String>,
    val supportedBoardNames: List<String>,
    val isInstalled: Boolean = false,
    val installedPath: String? = null,
    val updateAvailableVersion: String? = null,
    val availableVersions: List<BoardPackageVersion> = emptyList(),
)

@Serializable
data class LibraryInfo(
    val id: String,
    val name: String,
    val version: String,
    val author: String,
    val maintainer: String = "",
    val sentence: String,
    val paragraph: String = "",
    val category: String = "Uncategorized",
    val license: String = "Unspecified",
    val repositoryUrl: String = "",
    val archiveUrl: String = "",
    val architectures: List<String> = listOf("*"),
    val dependencies: List<String> = emptyList(),
    val isInstalled: Boolean = false,
    val isGitHubSource: Boolean = false,
    val installedPath: String? = null,
    val updateAvailableVersion: String? = null,
)

@Serializable
enum class ToolchainStatus(val displayLabel: String) {
    NOT_DOWNLOADED("Not downloaded"),
    DOWNLOADED_INCOMPATIBLE("Downloaded but incompatible"),
    MISSING_DEPENDENCIES("Missing dependencies"),
    INSTALLED_UNVERIFIED("Installed but not verified"),
    VERIFIED_EXECUTABLE("Verified executable"),
    VERIFIED_COMPILATION("Fully verified compilation"),
}

@Serializable
data class ToolchainInfo(
    val id: String,
    val name: String,
    val targetArch: String,
    val version: String,
    val description: String,
    val binaries: List<String>,
    val downloadUrl: String = "",
    val sha256: String = "",
    val sizeBytes: Long = 0L,
    val status: ToolchainStatus = ToolchainStatus.NOT_DOWNLOADED,
    val installedPath: String? = null,
    val elfInspectionSummary: String = "",
    val probeDiagnostic: String = "",
    val missingDependencies: List<String> = emptyList(),
    val compilationVerificationSummary: String = "",
    val isDesktopGlibcArchive: Boolean = false,
    val bionicSysrootUrl: String = "",
    val bionicSysrootSha256: String = "",
    val sysrootInstalledPath: String? = null,
)

@Serializable
data class ProjectFileItem(
    val relativePath: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long,
    val lastModified: Long,
)

@Serializable
data class DiagnosticItem(
    val file: String,
    val line: Int,
    val column: Int,
    val severity: DiagnosticSeverity,
    val message: String,
)

@Serializable
enum class DiagnosticSeverity {
    ERROR,
    WARNING,
    NOTE,
}

@Serializable
data class BuildArtifact(
    val fileName: String,
    val absolutePath: String,
    val format: String,
    val sizeBytes: Long,
    val isValid: Boolean,
    val summary: String,
)

@Serializable
data class BuildResult(
    val success: Boolean,
    val exitCode: Int,
    val durationMs: Long,
    val boardName: String,
    val buildSystem: ProjectBuildSystem,
    val consoleOutput: String,
    val diagnostics: List<DiagnosticItem>,
    val artifacts: List<BuildArtifact>,
    val preprocessedCppPath: String? = null,
    val failureCategory: String? = null,
    val verifiedToolchainId: String? = null,
    val verifiedDependencyIds: List<String> = emptyList(),
    val verifiedCompilationSummary: String? = null,
)

enum class UsbDriverKind(val label: String) {
    CDC_ACM("CDC-ACM"),
    CP210X("CP210x"),
    CH340("CH340/CH9102"),
    FTDI("FTDI"),
    PL2303("PL2303"),
    RP_BOOTSEL("RP2040/RP2350 BOOTSEL"),
    UNKNOWN("USB Serial"),
}

data class UsbDeviceEntry(
    val deviceId: Int,
    val deviceName: String,
    val vendorId: Int,
    val productId: Int,
    val productName: String,
    val manufacturerName: String,
    val serialNumber: String?,
    val driverKind: UsbDriverKind,
    val hasPermission: Boolean,
    val interfaceCount: Int,
)

data class SerialMessage(
    val timestampMs: Long,
    val text: String,
    val isOutgoing: Boolean = false,
    val isSystemNotice: Boolean = false,
)

data class StorageSummary(
    val totalDeviceBytes: Long,
    val availableDeviceBytes: Long,
    val projectsBytes: Long,
    val boardPackagesBytes: Long,
    val librariesBytes: Long,
    val toolchainsBytes: Long,
    val buildArtifactsBytes: Long,
    val cacheBytes: Long,
) {
    val totalIdeBytes: Long
        get() = projectsBytes + boardPackagesBytes + librariesBytes + toolchainsBytes + buildArtifactsBytes + cacheBytes
}

@Serializable
enum class OfflineArchiveKind {
    PARTITIONS,
    SYSROOT,
    BOARD_CORE,
    CHIP_SDK_LIBS,
    LIBRARIES,
}

@Serializable
data class OfflineBundleArchive(
    val id: String,
    val kind: OfflineArchiveKind,
    val displayName: String,
    val assetPath: String,
    val targetSubdir: String,
    val sha256: String = "",
    val requiredPaths: List<String> = emptyList(),
    val packageId: String = "",
    val packageName: String = "",
    val maintainer: String = "",
    val architecture: String = "",
    val version: String = "",
    val toolchainId: String = "",
    val targetTriples: List<String> = emptyList(),
    val optional: Boolean = true,
)

@Serializable
data class OfflineBundleManifest(
    val bundleVersion: String = "1.0.3-offline1",
    val schemaVersion: Int = 1,
    val description: String = "",
    val archives: List<OfflineBundleArchive> = emptyList(),
)

@Serializable
enum class OfflineComponentStatus(val displayLabel: String) {
    VERIFIED_READY("Verified Ready"),
    PARTIAL_MISSING_RESOURCES("Partial / Missing SDK"),
    NOT_BUNDLED_IN_APK("Not Bundled in APK"),
    INCOMPATIBLE("Incompatible ELF"),
}

@Serializable
data class OfflineToolchainComponentReport(
    val targetId: String,
    val displayName: String,
    val familyLabel: String,
    val status: OfflineComponentStatus,
    val compilerReady: Boolean,
    val sysrootReady: Boolean,
    val coreReady: Boolean,
    val sdkLibsReady: Boolean,
    val smokeTestPassed: Boolean,
    val compilerPath: String = "",
    val elfSummary: String = "",
    val smokeTestSummary: String = "",
    val detail: String = "",
    val missingItems: List<String> = emptyList(),
)

@Serializable
data class OfflineSetupReport(
    val bundleVersion: String,
    val versionCode: Int,
    val completedAtMs: Long,
    val setupDurationMs: Long,
    val extractedArchivesCount: Int,
    val strippedExecsCount: Int,
    val partitionTablesReady: Boolean,
    val totalWorkspaceBytes: Long,
    val components: List<OfflineToolchainComponentReport>,
)
