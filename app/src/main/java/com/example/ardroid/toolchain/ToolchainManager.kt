package com.example.ardroid.toolchain

import android.content.Context
import android.os.Build
import com.example.ardroid.boardmanager.PackageIndexParser
import com.example.ardroid.core.model.ToolchainInfo
import com.example.ardroid.core.model.ToolchainStatus
import com.example.ardroid.core.nativebridge.ElfInspection
import com.example.ardroid.core.nativebridge.NativeBridge
import com.example.ardroid.core.nativebridge.NativeExecResult
import com.example.ardroid.storage.ArchiveExtractor
import com.example.ardroid.storage.InstalledToolchainDao
import com.example.ardroid.storage.InstalledToolchainEntity
import com.example.ardroid.storage.WorkspaceStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.util.concurrent.TimeUnit

data class EnvironmentCapabilityReport(
    val deviceAbis: List<String>,
    val nativeLibraryDir: String,
    val nativeBridgeLoaded: Boolean,
    val nativeEngineVersion: String,
    val nativeSelfTestResult: Int,
    val targetSdkVersion: Int,
    val wxRestrictionActive: Boolean,
    val discoveredExecutableTools: Map<String, String>,
)

data class Api36PocCheck(
    val id: String,
    val title: String,
    val passed: Boolean,
    val summary: String,
    val detail: String,
)

data class Api36ExecutionPocReport(
    val androidRelease: String,
    val sdkInt: Int,
    val targetSdk: Int,
    val nativeLibraryDir: String,
    val checks: List<Api36PocCheck>,
    val rawTranscript: String,
)

data class TargetSysrootLayout(
    val rootDir: File,
    val includeDirs: List<File>,
    val libDirs: List<File>,
    val crtObjects: Map<String, File>,
)

class ToolchainManager(
    private val context: Context,
    private val toolchainDao: InstalledToolchainDao,
    private val storage: WorkspaceStorageManager,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    val installedToolchainsFlow: Flow<List<InstalledToolchainEntity>> = toolchainDao.observeAll()

    private val _toolchains = MutableStateFlow<List<ToolchainInfo>>(emptyList())
    val toolchainsFlow: StateFlow<List<ToolchainInfo>> = _toolchains.asStateFlow()

    private val _capabilityReport = MutableStateFlow<EnvironmentCapabilityReport?>(null)
    val capabilityReportFlow: StateFlow<EnvironmentCapabilityReport?> = _capabilityReport.asStateFlow()

    suspend fun refreshToolchainInventory(
        indexTools: List<ToolchainInfo> = emptyList(),
        customToolchainDir: String = "",
        verifiedCompilations: Map<String, String> = emptyMap(),
    ) = withContext(Dispatchers.IO) {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val searchDirs = buildSearchDirs(customToolchainDir)

        val knownBinaries = listOf(
            "ardroid-avrcc",
            "avr-gcc", "avr-g++", "avr-objcopy", "avr-size", "avrdude",
            "xtensa-esp32s3-elf-g++", "xtensa-esp-elf-g++", "xtensa-esp32-elf-g++",
            "xtensa-esp32s3-elf-gcc", "xtensa-esp-elf-gcc", "xtensa-esp32-elf-gcc",
            "xtensa-esp32s3-elf-size", "xtensa-esp-elf-size",
            "riscv32-esp-elf-g++", "riscv32-esp-elf-gcc",
            "arm-none-eabi-gcc", "arm-none-eabi-g++", "arm-none-eabi-objcopy",
            "cmake", "ninja", "picotool", "esptool",
        )

        val discovered = linkedMapOf<String, String>()
        for (tool in knownBinaries) {
            val found = findFirstExecutableInOrder(listOf(tool), searchDirs)
            if (found != null) {
                discovered[tool] = found.absolutePath
            }
        }

        val targetSdk = context.applicationInfo.targetSdkVersion
        _capabilityReport.value = EnvironmentCapabilityReport(
            deviceAbis = Build.SUPPORTED_ABIS.toList(),
            nativeLibraryDir = nativeLibDir,
            nativeBridgeLoaded = NativeBridge.isLoaded,
            nativeEngineVersion = NativeBridge.engineInfo(),
            nativeSelfTestResult = NativeBridge.runSelfTest(19, 23),
            targetSdkVersion = targetSdk,
            wxRestrictionActive = targetSdk >= 29,
            discoveredExecutableTools = discovered,
        )

        val installedEntities = toolchainDao.getAll().associateBy { canonicalIdFor(it.toolchainId) }
        val catalog = linkedMapOf<String, ToolchainInfo>()
        baselineToolchains().forEach { catalog[it.id] = it }
        for (rawTool in indexTools) {
            val cid = canonicalIdFor(rawTool.id)
            val base = catalog[cid]
            catalog[cid] = if (base != null) {
                base.copy(
                    version = rawTool.version.ifBlank { base.version },
                    targetArch = rawTool.targetArch.ifBlank { base.targetArch },
                    downloadUrl = rawTool.downloadUrl.ifBlank { base.downloadUrl },
                    sha256 = rawTool.sha256.ifBlank { base.sha256 },
                    sizeBytes = if (rawTool.sizeBytes > 0L) rawTool.sizeBytes else base.sizeBytes,
                    binaries = (rawTool.binaries + base.binaries).distinct(),
                    isDesktopGlibcArchive = rawTool.isDesktopGlibcArchive || base.isDesktopGlibcArchive,
                    bionicSysrootUrl = rawTool.bionicSysrootUrl.ifBlank { base.bionicSysrootUrl },
                    bionicSysrootSha256 = rawTool.bionicSysrootSha256.ifBlank { base.bionicSysrootSha256 },
                )
            } else {
                rawTool.copy(id = cid)
            }
        }

        val sysrootCandidates = buildList {
            if (customToolchainDir.isNotBlank()) add(File(customToolchainDir))
            storage.toolchainsDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
            storage.packagesDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
        }.distinct()

        val evaluated = catalog.values.map { tc ->
            val inst = installedEntities[tc.id]
            val isChipSdkLibs = tc.name.endsWith("-libs", ignoreCase = true) || tc.id.endsWith("-libs", ignoreCase = true)
            val sysrootTriples = when (tc.id) {
                "esp32:xtensa-esp32-elf-gcc" -> listOf("xtensa-esp-elf", "xtensa-esp32s3-elf", "xtensa-esp32-elf")
                "esp32:riscv32-esp-elf-gcc" -> listOf("riscv32-esp-elf")
                "arduino:avr-gcc" -> listOf("avr")
                "rp2040:arm-none-eabi-gcc" -> listOf("arm-none-eabi")
                else -> emptyList()
            }
            val detectedSysroot = if (sysrootTriples.isNotEmpty()) {
                inspectSysrootRoots(sysrootCandidates, sysrootTriples)?.rootDir?.absolutePath
            } else null

            if (isChipSdkLibs) {
                val mcu = tc.name.substringBefore("-libs").lowercase()
                val sdkRoot = findChipSdkDir(mcu, inst?.installPath)
                val sdkValid = sdkRoot != null && isValidSdkDir(sdkRoot)
                val missingDeps = computeMissingDependencies(tc, null, searchDirs, sdkRoot)
                val verifiedSummary = verifiedCompilations[tc.id]
                evaluateToolchainStatus(
                    tc = tc,
                    resolvedFile = sdkRoot,
                    isChipSdkLibs = true,
                    sdkDirValid = sdkValid,
                    elfInfo = null,
                    execProbe = null,
                    hasInstallRecord = inst != null || sdkRoot != null,
                    missingDependencies = missingDeps,
                    verifiedCompilationSummary = verifiedSummary,
                    instSizeBytes = inst?.sizeBytes ?: sdkRoot?.let { storage.directorySize(it) } ?: tc.sizeBytes,
                    instVersion = inst?.version ?: tc.version,
                )
            } else {
                val resolvedFile = findFirstExecutableInOrder(tc.binaries, searchDirs)
                    ?: inst?.installPath?.let { p ->
                        val dir = File(p)
                        if (dir.isDirectory) {
                            findFirstExecutableInOrder(tc.binaries, listOf(dir))
                        } else null
                    }

                val missingDeps = computeMissingDependencies(tc, resolvedFile, searchDirs, null)
                val isJniExec = resolvedFile != null && isJniPackagedBinary(resolvedFile)
                val baseTc = tc.copy(
                    sysrootInstalledPath = detectedSysroot,
                    isDesktopGlibcArchive = tc.isDesktopGlibcArchive && !isJniExec,
                    targetArch = if (isJniExec) "aarch64-linux-android (Bionic PIE in nativeLibraryDir)" else tc.targetArch,
                )
                if (resolvedFile != null) {
                    val elf = NativeBridge.inspectElf(resolvedFile.absolutePath)
                    val probe = NativeBridge.probeAndRun(
                        resolvedFile.absolutePath,
                        listOf("--version"),
                        storage.tempCacheDir.absolutePath,
                    )
                    evaluateToolchainStatus(
                        tc = baseTc,
                        resolvedFile = resolvedFile,
                        isChipSdkLibs = false,
                        sdkDirValid = false,
                        elfInfo = elf,
                        execProbe = probe,
                        hasInstallRecord = inst != null,
                        missingDependencies = missingDeps,
                        verifiedCompilationSummary = verifiedCompilations[tc.id],
                        instSizeBytes = inst?.sizeBytes ?: tc.sizeBytes,
                        instVersion = inst?.version ?: tc.version,
                    )
                } else {
                    evaluateToolchainStatus(
                        tc = baseTc,
                        resolvedFile = null,
                        isChipSdkLibs = false,
                        sdkDirValid = false,
                        elfInfo = null,
                        execProbe = null,
                        hasInstallRecord = inst != null,
                        missingDependencies = missingDeps,
                        verifiedCompilationSummary = null,
                        instSizeBytes = inst?.sizeBytes ?: tc.sizeBytes,
                        instVersion = inst?.version ?: tc.version,
                    )
                }
            }
        }
        _toolchains.value = evaluated
    }

    private fun computeMissingDependencies(
        tc: ToolchainInfo,
        resolvedFile: File?,
        searchDirs: List<File>,
        sdkRoot: File?,
    ): List<String> {
        val missing = mutableListOf<String>()
        val esp32PkgDir = File(storage.packagesDir, "esp32_esp32")
        val hasEsp32Core = esp32PkgDir.walkTopDown().maxDepth(4).any { it.isFile && it.name == "platform.txt" }

        when {
            tc.id == "ardroid:builtin-avrcc" -> Unit

            tc.id.endsWith("-libs", ignoreCase = true) || tc.name.endsWith("-libs", ignoreCase = true) -> {
                if (!hasEsp32Core) missing.add("esp32:esp32 board core")
                if (sdkRoot != null && !isValidSdkDir(sdkRoot)) {
                    if (!File(sdkRoot, "flags/defines").isFile) missing.add("flags/defines")
                    if (!File(sdkRoot, "lib").isDirectory) missing.add("lib/")
                    if (!File(sdkRoot, "ld").isDirectory) missing.add("ld/")
                }
            }

            tc.id == "esp32:xtensa-esp32-elf-gcc" -> {
                if (!hasEsp32Core) missing.add("esp32:esp32 board core")
                val hasAnyXtensaLibs = listOf("esp32s3", "esp32", "esp32s2").any { findChipSdkDir(it, null) != null }
                if (!hasAnyXtensaLibs) missing.add("esp32s3-libs / esp32-libs SDK")
                if (resolvedFile != null) {
                    val toolDirs = buildToolSiblingDirs(resolvedFile, searchDirs)
                    if (findFirstExecutableInOrder(listOf("xtensa-esp-elf-gcc", "xtensa-esp32s3-elf-gcc", "xtensa-esp32-elf-gcc"), toolDirs) == null &&
                        resolveCompanionInternalTool(resolvedFile, "gcc", customDirs = toolDirs) == null
                    ) {
                        missing.add("xtensa C compiler (gcc)")
                    }
                    if (findFirstExecutableInOrder(listOf("xtensa-esp-elf-gcc-ar", "xtensa-esp32s3-elf-gcc-ar", "xtensa-esp-elf-ar", "xtensa-esp32s3-elf-ar"), toolDirs) == null &&
                        resolveCompanionInternalTool(resolvedFile, "ar", customDirs = toolDirs) == null
                    ) {
                        missing.add("xtensa archiver (ar)")
                    }
                    if (resolveCompanionInternalTool(resolvedFile, "cc1plus", customDirs = toolDirs) == null) {
                        missing.add("cc1plus backend")
                    }
                    if (resolveCompanionInternalTool(resolvedFile, "as", customDirs = toolDirs) == null) {
                        missing.add("xtensa assembler (as)")
                    }
                    if (resolveCompanionInternalTool(resolvedFile, "ld", customDirs = toolDirs) == null) {
                        missing.add("xtensa linker (ld)")
                    }
                    if (isJniPackagedBinary(resolvedFile) &&
                        discoverTargetSysroot(resolvedFile, listOf("xtensa-esp-elf", "xtensa-esp32s3-elf", "xtensa-esp32-elf")) == null
                    ) {
                        missing.add("xtensa target sysroot headers & CRT")
                    }
                    if (isXtensaUnifiedBinary(resolvedFile) &&
                        resolveDynConfigPlugin("esp32s3", "", resolvedFile.parentFile) == null
                    ) {
                        missing.add("xtensa_esp32s3.so plugin")
                    }
                }
            }

            tc.id == "esp32:riscv32-esp-elf-gcc" -> {
                if (!hasEsp32Core) missing.add("esp32:esp32 board core")
                if (findChipSdkDir("esp32c3", null) == null && findChipSdkDir("esp32c6", null) == null) {
                    missing.add("esp32c3-libs / esp32c6-libs SDK")
                }
                if (resolvedFile != null) {
                    val toolDirs = buildToolSiblingDirs(resolvedFile, searchDirs)
                    if (findExecutableBinary("riscv32-esp-elf-gcc", toolDirs) == null &&
                        resolveCompanionInternalTool(resolvedFile, "gcc", customDirs = toolDirs) == null
                    ) {
                        missing.add("riscv32-esp-elf-gcc")
                    }
                    if (findExecutableBinary("riscv32-esp-elf-gcc-ar", toolDirs) == null &&
                        findExecutableBinary("riscv32-esp-elf-ar", toolDirs) == null &&
                        resolveCompanionInternalTool(resolvedFile, "ar", customDirs = toolDirs) == null
                    ) {
                        missing.add("riscv32 archiver (ar)")
                    }
                    if (resolveCompanionInternalTool(resolvedFile, "cc1plus", customDirs = toolDirs) == null) {
                        missing.add("cc1plus backend")
                    }
                    if (resolveCompanionInternalTool(resolvedFile, "as", customDirs = toolDirs) == null) {
                        missing.add("riscv32 assembler (as)")
                    }
                    if (resolveCompanionInternalTool(resolvedFile, "ld", customDirs = toolDirs) == null) {
                        missing.add("riscv32 linker (ld)")
                    }
                    if (isJniPackagedBinary(resolvedFile) &&
                        discoverTargetSysroot(resolvedFile, listOf("riscv32-esp-elf")) == null
                    ) {
                        missing.add("riscv32 target sysroot headers & CRT")
                    }
                }
            }

            tc.id == "arduino:avr-gcc" && resolvedFile != null -> {
                val toolDirs = buildToolSiblingDirs(resolvedFile, searchDirs)
                val avrPkgDir = File(storage.packagesDir, "arduino_avr")
                if (!avrPkgDir.walkTopDown().maxDepth(4).any { it.isFile && it.name == "platform.txt" }) {
                    missing.add("arduino:avr board core")
                }
                if (findExecutableBinary("avr-objcopy", toolDirs) == null &&
                    resolveCompanionInternalTool(resolvedFile, "objcopy", customDirs = toolDirs) == null
                ) {
                    missing.add("avr-objcopy")
                }
                if (findExecutableBinary("avr-ar", toolDirs) == null &&
                    findExecutableBinary("avr-gcc-ar", toolDirs) == null &&
                    resolveCompanionInternalTool(resolvedFile, "ar", customDirs = toolDirs) == null
                ) {
                    missing.add("avr-ar")
                }
                if (isJniPackagedBinary(resolvedFile)) {
                    if (resolveCompanionInternalTool(resolvedFile, "cc1plus", customDirs = toolDirs) == null) missing.add("cc1plus backend")
                    if (resolveCompanionInternalTool(resolvedFile, "as", customDirs = toolDirs) == null) missing.add("avr assembler (as)")
                    if (resolveCompanionInternalTool(resolvedFile, "ld", customDirs = toolDirs) == null) missing.add("avr linker (ld)")
                    if (discoverTargetSysroot(resolvedFile, listOf("avr")) == null) {
                        missing.add("avr-libc sysroot & CRT")
                    }
                }
            }

            tc.id == "rp2040:arm-none-eabi-gcc" && resolvedFile != null -> {
                val toolDirs = buildToolSiblingDirs(resolvedFile, searchDirs)
                val picoPkgDir = File(storage.packagesDir, "rp2040_rp2040")
                if (!picoPkgDir.walkTopDown().maxDepth(4).any { it.isFile && it.name == "platform.txt" }) {
                    missing.add("rp2040:rp2040 board core")
                }
                if (findExecutableBinary("arm-none-eabi-objcopy", toolDirs) == null &&
                    resolveCompanionInternalTool(resolvedFile, "objcopy", customDirs = toolDirs) == null
                ) {
                    missing.add("arm-none-eabi-objcopy")
                }
                if (findExecutableBinary("arm-none-eabi-ar", toolDirs) == null &&
                    findExecutableBinary("arm-none-eabi-gcc-ar", toolDirs) == null &&
                    resolveCompanionInternalTool(resolvedFile, "ar", customDirs = toolDirs) == null
                ) {
                    missing.add("arm-none-eabi-ar")
                }
                if (isJniPackagedBinary(resolvedFile)) {
                    if (resolveCompanionInternalTool(resolvedFile, "cc1plus", customDirs = toolDirs) == null) missing.add("cc1plus backend")
                    if (resolveCompanionInternalTool(resolvedFile, "as", customDirs = toolDirs) == null) missing.add("arm assembler (as)")
                    if (resolveCompanionInternalTool(resolvedFile, "ld", customDirs = toolDirs) == null) missing.add("arm linker (ld)")
                    if (discoverTargetSysroot(resolvedFile, listOf("arm-none-eabi")) == null) {
                        missing.add("arm-none-eabi newlib sysroot & CRT")
                    }
                }
            }
        }
        return missing
    }

    private fun buildToolSiblingDirs(resolvedFile: File, searchDirs: List<File>): List<File> = buildList {
        resolvedFile.parentFile?.let { binDir ->
            add(binDir)
            binDir.parentFile?.let { rootDir ->
                add(rootDir)
                File(rootDir, "libexec").takeIf { it.isDirectory }?.let { add(it) }
                File(rootDir, "lib").takeIf { it.isDirectory }?.let { add(it) }
            }
        }
        addAll(searchDirs)
    }.distinct()

    fun resolveCompanionInternalTool(
        compilerExec: File,
        rawName: String,
        customToolchainDir: String = "",
        customDirs: List<File>? = null,
    ): File? {
        val dirs = customDirs ?: buildToolSiblingDirs(compilerExec, buildSearchDirs(customToolchainDir))
        val jniAliases = companionToolCandidates(compilerExec.name, rawName)
        return findCompanionInternalTool(rawName, jniAliases, dirs)
    }

    private fun findCompanionInternalTool(
        rawName: String,
        candidates: List<String>,
        dirs: List<File>,
    ): File? {
        val allNames = (listOf(rawName) + candidates).distinct()
        for (dir in dirs) {
            if (!dir.exists()) continue
            for (name in allNames) {
                val direct = File(dir, name)
                if (direct.isFile) return direct
                val binSub = File(dir, "bin/$name")
                if (binSub.isFile) return binSub
            }
            val nested = dir.walkTopDown().maxDepth(6).firstOrNull { f ->
                f.isFile && f.name in allNames
            }
            if (nested != null) return nested
        }
        return null
    }

    fun discoverTargetSysroot(
        compilerExec: File,
        targetTriples: List<String>,
        customToolchainDir: String = "",
        mcuMultilibHints: List<String> = emptyList(),
    ): TargetSysrootLayout? {
        val candidateRoots = buildList {
            compilerExec.parentFile?.parentFile?.let { add(it) }
            if (customToolchainDir.isNotBlank()) add(File(customToolchainDir))
            storage.toolchainsDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
            storage.packagesDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
        }.distinct()

        return inspectSysrootRoots(candidateRoots, targetTriples, mcuMultilibHints)
    }

    fun resolveDynConfigPlugin(mcu: String, customToolchainDir: String = "", compilerDir: File? = null): File? {
        val names = listOf("xtensa_${mcu.lowercase()}.so", "libxtensa_${mcu.lowercase()}.so")
        val dirs = buildList {
            compilerDir?.let {
                add(it)
                it.parentFile?.let { p ->
                    add(p)
                    add(File(p, "lib"))
                }
            }
            addAll(buildSearchDirs(customToolchainDir))
        }
        for (dir in dirs) {
            if (!dir.exists()) continue
            for (n in names) {
                val direct = File(dir, n)
                if (direct.isFile) return direct
            }
            val nested = dir.walkTopDown().maxDepth(5).firstOrNull { f ->
                f.isFile && names.any { it.equals(f.name, ignoreCase = false) }
            }
            if (nested != null) return nested
        }
        return null
    }

    private fun findChipSdkDir(mcu: String, recordedInstallPath: String?): File? {
        val candidates = buildList {
            if (!recordedInstallPath.isNullOrBlank()) {
                val rec = File(recordedInstallPath)
                add(File(rec, mcu))
                add(File(rec, "${mcu}-libs"))
                add(rec)
            }
            val pkgDir = File(storage.packagesDir, "esp32_esp32")
            add(File(pkgDir, "tools/esp32-arduino-libs/$mcu"))
            add(File(pkgDir, "tools/esp32-arduino-libs/${mcu}-libs"))
            add(File(pkgDir, "tools/esp32-arduino-libs"))
            add(File(storage.toolchainsDir, "esp32_${mcu}-libs/$mcu"))
            add(File(storage.toolchainsDir, "esp32_${mcu}-libs/${mcu}-libs"))
            add(File(storage.toolchainsDir, "esp32_${mcu}-libs"))
        }
        for (c in candidates) {
            if (!c.isDirectory) continue
            if (isValidSdkDir(c)) {
                val definesFile = File(c, "flags/defines")
                if (c.name.equals(mcu, true) ||
                    c.name.equals("${mcu}-libs", true) ||
                    definesFile.readText().contains("CONFIG_IDF_TARGET_${mcu.uppercase()}", ignoreCase = true) ||
                    File(c, "ld").listFiles()?.any { it.name.contains(mcu, true) } == true
                ) {
                    return c
                }
            }
            val sub = c.listFiles()?.firstOrNull { subDir ->
                subDir.isDirectory && isValidSdkDir(subDir) && (
                    subDir.name.equals(mcu, true) ||
                        subDir.name.equals("${mcu}-libs", true) ||
                        File(subDir, "ld").listFiles()?.any { it.name.contains(mcu, true) } == true
                    )
            }
            if (sub != null) return sub
        }
        return null
    }

    private fun isValidSdkDir(dir: File): Boolean =
        dir.isDirectory &&
            File(dir, "flags/defines").isFile &&
            File(dir, "lib").isDirectory &&
            File(dir, "ld").isDirectory

    fun resolveExecutable(toolBinaryName: String, customToolchainDir: String = ""): File? {
        val searchDirs = buildSearchDirs(customToolchainDir)
        return findFirstExecutableInOrder(listOf(toolBinaryName), searchDirs)
    }

    fun resolveFirstExecutable(candidates: List<String>, customToolchainDir: String = ""): File? {
        val searchDirs = buildSearchDirs(customToolchainDir)
        return findFirstExecutableInOrder(candidates, searchDirs)
    }

    private fun buildSearchDirs(customToolchainDir: String): List<File> = buildList {
        if (context.applicationInfo.nativeLibraryDir.isNotBlank()) {
            add(File(context.applicationInfo.nativeLibraryDir))
        }
        if (customToolchainDir.isNotBlank()) add(File(customToolchainDir))
        storage.toolchainsDir.listFiles()?.filter { it.isDirectory }?.forEach { add(it) }
    }

    suspend fun runApi36ExecutionPoc(customToolchainDir: String = ""): Api36ExecutionPocReport = withContext(Dispatchers.IO) {
        val nativeLibDir = context.applicationInfo.nativeLibraryDir
        val sdkInt = Build.VERSION.SDK_INT
        val targetSdk = context.applicationInfo.targetSdkVersion
        val checks = mutableListOf<Api36PocCheck>()
        val transcript = StringBuilder()

        transcript.appendLine("=== ARDROID Android API $sdkInt (targetSdk=$targetSdk) Native Execution PoC ===")
        transcript.appendLine("Device ABIs: ${Build.SUPPORTED_ABIS.joinToString(", ")}")
        transcript.appendLine("nativeLibraryDir: $nativeLibDir")
        transcript.appendLine("filesDir: ${context.filesDir.absolutePath}")

        val avrccFile = resolveExecutable("ardroid-avrcc", customToolchainDir)
        if (avrccFile == null) {
            val missingMsg = "libardroid_avrcc.so not found in nativeLibraryDir ($nativeLibDir)"
            checks.add(
                Api36PocCheck(
                    id = "native_lib_exec",
                    title = "1. nativeLibraryDir PIE Subprocess",
                    passed = false,
                    summary = "Bundled compiler binary missing",
                    detail = missingMsg,
                )
            )
            transcript.appendLine("[FAIL] $missingMsg")
        } else {
            val elfInfo = NativeBridge.inspectElf(avrccFile.absolutePath)
            val versionProbe = NativeBridge.probeAndRun(
                avrccFile.absolutePath,
                listOf("--version"),
                storage.tempCacheDir.absolutePath,
            )
            val c1Ok = elfInfo.validElf && elfInfo.isBionicCompatible && versionProbe.execveSucceeded && versionProbe.exitCode == 0
            val c1Detail = buildString {
                appendLine("Path: ${avrccFile.absolutePath}")
                appendLine("ELF: ${elfInfo.summary}")
                appendLine("execve(): succeeded=${versionProbe.execveSucceeded}, exit=${versionProbe.exitCode}, errno=${versionProbe.errNo}")
                append("stdout: ${versionProbe.output.trim().ifBlank { versionProbe.errorReason }}")
            }
            checks.add(
                Api36PocCheck(
                    id = "native_lib_exec",
                    title = "1. nativeLibraryDir (apk_data_file) PIE Execution",
                    passed = c1Ok,
                    summary = if (c1Ok) versionProbe.output.lineSequence().firstOrNull().orEmpty() else versionProbe.errorReason,
                    detail = c1Detail,
                )
            )
            transcript.appendLine("\n[Test 1] $c1Detail")

            val pocWorkDir = File(storage.tempCacheDir, "api36_poc").apply {
                deleteRecursively()
                mkdirs()
            }
            val blinkIno = File(pocWorkDir, "poc_blink.ino").apply {
                writeText(
                    """
                    #define BLINK_MS 250
                    void setup() {
                      pinMode(LED_BUILTIN, OUTPUT);
                    }
                    void loop() {
                      digitalWrite(LED_BUILTIN, HIGH);
                      delay(BLINK_MS);
                      digitalWrite(LED_BUILTIN, LOW);
                      delay(BLINK_MS);
                    }
                    """.trimIndent()
                )
            }
            val avrHexOut = File(pocWorkDir, "poc_blink.hex")
            val compileProbe = runProcessWithEnv(
                cmd = listOf(avrccFile.absolutePath, "-mmcu=atmega328p", "-DF_CPU=16000000L", blinkIno.absolutePath, "-o", avrHexOut.absolutePath),
                workDir = pocWorkDir,
                nativeLibDir = nativeLibDir,
            )
            val hexInspect = if (avrHexOut.exists()) NativeBridge.inspectIntelHex(avrHexOut.readText()) else null

            val picoUf2Out = File(pocWorkDir, "poc_pico.uf2")
            val picoCompile = runProcessWithEnv(
                cmd = listOf(avrccFile.absolutePath, "-mmcu=rp2040", blinkIno.absolutePath, "-o", picoUf2Out.absolutePath),
                workDir = pocWorkDir,
                nativeLibDir = nativeLibDir,
            )
            val uf2Inspect = if (picoUf2Out.exists()) NativeBridge.verifyUf2(picoUf2Out.readBytes()) else null

            val c2Ok = compileProbe.first == 0 && (hexInspect?.valid == true) &&
                picoCompile.first == 0 && (uf2Inspect?.valid == true)
            val c2Detail = buildString {
                appendLine("AVR compile exit=${compileProbe.first}: ${compileProbe.second.trim()}")
                appendLine("IHEX verified: valid=${hexInspect?.valid}, dataBytes=${hexInspect?.dataBytes}, range=0x${hexInspect?.minAddress?.toString(16)}..0x${hexInspect?.maxAddress?.toString(16)}")
                appendLine("RP2040 compile exit=${picoCompile.first}: ${picoCompile.second.trim()}")
                append("UF2 verified: valid=${uf2Inspect?.valid}, blocks=${uf2Inspect?.blockCount}, payload=${uf2Inspect?.payloadBytes}B")
            }
            checks.add(
                Api36PocCheck(
                    id = "subprocess_compile",
                    title = "2. Child Process AVR HEX & RP2040 UF2 Compilation",
                    passed = c2Ok,
                    summary = if (c2Ok) "AVR ${hexInspect.dataBytes}B HEX + RP2040 ${uf2Inspect.blockCount} UF2 blocks" else "Compilation failed",
                    detail = c2Detail,
                )
            )
            transcript.appendLine("\n[Test 2] $c2Detail")

            val wxDir = File(storage.toolchainsDir, "poc_wx_control").apply { mkdirs() }
            val copiedBin = File(wxDir, "ardroid_avrcc_filesdir_copy")
            avrccFile.copyTo(copiedBin, overwrite = true)
            val chmodOk = copiedBin.setExecutable(true, false)
            val copyElf = NativeBridge.inspectElf(copiedBin.absolutePath)
            val wxProbe = NativeBridge.probeAndRun(
                copiedBin.absolutePath,
                listOf("--version"),
                pocWorkDir.absolutePath,
            )
            copiedBin.delete()
            wxDir.deleteRecursively()
            pocWorkDir.deleteRecursively()

            val blockedByWx = !wxProbe.execveSucceeded && (wxProbe.errNo == 13 || wxProbe.errNo == 1)
            val c3Detail = buildString {
                appendLine("Copied identical binary to app_data_file: ${copiedBin.absolutePath}")
                appendLine("chmod(+x)=$chmodOk | readable=${wxProbe.exists} | X_OK=${wxProbe.executableFlag}")
                appendLine("ELF (unchanged): ${copyElf.summary}")
                append("execve() from filesDir: succeeded=${wxProbe.execveSucceeded}, errno=${wxProbe.errNo}, reason=${wxProbe.errorReason.ifBlank { "ran exit=${wxProbe.exitCode}" }}")
            }
            checks.add(
                Api36PocCheck(
                    id = "filesdir_wx_control",
                    title = "3. filesDir (app_data_file) W^X Control Experiment",
                    passed = blockedByWx || wxProbe.execveSucceeded,
                    summary = if (blockedByWx) {
                        "Confirmed: SELinux W^X blocks identical PIE binary in filesDir (errno=${wxProbe.errNo})"
                    } else if (wxProbe.execveSucceeded) {
                        "Device permitted filesDir execve (targetSdk < 29 or permissive policy)"
                    } else {
                        "filesDir execve failed (errno=${wxProbe.errNo}): ${wxProbe.errorReason}"
                    },
                    detail = c3Detail,
                )
            )
            transcript.appendLine("\n[Test 3] $c3Detail")
        }

        val preproc = NativeBridge.preprocessSketch("PocBlink", "void setup(){} void loop(){}", 0)
        val hexGen = NativeBridge.generateIntelHex(byteArrayOf(0x0C, 0x94.toByte(), 0x34, 0x00), 0L)
        val uf2Gen = NativeBridge.buildUf2(byteArrayOf(0x00, 0x20, 0x04, 0x20), 0x20000000L, 0xe48bff56L)
        val c4Ok = NativeBridge.isLoaded && preproc.contains("<Arduino.h>") &&
            NativeBridge.inspectIntelHex(hexGen).valid && (uf2Gen != null && NativeBridge.verifyUf2(uf2Gen).valid)
        val c4Detail = buildString {
            appendLine("libardroid_native.so loaded=${NativeBridge.isLoaded} | info=${NativeBridge.engineInfo()}")
            append("In-process preprocessor + Intel HEX + UF2 verification passed=$c4Ok (zero execve needed)")
        }
        checks.add(
            Api36PocCheck(
                id = "jni_inprocess",
                title = "4. In-Process JNI Shared Library (libardroid_native.so)",
                passed = c4Ok,
                summary = if (c4Ok) "C++20 preprocessor, IHEX & UF2 codecs operational in-process" else "JNI self-test failed",
                detail = c4Detail,
            )
        )
        transcript.appendLine("\n[Test 4] $c4Detail")

        // Check 5: ESP32 Xtensa Bionic Compiler & Sysroot Readiness
        val xtensaExec = resolveFirstExecutable(
            listOf("xtensa-esp-elf-g++", "xtensa-esp32s3-elf-g++", "xtensa-esp32-elf-g++"),
            customToolchainDir,
        )
        val xtensaCheck: Api36PocCheck = if (xtensaExec == null) {
            Api36PocCheck(
                id = "esp32_bionic_exec",
                title = "5. ESP32 Xtensa Bionic PIE Toolchain",
                passed = false,
                summary = "Not bundled in nativeLibraryDir (requires CI Bionic jniLibs build)",
                detail = "No libxtensa_esp_elf_gpp.so found in $nativeLibDir; desktop GNU/Linux archives in filesDir are blocked by SELinux W^X and /lib/ld-linux-aarch64.so.1 ABI mismatch.",
            )
        } else {
            val xtElf = NativeBridge.inspectElf(xtensaExec.absolutePath)
            val xtProbe = NativeBridge.probeAndRun(xtensaExec.absolutePath, listOf("--version"), storage.tempCacheDir.absolutePath)
            val xtSysroot = discoverTargetSysroot(xtensaExec, listOf("xtensa-esp-elf", "xtensa-esp32s3-elf", "xtensa-esp32-elf"), customToolchainDir)
            val xtPlugin = resolveDynConfigPlugin("esp32s3", customToolchainDir, xtensaExec.parentFile)
            val s3Libs = findChipSdkDir("esp32s3", null)
            val xtOk = xtElf.validElf && xtElf.isBionicCompatible && xtProbe.execveSucceeded &&
                xtProbe.exitCode == 0 && xtSysroot != null && xtPlugin != null && s3Libs != null
            val xtDetail = buildString {
                appendLine("Path: ${xtensaExec.absolutePath}")
                appendLine("ELF: ${xtElf.summary}")
                appendLine("execve(): succeeded=${xtProbe.execveSucceeded}, exit=${xtProbe.exitCode}, errno=${xtProbe.errNo}")
                appendLine("dynconfig=${xtPlugin?.name ?: "MISSING"} | sysroot=${xtSysroot?.rootDir?.name ?: "MISSING"} | esp32s3-libs=${s3Libs?.name ?: "MISSING"}")
                append("stdout: ${xtProbe.output.trim().ifBlank { xtProbe.errorReason }}")
            }
            Api36PocCheck(
                id = "esp32_bionic_exec",
                title = "5. ESP32 Xtensa Bionic PIE Toolchain",
                passed = xtOk,
                summary = when {
                    !xtElf.isBionicCompatible || !xtProbe.execveSucceeded -> "Incompatible binary (${xtElf.summary})"
                    xtSysroot == null || s3Libs == null || xtPlugin == null -> "Executable Bionic compiler found; missing sysroot/libs/plugin"
                    else -> xtProbe.output.lineSequence().firstOrNull().orEmpty().ifBlank { "Xtensa Bionic PIE verified" }
                },
                detail = xtDetail,
            )
        }
        checks.add(xtensaCheck)
        transcript.appendLine("\n[Test 5] ${xtensaCheck.detail}")

        Api36ExecutionPocReport(
            androidRelease = Build.VERSION.RELEASE,
            sdkInt = sdkInt,
            targetSdk = targetSdk,
            nativeLibraryDir = nativeLibDir,
            checks = checks,
            rawTranscript = transcript.toString(),
        )
    }

    private fun runProcessWithEnv(cmd: List<String>, workDir: File, nativeLibDir: String): Pair<Int, String> {
        return try {
            val pb = ProcessBuilder(cmd)
                .directory(workDir)
                .redirectErrorStream(true)
            if (nativeLibDir.isNotBlank()) {
                val curLd = pb.environment()["LD_LIBRARY_PATH"]
                pb.environment()["LD_LIBRARY_PATH"] = if (curLd.isNullOrBlank()) nativeLibDir else "$nativeLibDir:$curLd"
            }
            val p = pb.start()
            val output = p.inputStream.bufferedReader().readText()
            val rc = p.waitFor()
            rc to output
        } catch (t: Throwable) {
            -1 to (t.message ?: t.javaClass.simpleName)
        }
    }

    suspend fun installToolchain(
        toolchain: ToolchainInfo,
        onProgress: (Float, String) -> Unit,
    ): Result<InstalledToolchainEntity> = withContext(Dispatchers.IO) {
        if (toolchain.isDesktopGlibcArchive) {
            return@withContext Result.failure(
                IllegalStateException(
                    "${toolchain.name} (${toolchain.version}) upstream archive is a desktop glibc Linux binary " +
                        "(/lib/ld-linux-aarch64.so.1, non-PIE) and cannot execute under Android SELinux W^X. " +
                        if (toolchain.bionicSysrootUrl.isNotBlank()) {
                            "Use 'Download Bionic Sysroot' instead and bundle Android Bionic PIE executables via jniLibs."
                        } else {
                            "Supply an Android Bionic PIE build in jniLibs or custom toolchain path."
                        }
                )
            )
        }
        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Internet required to download ${toolchain.name}"))
        }
        if (toolchain.downloadUrl.isBlank()) {
            return@withContext Result.failure(
                IllegalStateException("No Android ARM64 download URL for ${toolchain.name}. Sync Board Indexes first or configure a Bionic toolchain path in Settings.")
            )
        }
        if (!storage.hasMinimumFreeSpace(maxOf(48L * 1024 * 1024, toolchain.sizeBytes * 2))) {
            return@withContext Result.failure(IllegalStateException("Insufficient free storage space."))
        }

        val canonicalId = canonicalIdFor(toolchain.id)
        val safeId = canonicalId.replace(":", "_").replace("/", "_")
        val archiveFile = File(storage.tempCacheDir, toolchain.downloadUrl.substringAfterLast('/'))
        val destDir = File(storage.toolchainsDir, safeId)

        try {
            onProgress(0.05f, "Downloading ${toolchain.name} (${toolchain.targetArch})...")
            val req = Request.Builder().url(toolchain.downloadUrl).header("User-Agent", "ARDROID-IDE/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("HTTP ${resp.code}"))
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty body"))
                val total = body.contentLength().takeIf { it > 0 } ?: toolchain.sizeBytes
                var downloaded = 0L
                archiveFile.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16384)
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                            downloaded += r
                            if (total > 0) {
                                onProgress((downloaded.toFloat() / total).coerceIn(0f, 1f) * 0.65f, "Downloaded ${WorkspaceStorageManager.formatBytes(downloaded)}")
                            }
                        }
                    }
                }
            }

            if (toolchain.sha256.isNotBlank()) {
                onProgress(0.70f, "Verifying SHA-256...")
                val sha = storage.computeSha256(archiveFile)
                if (!sha.equals(toolchain.sha256, ignoreCase = true)) {
                    archiveFile.delete()
                    return@withContext Result.failure(IllegalStateException("SHA-256 checksum mismatch"))
                }
            }

            onProgress(0.75f, "Extracting toolchain archive...")
            destDir.deleteRecursively()
            destDir.mkdirs()
            ArchiveExtractor.extract(archiveFile, destDir)
            archiveFile.delete()

            val isChipSdkLibs = toolchain.name.endsWith("-libs", ignoreCase = true) || canonicalId.endsWith("-libs", ignoreCase = true)
            val resolvedStatus: ToolchainStatus
            val probeSummary: String
            if (isChipSdkLibs) {
                val mcu = toolchain.name.substringBefore("-libs").lowercase()
                val sdkRoot = findChipSdkDir(mcu, destDir.absolutePath)
                if (sdkRoot != null && isValidSdkDir(sdkRoot)) {
                    resolvedStatus = ToolchainStatus.INSTALLED_UNVERIFIED
                    probeSummary = "Static ESP-IDF archives & flags installed (awaiting real compiler build verification)"
                } else {
                    resolvedStatus = ToolchainStatus.MISSING_DEPENDENCIES
                    probeSummary = "Missing flags/defines, lib/, or ld/ directory in archive"
                }
            } else {
                val binFile = findFirstExecutableInOrder(toolchain.binaries, listOf(destDir))
                if (binFile != null) {
                    binFile.setExecutable(true, false)
                    val elf = NativeBridge.inspectElf(binFile.absolutePath)
                    val probe = NativeBridge.probeAndRun(binFile.absolutePath, listOf("--version"), destDir.absolutePath)
                    val evaluated = evaluateToolchainStatus(
                        tc = toolchain.copy(id = canonicalId),
                        resolvedFile = binFile,
                        isChipSdkLibs = false,
                        sdkDirValid = false,
                        elfInfo = elf,
                        execProbe = probe,
                        hasInstallRecord = true,
                        missingDependencies = computeMissingDependencies(toolchain.copy(id = canonicalId), binFile, buildSearchDirs(""), null),
                        verifiedCompilationSummary = null,
                    )
                    resolvedStatus = evaluated.status
                    probeSummary = "${elf.summary} | ${evaluated.probeDiagnostic}"
                } else {
                    resolvedStatus = ToolchainStatus.MISSING_DEPENDENCIES
                    probeSummary = "Binary ${toolchain.binaries.firstOrNull() ?: toolchain.name} not found in extracted archive"
                }
            }

            val entity = InstalledToolchainEntity(
                toolchainId = canonicalId,
                name = toolchain.name,
                version = toolchain.version,
                targetArch = toolchain.targetArch,
                installPath = destDir.absolutePath,
                sizeBytes = storage.directorySize(destDir),
                status = resolvedStatus.name,
                probeDiagnostic = probeSummary,
            )
            toolchainDao.upsert(entity)
            refreshToolchainInventory()
            onProgress(1.0f, "${resolvedStatus.displayLabel}: $probeSummary")
            Result.success(entity)
        } catch (t: Throwable) {
            archiveFile.delete()
            Result.failure(t)
        }
    }

    suspend fun installBionicSysroot(
        toolchain: ToolchainInfo,
        onProgress: (Float, String) -> Unit,
    ): Result<InstalledToolchainEntity> = withContext(Dispatchers.IO) {
        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Internet required to download Bionic sysroot"))
        }
        val sysrootUrl = toolchain.bionicSysrootUrl
        if (sysrootUrl.isBlank()) {
            return@withContext Result.failure(IllegalStateException("No Bionic sysroot archive URL defined for ${toolchain.name}"))
        }
        if (!storage.hasMinimumFreeSpace(64L * 1024 * 1024)) {
            return@withContext Result.failure(IllegalStateException("Insufficient free storage space for sysroot."))
        }

        val canonicalId = canonicalIdFor(toolchain.id)
        val safeId = canonicalId.replace(":", "_").replace("/", "_")
        val archiveFile = File(storage.tempCacheDir, sysrootUrl.substringAfterLast('/'))
        val destDir = File(storage.toolchainsDir, "${safeId}_sysroot")

        try {
            onProgress(0.05f, "Downloading Bionic sysroot (${archiveFile.name})...")
            val req = Request.Builder().url(sysrootUrl).header("User-Agent", "ARDROID-IDE/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(
                        IllegalStateException(
                            "HTTP ${resp.code} fetching ${archiveFile.name}. " +
                                "Run GitHub Action 'Build ESP32 Bionic Toolchain (Android ARM64)' to publish the Bionic sysroot release asset."
                        )
                    )
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty HTTP body"))
                val total = body.contentLength()
                var downloaded = 0L
                archiveFile.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16384)
                        while (true) {
                            val r = input.read(buf)
                            if (r <= 0) break
                            out.write(buf, 0, r)
                            downloaded += r
                            if (total > 0) {
                                onProgress((downloaded.toFloat() / total).coerceIn(0f, 1f) * 0.65f, "Downloaded ${WorkspaceStorageManager.formatBytes(downloaded)}")
                            }
                        }
                    }
                }
            }

            if (toolchain.bionicSysrootSha256.isNotBlank()) {
                onProgress(0.70f, "Verifying sysroot SHA-256...")
                val sha = storage.computeSha256(archiveFile)
                if (!sha.equals(toolchain.bionicSysrootSha256, ignoreCase = true)) {
                    archiveFile.delete()
                    return@withContext Result.failure(IllegalStateException("Sysroot SHA-256 checksum mismatch"))
                }
            }

            onProgress(0.75f, "Extracting executable-free target sysroot...")
            destDir.deleteRecursively()
            destDir.mkdirs()
            ArchiveExtractor.extract(archiveFile, destDir)
            archiveFile.delete()

            // Remove any unexpected executable ELF binaries so filesDir remains strictly data-only
            var removedExecs = 0
            destDir.walkTopDown().filter { it.isFile }.forEach { f ->
                val elf = NativeBridge.inspectElf(f.absolutePath)
                if (elf.validElf && (elf.summary.contains("ET_EXEC") || elf.summary.contains("ET_DYN"))) {
                    f.delete()
                    removedExecs++
                }
            }

            val triples = if (canonicalId.contains("riscv32")) {
                listOf("riscv32-esp-elf")
            } else {
                listOf("xtensa-esp-elf", "xtensa-esp32s3-elf", "xtensa-esp32-elf")
            }
            val layout = inspectSysrootRoots(listOf(destDir), triples)
            if (layout == null) {
                return@withContext Result.failure(IllegalStateException("Extracted archive does not contain valid headers/CRT sysroot layout"))
            }

            val summary = "Headers=${layout.includeDirs.size}, LibDirs=${layout.libDirs.size}, CRT=${layout.crtObjects.keys.joinToString(",")}" +
                if (removedExecs > 0) " (stripped $removedExecs executables)" else ""
            val entity = InstalledToolchainEntity(
                toolchainId = "${canonicalId}_sysroot",
                name = "${toolchain.name} Sysroot",
                version = toolchain.version,
                targetArch = "target-headers-and-static-crt",
                installPath = layout.rootDir.absolutePath,
                sizeBytes = storage.directorySize(destDir),
                status = ToolchainStatus.INSTALLED_UNVERIFIED.name,
                probeDiagnostic = summary,
            )
            toolchainDao.upsert(entity)
            refreshToolchainInventory()
            onProgress(1.0f, "Sysroot installed: $summary")
            Result.success(entity)
        } catch (t: Throwable) {
            archiveFile.delete()
            Result.failure(t)
        }
    }

    suspend fun removeToolchain(toolchainId: String) = withContext(Dispatchers.IO) {
        val canonicalId = canonicalIdFor(toolchainId)
        val idsToRemove = listOf(toolchainId, canonicalId, "${canonicalId}_sysroot") + aliasIdsFor(canonicalId)
        for (id in idsToRemove.distinct()) {
            val safeId = id.replace(":", "_").replace("/", "_")
            File(storage.toolchainsDir, safeId).deleteRecursively()
            File(storage.toolchainsDir, "${safeId}_sysroot").deleteRecursively()
            toolchainDao.deleteById(id)
        }
        refreshToolchainInventory()
    }

    private fun findExecutableBinary(toolName: String, searchDirs: List<File>): File? =
        findFirstExecutableInOrder(listOf(toolName), searchDirs)

    private fun baselineToolchains(): List<ToolchainInfo> = listOf(
        ToolchainInfo(
            id = "ardroid:builtin-avrcc",
            name = "ARDROID Bionic PIE Compiler (AVR + RP2040)",
            targetArch = "aarch64 / armv7a / x86_64 (Android Bionic PIE, 16KB aligned)",
            version = "1.0.0",
            description = "Bundled NDK-built CLI compiler packaged as jniLibs (nativeLibraryDir). Compiles freestanding Arduino/C code -> ATmega328P/2560/32U4 Intel HEX & RP2040/RP2350 Thumb-1 UF2 locally on API 29-36 without root.",
            binaries = listOf("ardroid-avrcc"),
        ),
        ToolchainInfo(
            id = "esp32:xtensa-esp32-elf-gcc",
            name = "Xtensa ESP32/S2/S3 GCC (esp-x32)",
            targetArch = "aarch64-linux-android (Bionic PIE in jniLibs + sysroot in filesDir)",
            version = "15.2.0_20251204",
            description = "Xtensa LX6/LX7 cross-compiler for ESP32, ESP32-S2, and ESP32-S3. Android requires Bionic PIE executables in jniLibs (nativeLibraryDir) paired with executable-free target headers/CRT sysroot. Upstream Espressif aarch64-linux-gnu archives are desktop glibc and blocked by SELinux W^X.",
            binaries = listOf("xtensa-esp-elf-g++", "xtensa-esp32s3-elf-g++", "xtensa-esp32-elf-g++", "xtensa-esp-elf-gcc", "xtensa-esp32s3-elf-gcc"),
            bionicSysrootUrl = PackageIndexParser.XTENSA_BIONIC_SYSROOT_URL,
        ),
        ToolchainInfo(
            id = "esp32:esp32s3-libs",
            name = "esp32s3-libs",
            targetArch = "all (ESP32-S3 static SDK archives & linker scripts)",
            version = "3.x",
            description = "Precompiled ESP-IDF static libraries (.a), SDK headers, flags/, ld/, and bootloader ELFs required to link ESP32-S3 Arduino sketches.",
            binaries = listOf("esp32s3-libs"),
        ),
        ToolchainInfo(
            id = "esp32:riscv32-esp-elf-gcc",
            name = "RISC-V ESP32-C3/C6 GCC (esp-rv32)",
            targetArch = "aarch64-linux-android (Bionic PIE in jniLibs + sysroot in filesDir)",
            version = "15.2.0_20251204",
            description = "RISC-V 32-bit cross-compiler for ESP32-C3 and ESP32-C6. Requires Bionic PIE executables in jniLibs + executable-free target sysroot.",
            binaries = listOf("riscv32-esp-elf-g++", "riscv32-esp-elf-gcc"),
            bionicSysrootUrl = PackageIndexParser.RISCV32_BIONIC_SYSROOT_URL,
        ),
        ToolchainInfo(
            id = "arduino:avr-gcc",
            name = "AVR-GCC + Binutils + AVR-LibC",
            targetArch = "aarch64-linux-gnu / android-arm64",
            version = "7.3.0-atmel3.6.1-arduino7",
            description = "Full GNU AVR C++20/STL cross-compiler for ATmega328P, ATmega2560, and ATmega32U4.",
            binaries = listOf("avr-g++", "avr-gcc", "avr-objcopy", "avr-size"),
        ),
        ToolchainInfo(
            id = "arduino:avrdude",
            name = "AVRDUDE CLI",
            targetArch = "aarch64-linux-android (USB OTG handled natively by ARDROID STK500)",
            version = "6.3.0-arduino17",
            description = "AVR flash programmer CLI. ARDROID also includes a built-in Kotlin STK500v1/v2/AVR109 USB OTG uploader requiring no external binary.",
            binaries = listOf("avrdude"),
        ),
        ToolchainInfo(
            id = "rp2040:arm-none-eabi-gcc",
            name = "ARM Embedded GCC (Pico / Pico 2)",
            targetArch = "aarch64-linux-gnu",
            version = "12.3.0-pqt",
            description = "ARM Cortex-M0+ (RP2040) and Cortex-M33 (RP2350) cross-compiler for Raspberry Pi Pico & Pico 2.",
            binaries = listOf("arm-none-eabi-g++", "arm-none-eabi-gcc", "arm-none-eabi-objcopy"),
        ),
        ToolchainInfo(
            id = "common:cmake-ninja",
            name = "CMake + Ninja Build Tools",
            targetArch = "aarch64-linux-android",
            version = "3.31 / 1.12",
            description = "Build orchestration tools for ESP-IDF and Raspberry Pi Pico SDK CMake projects.",
            binaries = listOf("cmake", "ninja"),
        ),
    )

    companion object {
        fun toJniLibName(toolName: String): String =
            "lib${toolName.replace('-', '_').replace('+', 'p')}.so"

        fun isJniPackagedBinary(file: File): Boolean =
            file.name.startsWith("lib") && file.name.endsWith(".so")

        fun isXtensaUnifiedBinary(file: File): Boolean {
            val n = file.name.lowercase()
            return n.contains("xtensa-esp-elf") || n.contains("xtensa_esp_elf") ||
                n.contains("xtensa-esp32s3-elf") || n.contains("xtensa_esp32s3_elf")
        }

        fun companionToolCandidates(compilerExecName: String, targetSuffix: String): List<String> {
            val isJni = compilerExecName.startsWith("lib") && compilerExecName.endsWith(".so")
            val normalizedBase = if (isJni) {
                compilerExecName.removePrefix("lib").removeSuffix(".so")
            } else {
                compilerExecName
            }
            val basePrefix = when {
                normalizedBase.endsWith("_gpp") -> normalizedBase.removeSuffix("gpp")
                normalizedBase.endsWith("_gcc") -> normalizedBase.removeSuffix("gcc")
                normalizedBase.endsWith("-g++") -> normalizedBase.removeSuffix("g++")
                normalizedBase.endsWith("-gcc") -> normalizedBase.removeSuffix("gcc")
                else -> normalizedBase.substringBeforeLast('-', normalizedBase.substringBeforeLast('_', normalizedBase)) +
                    if (isJni) "_" else "-"
            }
            val hyphenPrefix = basePrefix.replace('_', '-')
            val hyphenTool = "$hyphenPrefix$targetSuffix"
            val jniTool = toJniLibName(hyphenTool)
            return listOf(hyphenTool, jniTool).distinct()
        }

        /**
         * Pure helper inspecting extracted GCC sysroot directory trees (executable-free headers + static .a/CRT files).
         */
        fun inspectSysrootRoots(
            candidateRoots: List<File>,
            targetTriples: List<String>,
            mcuMultilibHints: List<String> = emptyList(),
        ): TargetSysrootLayout? {
            for (searchRoot in candidateRoots) {
                if (!searchRoot.isDirectory) continue
                val expandedRoots = buildList {
                    add(searchRoot)
                    searchRoot.listFiles()?.filter { it.isDirectory }?.forEach { sub ->
                        add(sub)
                        if (sub.name.endsWith("-sysroot", ignoreCase = true) ||
                            sub.name.contains("esp-elf", ignoreCase = true)
                        ) {
                            sub.listFiles()?.filter { it.isDirectory }?.forEach { nested -> add(nested) }
                        }
                    }
                }.distinct()

                for (root in expandedRoots) {
                    val matchedTriple = targetTriples.firstOrNull { triple ->
                        File(root, "$triple/include").isDirectory || File(root, "lib/gcc/$triple").isDirectory
                    } ?: continue

                    val includeDirs = linkedSetOf<File>()
                    val cppBase = File(root, "$matchedTriple/include/c++")
                    val rootCppBase = File(root, "include/c++")
                    val activeCppBase = when {
                        cppBase.isDirectory -> cppBase
                        rootCppBase.isDirectory -> rootCppBase
                        else -> null
                    }
                    activeCppBase?.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.firstOrNull()?.let { verDir ->
                        includeDirs.add(verDir)
                        val targetCppDir = File(verDir, matchedTriple)
                        if (targetCppDir.isDirectory) includeDirs.add(targetCppDir)
                        val backwardDir = File(verDir, "backward")
                        if (backwardDir.isDirectory) includeDirs.add(backwardDir)
                    }

                    val gccTripleDir = File(root, "lib/gcc/$matchedTriple")
                    val gccVerDir = gccTripleDir.listFiles()?.filter { it.isDirectory }?.sortedByDescending { it.name }?.firstOrNull()
                    if (gccVerDir != null) {
                        File(gccVerDir, "include").takeIf { it.isDirectory }?.let { includeDirs.add(it) }
                        File(gccVerDir, "include-fixed").takeIf { it.isDirectory }?.let { includeDirs.add(it) }
                    }
                    File(root, "$matchedTriple/sys-include").takeIf { it.isDirectory }?.let { includeDirs.add(it) }
                    File(root, "$matchedTriple/include").takeIf { it.isDirectory }?.let { includeDirs.add(it) }

                    val libDirs = linkedSetOf<File>()
                    val tripleLibDir = File(root, "$matchedTriple/lib")
                    for (hint in mcuMultilibHints) {
                        if (gccVerDir != null) {
                            File(gccVerDir, hint).takeIf { it.isDirectory }?.let { libDirs.add(it) }
                        }
                        File(tripleLibDir, hint).takeIf { it.isDirectory }?.let { libDirs.add(it) }
                    }
                    if (gccVerDir != null && gccVerDir.isDirectory) libDirs.add(gccVerDir)
                    if (tripleLibDir.isDirectory) libDirs.add(tripleLibDir)

                    val crtObjects = linkedMapOf<String, File>()
                    val crtNames = listOf("crti.o", "crtbegin.o", "crtend.o", "crtn.o", "crt0.o", "crt1-sim.o")
                    for (name in crtNames) {
                        val found = libDirs.firstNotNullOfOrNull { d -> File(d, name).takeIf { it.isFile } }
                        if (found != null) crtObjects[name] = found
                    }

                    if (includeDirs.isNotEmpty() || libDirs.isNotEmpty()) {
                        return TargetSysrootLayout(
                            rootDir = root,
                            includeDirs = includeDirs.toList(),
                            libDirs = libDirs.toList(),
                            crtObjects = crtObjects,
                        )
                    }
                }
            }
            return null
        }

        /**
         * Searches directories OUTERMOST (nativeLibraryDir -> customToolchainDir -> filesDir)
         * and candidate binary names INNERMOST so Bionic jniLibs executables are never shadowed
         * by legacy desktop binaries in app_data_file.
         */
        fun findFirstExecutableInOrder(candidates: List<String>, searchDirs: List<File>): File? {
            if (candidates.isEmpty()) return null
            for (dir in searchDirs) {
                if (!dir.exists()) continue
                for (toolName in candidates) {
                    val jniMappedName = toJniLibName(toolName)
                    val jniFile = File(dir, jniMappedName)
                    if (jniFile.isFile) return jniFile
                    val direct = File(dir, toolName)
                    if (direct.isFile) return direct
                    val binSub = File(dir, "bin/$toolName")
                    if (binSub.isFile) return binSub
                }
                val acceptedNames = candidates.flatMap { listOf(it, toJniLibName(it)) }.toSet()
                val matches = dir.walkTopDown().maxDepth(4).filter {
                    it.isFile && it.name in acceptedNames
                }.toList()
                if (matches.isNotEmpty()) {
                    for (toolName in candidates) {
                        val jniName = toJniLibName(toolName)
                        matches.firstOrNull { it.name == jniName || it.name == toolName }?.let { return it }
                    }
                }
            }
            return null
        }

        fun canonicalIdFor(id: String): String = when (id) {
            "esp32:esp-x32",
            "esp32:xtensa-esp32s3-elf-gcc",
            "esp32:xtensa-esp-elf-gcc" -> "esp32:xtensa-esp32-elf-gcc"
            "esp32:esp-rv32",
            "esp32:riscv32-esp32c3-elf-gcc" -> "esp32:riscv32-esp-elf-gcc"
            "rp2040:pqt-gcc" -> "rp2040:arm-none-eabi-gcc"
            else -> id
        }

        fun aliasIdsFor(canonicalId: String): List<String> = when (canonicalId) {
            "esp32:xtensa-esp32-elf-gcc" -> listOf(
                "esp32:esp-x32",
                "esp32:xtensa-esp32s3-elf-gcc",
                "esp32:xtensa-esp-elf-gcc",
            )
            "esp32:riscv32-esp-elf-gcc" -> listOf(
                "esp32:esp-rv32",
                "esp32:riscv32-esp32c3-elf-gcc",
            )
            "rp2040:arm-none-eabi-gcc" -> listOf("rp2040:pqt-gcc")
            else -> emptyList()
        }

        /**
         * Pure honest 6-state toolchain evaluator used both at runtime and in unit tests.
         * Never promotes a downloaded desktop glibc or unprobed archive to VERIFIED_EXECUTABLE
         * or VERIFIED_COMPILATION.
         */
        fun evaluateToolchainStatus(
            tc: ToolchainInfo,
            resolvedFile: File?,
            isChipSdkLibs: Boolean,
            sdkDirValid: Boolean,
            elfInfo: ElfInspection?,
            execProbe: NativeExecResult?,
            hasInstallRecord: Boolean,
            missingDependencies: List<String>,
            verifiedCompilationSummary: String?,
            instSizeBytes: Long = tc.sizeBytes,
            instVersion: String = tc.version,
        ): ToolchainInfo {
            if (isChipSdkLibs) {
                if (resolvedFile == null && !hasInstallRecord) {
                    return tc.copy(
                        status = ToolchainStatus.NOT_DOWNLOADED,
                        installedPath = null,
                        missingDependencies = missingDependencies,
                        probeDiagnostic = "Not installed locally.",
                    )
                }
                if (!sdkDirValid || missingDependencies.isNotEmpty()) {
                    return tc.copy(
                        status = ToolchainStatus.MISSING_DEPENDENCIES,
                        installedPath = resolvedFile?.absolutePath,
                        version = instVersion,
                        sizeBytes = instSizeBytes,
                        missingDependencies = missingDependencies,
                        elfInspectionSummary = "Static ESP-IDF target archives (.a), headers & linker scripts",
                        probeDiagnostic = "Missing dependencies: ${missingDependencies.joinToString(", ").ifBlank { "invalid SDK layout" }}",
                    )
                }
                if (!verifiedCompilationSummary.isNullOrBlank()) {
                    return tc.copy(
                        status = ToolchainStatus.VERIFIED_COMPILATION,
                        installedPath = resolvedFile?.absolutePath,
                        version = instVersion,
                        sizeBytes = instSizeBytes,
                        elfInspectionSummary = "Static ESP-IDF target archives (.a), headers & linker scripts",
                        probeDiagnostic = "Target MCU static SDK libs present & linked in verified build",
                        compilationVerificationSummary = verifiedCompilationSummary,
                    )
                }
                return tc.copy(
                    status = ToolchainStatus.INSTALLED_UNVERIFIED,
                    installedPath = resolvedFile?.absolutePath,
                    version = instVersion,
                    sizeBytes = instSizeBytes,
                    elfInspectionSummary = "Static ESP-IDF target archives (.a), headers & linker scripts",
                    probeDiagnostic = "SDK archives installed locally; not yet verified by an end-to-end ESP32 compilation",
                )
            }

            if (resolvedFile == null) {
                if (hasInstallRecord) {
                    val missingList = (listOfNotNull(tc.binaries.firstOrNull()) + missingDependencies).distinct()
                    return tc.copy(
                        status = ToolchainStatus.MISSING_DEPENDENCIES,
                        version = instVersion,
                        sizeBytes = instSizeBytes,
                        missingDependencies = missingList,
                        probeDiagnostic = "Extracted package is missing expected executable '${tc.binaries.firstOrNull() ?: tc.name}'",
                    )
                }
                return tc.copy(
                    status = ToolchainStatus.NOT_DOWNLOADED,
                    installedPath = null,
                    missingDependencies = missingDependencies,
                    probeDiagnostic = if (missingDependencies.isNotEmpty()) {
                        "Not downloaded (also missing: ${missingDependencies.joinToString(", ")})"
                    } else {
                        "Not downloaded"
                    },
                )
            }

            val elfSummary = elfInfo?.summary.orEmpty()
            val elfIncompatible = elfInfo != null && (!elfInfo.validElf || !elfInfo.isBionicCompatible)
            val linkerFailure = execProbe != null && execProbe.execveSucceeded && execProbe.exitCode != 0 &&
                (execProbe.output.contains("CANNOT LINK EXECUTABLE", true) ||
                    execProbe.output.contains("not found", true) ||
                    execProbe.output.contains("Exec format error", true))

            if (elfIncompatible || (execProbe != null && !execProbe.execveSucceeded) || linkerFailure) {
                val diag = when {
                    execProbe != null && !execProbe.execveSucceeded -> execProbe.errorReason
                    linkerFailure -> execProbe.output.lineSequence().firstOrNull().orEmpty()
                    else -> "Non-Android ELF / ABI mismatch (${elfSummary})"
                }
                return tc.copy(
                    status = ToolchainStatus.DOWNLOADED_INCOMPATIBLE,
                    installedPath = resolvedFile.absolutePath,
                    version = instVersion,
                    sizeBytes = instSizeBytes,
                    elfInspectionSummary = elfSummary,
                    probeDiagnostic = diag,
                    missingDependencies = missingDependencies,
                )
            }

            if (execProbe == null || !execProbe.execveSucceeded || execProbe.exitCode != 0) {
                return tc.copy(
                    status = ToolchainStatus.INSTALLED_UNVERIFIED,
                    installedPath = resolvedFile.absolutePath,
                    version = instVersion,
                    sizeBytes = instSizeBytes,
                    elfInspectionSummary = elfSummary,
                    probeDiagnostic = execProbe?.output?.lineSequence()?.firstOrNull()?.takeIf { it.isNotBlank() }
                        ?: execProbe?.errorReason?.takeIf { it.isNotBlank() }
                        ?: "Installed on disk; execution probe has not passed yet",
                    missingDependencies = missingDependencies,
                )
            }

            if (missingDependencies.isNotEmpty()) {
                return tc.copy(
                    status = ToolchainStatus.MISSING_DEPENDENCIES,
                    installedPath = resolvedFile.absolutePath,
                    version = instVersion,
                    sizeBytes = instSizeBytes,
                    elfInspectionSummary = elfSummary,
                    probeDiagnostic = "${execProbe.output.lineSequence().firstOrNull().orEmpty()} | Missing: ${missingDependencies.joinToString(", ")}",
                    missingDependencies = missingDependencies,
                )
            }

            val probeLine = execProbe.output.lineSequence().firstOrNull().orEmpty().ifBlank { "execve() exit=0" }
            if (!verifiedCompilationSummary.isNullOrBlank()) {
                return tc.copy(
                    status = ToolchainStatus.VERIFIED_COMPILATION,
                    installedPath = resolvedFile.absolutePath,
                    version = instVersion,
                    sizeBytes = instSizeBytes,
                    elfInspectionSummary = elfSummary,
                    probeDiagnostic = probeLine,
                    compilationVerificationSummary = verifiedCompilationSummary,
                )
            }

            return tc.copy(
                status = ToolchainStatus.VERIFIED_EXECUTABLE,
                installedPath = resolvedFile.absolutePath,
                version = instVersion,
                sizeBytes = instSizeBytes,
                elfInspectionSummary = elfSummary,
                probeDiagnostic = probeLine,
            )
        }
    }
}
