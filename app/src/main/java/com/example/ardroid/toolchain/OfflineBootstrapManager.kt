package com.example.ardroid.toolchain

import android.content.Context
import com.example.BuildConfig
import com.example.ardroid.boardmanager.BoardRepository
import com.example.ardroid.compiler.CompilerEngine
import com.example.ardroid.compiler.Esp32PartitionBuilder
import com.example.ardroid.core.model.OfflineArchiveKind
import com.example.ardroid.core.model.OfflineBundleArchive
import com.example.ardroid.core.model.OfflineBundleManifest
import com.example.ardroid.core.model.OfflineComponentStatus
import com.example.ardroid.core.model.OfflineSetupReport
import com.example.ardroid.core.model.OfflineToolchainComponentReport
import com.example.ardroid.core.model.ToolchainStatus
import com.example.ardroid.core.nativebridge.ElfInspection
import com.example.ardroid.core.nativebridge.NativeBridge
import com.example.ardroid.core.nativebridge.NativeExecResult
import com.example.ardroid.storage.ArchiveExtractor
import com.example.ardroid.storage.InstalledPackageDao
import com.example.ardroid.storage.InstalledPackageEntity
import com.example.ardroid.storage.InstalledToolchainDao
import com.example.ardroid.storage.InstalledToolchainEntity
import com.example.ardroid.storage.WorkspaceStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.File

/**
 * Automatic first-launch & upgrade bootstrap manager for Approach B offline distribution:
 * - Bionic PIE executable compilers live strictly inside nativeLibraryDir (`jniLibs/<abi>/lib*.so`)
 * - Compressed non-executable SDKs, sysroots, cores & partition CSVs live in `assets/ardroid_offline/`
 *   and are verified, extracted to `filesDir/ardroid_workspace/`, audited against SELinux W^X,
 *   registered in Room, and smoke-tested with real compiler invocations.
 */
class OfflineBootstrapManager(
    private val context: Context,
    private val storage: WorkspaceStorageManager,
    private val toolchainManager: ToolchainManager,
    private val boardRepository: BoardRepository,
    private val installedPackageDao: InstalledPackageDao,
    private val installedToolchainDao: InstalledToolchainDao,
) {
    suspend fun runFirstLaunchSetup(
        customToolchainDir: String = "",
        forceReextract: Boolean = false,
        onProgress: (Float, String) -> Unit,
    ): OfflineSetupReport = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        onProgress(0.05f, "Reading offline distribution manifest...")

        val manifest = loadManifestFromAssets()
        var extractedCount = 0
        var strippedExecsCount = 0
        var partitionsReady = false

        val totalArchives = manifest.archives.size.coerceAtLeast(1)
        for ((index, archive) in manifest.archives.withIndex()) {
            val basePct = 0.08f + (index.toFloat() / totalArchives.toFloat()) * 0.52f
            when (archive.kind) {
                OfflineArchiveKind.PARTITIONS -> {
                    onProgress(basePct, "Installing offline ESP32 partition tables...")
                    val count = extractPartitionAssets(archive.assetPath)
                    if (count > 0) extractedCount++
                    val defaultCsv = File(storage.offlinePartitionsDir, "default.csv")
                    partitionsReady = defaultCsv.isFile && runCatching {
                        Esp32PartitionBuilder.buildBinaryFromCsv(defaultCsv.readText()).size == 3072
                    }.getOrDefault(false)
                }

                OfflineArchiveKind.SYSROOT,
                OfflineArchiveKind.BOARD_CORE,
                OfflineArchiveKind.CHIP_SDK_LIBS,
                OfflineArchiveKind.LIBRARIES -> {
                    if (!assetFileExists(archive.assetPath)) continue
                    val destDir = File(storage.rootDir, archive.targetSubdir)
                    val alreadySatisfied = !forceReextract &&
                        shouldSkipArchiveExtraction(destDir, archive.requiredPaths, archive.sha256)
                    if (!alreadySatisfied) {
                        onProgress(basePct, "Extracting ${archive.displayName}...")
                        val res = extractBundledArchive(archive, destDir)
                        if (res.first) extractedCount++
                        strippedExecsCount += res.second
                    }
                    registerExtractedResource(archive, destDir)
                }
            }
        }

        onProgress(0.64f, "Auditing offline workspace & reloading board/toolchain catalogs...")
        boardRepository.loadCachedIndexesAndInstalledBoards()

        val components = mutableListOf<OfflineToolchainComponentReport>()
        val targetDefs = offlineTargetSpecs()
        for ((idx, spec) in targetDefs.withIndex()) {
            val pct = 0.68f + (idx.toFloat() / targetDefs.size.toFloat()) * 0.28f
            onProgress(pct, "Verifying ${spec.displayName}...")
            val report = verifySingleTarget(spec, customToolchainDir)
            components.add(report)
        }

        onProgress(0.98f, "Finalizing offline workspace summary...")
        val durationMs = System.currentTimeMillis() - startMs
        OfflineSetupReport(
            bundleVersion = manifest.bundleVersion,
            versionCode = BuildConfig.VERSION_CODE,
            completedAtMs = System.currentTimeMillis(),
            setupDurationMs = durationMs,
            extractedArchivesCount = extractedCount,
            strippedExecsCount = strippedExecsCount,
            partitionTablesReady = partitionsReady,
            totalWorkspaceBytes = storage.directorySize(storage.rootDir),
            components = components,
        )
    }

    private fun loadManifestFromAssets(): OfflineBundleManifest {
        return runCatching {
            context.assets.open(MANIFEST_ASSET_PATH).bufferedReader().use { reader ->
                parseManifest(reader.readText())
            }
        }.getOrElse {
            OfflineBundleManifest(
                bundleVersion = "${BuildConfig.VERSION_NAME}-offline",
                archives = emptyList(),
            )
        }
    }

    private fun extractPartitionAssets(assetDir: String): Int {
        val destDir = storage.offlinePartitionsDir.apply { mkdirs() }
        val files = runCatching { context.assets.list(assetDir)?.toList().orEmpty() }.getOrDefault(emptyList())
        var copied = 0
        for (fileName in files) {
            if (!fileName.endsWith(".csv", ignoreCase = true)) continue
            val outFile = File(destDir, fileName)
            val assetBytes = context.assets.open("$assetDir/$fileName").use { it.readBytes() }
            if (outFile.isFile && outFile.length() == assetBytes.size.toLong() &&
                outFile.readBytes().contentEquals(assetBytes)
            ) {
                continue
            }
            outFile.writeBytes(assetBytes)
            copied++
        }
        return copied
    }

    private fun assetFileExists(assetPath: String): Boolean {
        val parent = assetPath.substringBeforeLast('/', "")
        val name = assetPath.substringAfterLast('/')
        val entries = runCatching { context.assets.list(parent)?.toList().orEmpty() }.getOrDefault(emptyList())
        return name in entries
    }

    private fun extractBundledArchive(archive: OfflineBundleArchive, destDir: File): Pair<Boolean, Int> {
        val fileName = archive.assetPath.substringAfterLast('/')
        val tempFile = File(storage.tempCacheDir, "offline_${archive.id}_$fileName")
        return try {
            context.assets.open(archive.assetPath).use { input ->
                tempFile.outputStream().use { out -> input.copyTo(out) }
            }
            val actualSha = storage.computeSha256(tempFile)
            if (archive.sha256.isNotBlank() && !actualSha.equals(archive.sha256, ignoreCase = true)) {
                error("Offline asset SHA-256 mismatch for ${archive.displayName}")
            }
            destDir.deleteRecursively()
            destDir.mkdirs()
            ArchiveExtractor.extract(tempFile, destDir)
            val stripped = stripNonDataElfExecutables(destDir)
            recordExtractedArchiveSha256(destDir, archive.sha256.ifBlank { actualSha })
            true to stripped
        } finally {
            tempFile.delete()
        }
    }

    private suspend fun registerExtractedResource(archive: OfflineBundleArchive, destDir: File) {
        if (!destDir.exists()) return
        val sizeBytes = storage.directorySize(destDir)
        when (archive.kind) {
            OfflineArchiveKind.BOARD_CORE -> {
                if (archive.packageId.isNotBlank()) {
                    installedPackageDao.upsert(
                        InstalledPackageEntity(
                            packageId = archive.packageId,
                            maintainer = archive.maintainer.ifBlank { archive.packageId.substringBefore(':') },
                            name = archive.packageName.ifBlank { archive.displayName },
                            architecture = archive.architecture.ifBlank { archive.packageId.substringAfter(':') },
                            version = archive.version.ifBlank { "bundled" },
                            installPath = destDir.absolutePath,
                            sizeBytes = sizeBytes,
                            sha256 = archive.sha256,
                        )
                    )
                }
            }

            OfflineArchiveKind.SYSROOT -> {
                if (archive.toolchainId.isNotBlank()) {
                    val layout = ToolchainManager.inspectSysrootRoots(listOf(destDir), archive.targetTriples)
                    val summary = if (layout != null) {
                        "Headers=${layout.includeDirs.size}, LibDirs=${layout.libDirs.size}, CRT=${layout.crtObjects.keys.joinToString(",")}"
                    } else {
                        "Extracted sysroot directory"
                    }
                    installedToolchainDao.upsert(
                        InstalledToolchainEntity(
                            toolchainId = "${archive.toolchainId}_sysroot",
                            name = archive.displayName,
                            version = archive.version.ifBlank { "bundled" },
                            targetArch = "target-headers-and-static-crt",
                            installPath = (layout?.rootDir ?: destDir).absolutePath,
                            sizeBytes = sizeBytes,
                            status = ToolchainStatus.INSTALLED_UNVERIFIED.name,
                            probeDiagnostic = summary,
                        )
                    )
                }
            }

            OfflineArchiveKind.CHIP_SDK_LIBS -> {
                val tcId = archive.toolchainId.ifBlank { "esp32:${archive.architecture}-libs" }
                installedToolchainDao.upsert(
                    InstalledToolchainEntity(
                        toolchainId = tcId,
                        name = "${archive.architecture}-libs",
                        version = archive.version.ifBlank { "bundled" },
                        targetArch = "static-esp-idf-libs",
                        installPath = destDir.absolutePath,
                        sizeBytes = sizeBytes,
                        status = ToolchainStatus.INSTALLED_UNVERIFIED.name,
                        probeDiagnostic = "Bundled ESP-IDF static libs & linker scripts ready",
                    )
                )
            }

            OfflineArchiveKind.PARTITIONS, OfflineArchiveKind.LIBRARIES -> Unit
        }
    }

    private fun verifySingleTarget(spec: OfflineTargetSpec, customToolchainDir: String): OfflineToolchainComponentReport {
        val compilerExec = toolchainManager.resolveFirstExecutable(spec.compilerCandidates, customToolchainDir)
        val elfInfo: ElfInspection? = compilerExec?.let { NativeBridge.inspectElf(it.absolutePath) }
        val execProbe: NativeExecResult? = compilerExec?.let {
            NativeBridge.probeAndRun(it.absolutePath, listOf("--version"), storage.tempCacheDir.absolutePath)
        }
        val builtinExec = if (spec.supportsBuiltinAvrccFallback) {
            toolchainManager.resolveExecutable("ardroid-avrcc", customToolchainDir)
        } else null

        val stageCc1Plus = compilerExec?.let {
            toolchainManager.resolveCompanionInternalTool(it, "cc1plus", customToolchainDir)
        }
        val stageAs = compilerExec?.let {
            toolchainManager.resolveCompanionInternalTool(it, "as", customToolchainDir)
        }
        val stageLd = compilerExec?.let {
            toolchainManager.resolveCompanionInternalTool(it, "ld", customToolchainDir)
        }
        val isJniExec = compilerExec != null && ToolchainManager.isJniPackagedBinary(compilerExec)
        val hasStandardDriverLayout = compilerExec?.let { exec ->
            exec.parentFile?.let { File(it, "cc1plus").isFile } == true ||
                exec.parentFile?.parentFile?.let { root ->
                    File(root, "libexec").walkTopDown().maxDepth(4).any { it.isFile && it.name == "cc1plus" }
                } == true
        } == true

        val stagesReady = when {
            compilerExec == null -> false
            hasStandardDriverLayout -> true
            isJniExec -> stageCc1Plus != null && stageAs != null && stageLd != null
            else -> true
        }

        val dynPluginOk = if (spec.dynPluginMcu != null && compilerExec != null && ToolchainManager.isXtensaUnifiedBinary(compilerExec)) {
            toolchainManager.resolveDynConfigPlugin(spec.dynPluginMcu, customToolchainDir, compilerExec.parentFile) != null
        } else true

        val sysrootLayout = if (compilerExec != null && spec.sysrootTriples.isNotEmpty()) {
            toolchainManager.discoverTargetSysroot(compilerExec, spec.sysrootTriples, customToolchainDir, spec.multilibHints)
        } else null
        val sysrootReady = sysrootLayout != null || (!isJniExec && compilerExec != null && hasStandardDriverLayout)

        val coreReady = boardRepository.findInstalledPlatformTxt(spec.packageId) != null
        val sdkLibsDir = if (spec.esp32Mcu != null) boardRepository.findEsp32SdkDirForMcu(spec.esp32Mcu) else null
        val sdkLibsReady = spec.esp32Mcu == null || sdkLibsDir != null

        var smokePassed = false
        var smokeSummary = ""
        val compilerCompatible = compilerExec != null &&
            (elfInfo == null || (elfInfo.validElf && elfInfo.isBionicCompatible)) &&
            (execProbe != null && execProbe.execveSucceeded && execProbe.exitCode == 0)

        if (compilerCompatible && stagesReady && sysrootReady && dynPluginOk && compilerExec != null) {
            val smoke = runExternalCompilerSmokeTest(spec, compilerExec, stageCc1Plus, stageAs, sysrootLayout, sdkLibsDir, customToolchainDir)
            smokePassed = smoke.first
            smokeSummary = smoke.second
        } else if (builtinExec != null) {
            val builtinElf = NativeBridge.inspectElf(builtinExec.absolutePath)
            val builtinProbe = NativeBridge.probeAndRun(builtinExec.absolutePath, listOf("--version"), storage.tempCacheDir.absolutePath)
            if (builtinElf.validElf && builtinElf.isBionicCompatible && builtinProbe.execveSucceeded && builtinProbe.exitCode == 0) {
                val smoke = runBuiltinAvrccSmokeTest(spec, builtinExec)
                smokePassed = smoke.first
                smokeSummary = smoke.second
            }
        }

        return evaluateTargetReadiness(
            targetId = spec.targetId,
            displayName = spec.displayName,
            familyLabel = spec.familyLabel,
            compilerExec = compilerExec,
            elfInfo = elfInfo,
            execProbe = execProbe,
            stagesReady = stagesReady && dynPluginOk,
            sysrootReady = sysrootReady,
            coreReady = coreReady,
            sdkLibsReady = sdkLibsReady,
            builtinFallbackUsed = compilerExec == null && builtinExec != null,
            smokeTestPassed = smokePassed,
            smokeTestSummary = smokeSummary,
            requiredCompilerName = spec.compilerCandidates.first(),
            requiredSysrootLabel = spec.sysrootTriples.firstOrNull().orEmpty(),
            requiredPackageId = spec.packageId,
            requiredSdkLibsLabel = spec.esp32Mcu?.let { "${it}-libs" }.orEmpty(),
            dynPluginMcu = spec.dynPluginMcu,
            dynPluginReady = dynPluginOk,
        )
    }

    private fun runBuiltinAvrccSmokeTest(spec: OfflineTargetSpec, builtinExec: File): Pair<Boolean, String> {
        val workDir = File(storage.tempCacheDir, "offline_smoke_${spec.targetId}").apply {
            deleteRecursively()
            mkdirs()
        }
        return try {
            val src = File(workDir, "smoke.ino").apply {
                writeText(
                    """
                    void setup() { pinMode(LED_BUILTIN, OUTPUT); }
                    void loop() { digitalWrite(LED_BUILTIN, HIGH); delay(50); }
                    """.trimIndent()
                )
            }
            val outExt = if (spec.targetId == "avr") "hex" else "uf2"
            val mcuFlag = when (spec.targetId) {
                "rp2350" -> "rp2350"
                "rp2040" -> "rp2040"
                else -> "atmega328p"
            }
            val outFile = File(workDir, "smoke.$outExt")
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            val pb = ProcessBuilder(
                listOf(
                    builtinExec.absolutePath,
                    "-mmcu=$mcuFlag",
                    "-DF_CPU=${if (spec.targetId == "avr") "16000000L" else "133000000L"}",
                    src.absolutePath,
                    "-o",
                    outFile.absolutePath,
                )
            ).directory(workDir).redirectErrorStream(true)
            if (nativeLibDir.isNotBlank()) {
                pb.environment()["LD_LIBRARY_PATH"] = nativeLibDir
            }
            val proc = pb.start()
            val outText = proc.inputStream.bufferedReader().readText()
            val rc = proc.waitFor()
            if (rc != 0 || !outFile.isFile) {
                return false to "Built-in compiler exited $rc: ${outText.lineSequence().firstOrNull().orEmpty()}"
            }
            if (spec.targetId == "avr") {
                val inspect = NativeBridge.inspectIntelHex(outFile.readText())
                inspect.valid to if (inspect.valid) {
                    "Built-in libardroid_avrcc.so -> Intel HEX (${inspect.dataBytes}B flash)"
                } else {
                    inspect.errorMessage
                }
            } else {
                val uf2 = NativeBridge.verifyUf2(outFile.readBytes())
                uf2.valid to if (uf2.valid) {
                    "Built-in libardroid_avrcc.so -> UF2 (${uf2.blockCount} blocks, ${uf2.payloadBytes}B)"
                } else {
                    "UF2 verification failed"
                }
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun runExternalCompilerSmokeTest(
        spec: OfflineTargetSpec,
        compilerExec: File,
        stageCc1Plus: File?,
        stageAs: File?,
        sysrootLayout: TargetSysrootLayout?,
        sdkLibsDir: File?,
        customToolchainDir: String,
    ): Pair<Boolean, String> {
        val workDir = File(storage.tempCacheDir, "offline_ext_smoke_${spec.targetId}").apply {
            deleteRecursively()
            mkdirs()
        }
        return try {
            val cppFile = File(workDir, "smoke.cpp").apply {
                writeText(
                    """
                    #include <stdint.h>
                    extern "C" volatile uint32_t ardroid_smoke_val = 42;
                    int ardroid_smoke_add(int a, int b) { return a + b; }
                    """.trimIndent()
                )
            }
            val objFile = File(workDir, "smoke.o")
            val nativeLibDir = context.applicationInfo.nativeLibraryDir
            val dynPlugin = spec.dynPluginMcu?.let {
                toolchainManager.resolveDynConfigPlugin(it, customToolchainDir, compilerExec.parentFile)
            }

            if (ToolchainManager.isJniPackagedBinary(compilerExec) && stageCc1Plus != null && stageAs != null) {
                val asmFile = File(workDir, "smoke.s")
                val rawFlags = buildList {
                    if (dynPlugin != null && ToolchainManager.isXtensaUnifiedBinary(compilerExec)) {
                        add("-mdynconfig=${dynPlugin.absolutePath}")
                    }
                    when (spec.targetId) {
                        "avr" -> add("-mmcu=atmega328p")
                        "rp2040" -> {
                            add("-mcpu=cortex-m0plus")
                            add("-mthumb")
                        }
                        "rp2350" -> {
                            add("-mcpu=cortex-m33")
                            add("-mthumb")
                        }
                        "esp32c3" -> {
                            add("-march=rv32imc_zicsr_zifencei")
                            add("-mabi=ilp32")
                        }
                        "esp32c6" -> {
                            add("-march=rv32imac_zicsr_zifencei")
                            add("-mabi=ilp32")
                        }
                    }
                    add("-Os")
                    sysrootLayout?.includeDirs?.forEach {
                        add("-isystem")
                        add(it.absolutePath)
                    }
                    if (sdkLibsDir != null) {
                        val definesFile = File(sdkLibsDir, "flags/defines")
                        if (definesFile.isFile) add("@${definesFile.absolutePath}")
                    }
                }
                val expanded = CompilerEngine.expandResponseArgs(rawFlags)
                val cc1Cmd = listOf(stageCc1Plus.absolutePath, "-quiet") +
                    CompilerEngine.filterFlagsForCc1(expanded) +
                    listOf(cppFile.absolutePath, "-o", asmFile.absolutePath)
                val cc1Res = runSmokeProcess(cc1Cmd, workDir, nativeLibDir, dynPlugin)
                if (cc1Res.first != 0 || !asmFile.isFile) {
                    return false to "cc1plus failed (${cc1Res.first}): ${cc1Res.second.take(180)}"
                }
                val isRiscV = spec.targetId == "esp32c3" || spec.targetId == "esp32c6"
                val asFlags = buildList {
                    addAll(CompilerEngine.extractAsFlags(expanded, isRiscV))
                    when (spec.targetId) {
                        "avr" -> add("-mmcu=avr5")
                        "rp2040" -> add("-mcpu=cortex-m0plus")
                        "rp2350" -> add("-mcpu=cortex-m33")
                    }
                }
                val asCmd = listOf(stageAs.absolutePath) + asFlags + listOf(asmFile.absolutePath, "-o", objFile.absolutePath)
                val asRes = runSmokeProcess(asCmd, workDir, nativeLibDir, dynPlugin)
                if (asRes.first != 0 || !objFile.isFile) {
                    return false to "as failed (${asRes.first}): ${asRes.second.take(180)}"
                }
                return true to "GNU Bionic stages (${stageCc1Plus.name} -> ${stageAs.name}) compiled ${objFile.length()}B ELF object"
            }

            val cmd = buildList {
                add(compilerExec.absolutePath)
                if (dynPlugin != null && ToolchainManager.isXtensaUnifiedBinary(compilerExec)) {
                    add("-mdynconfig=${dynPlugin.absolutePath}")
                }
                add("-c")
                when (spec.targetId) {
                    "avr" -> add("-mmcu=atmega328p")
                    "rp2040" -> {
                        add("-mcpu=cortex-m0plus")
                        add("-mthumb")
                    }
                    "rp2350" -> {
                        add("-mcpu=cortex-m33")
                        add("-mthumb")
                    }
                    "esp32c3" -> {
                        add("-march=rv32imc_zicsr_zifencei")
                        add("-mabi=ilp32")
                    }
                    "esp32c6" -> {
                        add("-march=rv32imac_zicsr_zifencei")
                        add("-mabi=ilp32")
                    }
                }
                add("-Os")
                add(cppFile.absolutePath)
                add("-o")
                add(objFile.absolutePath)
            }
            val res = runSmokeProcess(cmd, workDir, nativeLibDir, dynPlugin)
            (res.first == 0 && objFile.isFile) to if (res.first == 0 && objFile.isFile) {
                "${compilerExec.name} compiled ${objFile.length()}B ELF object"
            } else {
                "Smoke failed (${res.first}): ${res.second.take(180)}"
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        } finally {
            workDir.deleteRecursively()
        }
    }

    private fun runSmokeProcess(
        cmd: List<String>,
        workDir: File,
        nativeLibDir: String,
        dynPlugin: File?,
    ): Pair<Int, String> {
        val pb = ProcessBuilder(cmd).directory(workDir).redirectErrorStream(true)
        if (nativeLibDir.isNotBlank()) {
            pb.environment()["LD_LIBRARY_PATH"] = nativeLibDir
        }
        if (dynPlugin != null) {
            pb.environment()["XTENSA_GNU_CONFIG"] = dynPlugin.absolutePath
        }
        val proc = pb.start()
        val text = proc.inputStream.bufferedReader().readText()
        val rc = proc.waitFor()
        return rc to text
    }

    private data class OfflineTargetSpec(
        val targetId: String,
        val displayName: String,
        val familyLabel: String,
        val compilerCandidates: List<String>,
        val sysrootTriples: List<String>,
        val multilibHints: List<String>,
        val packageId: String,
        val esp32Mcu: String? = null,
        val dynPluginMcu: String? = null,
        val supportsBuiltinAvrccFallback: Boolean = false,
    )

    private fun offlineTargetSpecs(): List<OfflineTargetSpec> = listOf(
        OfflineTargetSpec(
            targetId = "avr",
            displayName = "Arduino AVR (Uno / Nano / Mega 2560 / Leonardo)",
            familyLabel = "AVR",
            compilerCandidates = listOf("avr-g++", "avr-gcc"),
            sysrootTriples = listOf("avr"),
            multilibHints = listOf("avr5", "avr6", "avr4"),
            packageId = "arduino:avr",
            supportsBuiltinAvrccFallback = true,
        ),
        OfflineTargetSpec(
            targetId = "esp32",
            displayName = "Espressif ESP32 (Xtensa LX6)",
            familyLabel = "ESP32",
            compilerCandidates = listOf("xtensa-esp-elf-g++", "xtensa-esp32-elf-g++"),
            sysrootTriples = listOf("xtensa-esp-elf", "xtensa-esp32-elf"),
            multilibHints = listOf("esp32"),
            packageId = "esp32:esp32",
            esp32Mcu = "esp32",
            dynPluginMcu = "esp32",
        ),
        OfflineTargetSpec(
            targetId = "esp32s2",
            displayName = "Espressif ESP32-S2 (Xtensa LX7)",
            familyLabel = "ESP32-S2",
            compilerCandidates = listOf("xtensa-esp-elf-g++", "xtensa-esp32s2-elf-g++"),
            sysrootTriples = listOf("xtensa-esp-elf", "xtensa-esp32s2-elf"),
            multilibHints = listOf("esp32s2"),
            packageId = "esp32:esp32",
            esp32Mcu = "esp32s2",
            dynPluginMcu = "esp32s2",
        ),
        OfflineTargetSpec(
            targetId = "esp32s3",
            displayName = "Espressif ESP32-S3 (Xtensa LX7 Vector)",
            familyLabel = "ESP32-S3",
            compilerCandidates = listOf("xtensa-esp-elf-g++", "xtensa-esp32s3-elf-g++"),
            sysrootTriples = listOf("xtensa-esp-elf", "xtensa-esp32s3-elf"),
            multilibHints = listOf("esp32s3"),
            packageId = "esp32:esp32",
            esp32Mcu = "esp32s3",
            dynPluginMcu = "esp32s3",
        ),
        OfflineTargetSpec(
            targetId = "esp32c3",
            displayName = "Espressif ESP32-C3 (RISC-V RV32IMC)",
            familyLabel = "ESP32-C3",
            compilerCandidates = listOf("riscv32-esp-elf-g++", "riscv32-esp-elf-gcc"),
            sysrootTriples = listOf("riscv32-esp-elf"),
            multilibHints = listOf("rv32imc/ilp32", "rv32imc_zicsr_zifencei/ilp32", "esp32c3"),
            packageId = "esp32:esp32",
            esp32Mcu = "esp32c3",
        ),
        OfflineTargetSpec(
            targetId = "esp32c6",
            displayName = "Espressif ESP32-C6 (RISC-V RV32IMAC)",
            familyLabel = "ESP32-C6",
            compilerCandidates = listOf("riscv32-esp-elf-g++", "riscv32-esp-elf-gcc"),
            sysrootTriples = listOf("riscv32-esp-elf"),
            multilibHints = listOf("rv32imac/ilp32", "rv32imac_zicsr_zifencei/ilp32", "esp32c6"),
            packageId = "esp32:esp32",
            esp32Mcu = "esp32c6",
        ),
        OfflineTargetSpec(
            targetId = "rp2040",
            displayName = "Raspberry Pi Pico / RP2040 (ARM Cortex-M0+)",
            familyLabel = "RP2040",
            compilerCandidates = listOf("arm-none-eabi-g++", "arm-none-eabi-gcc"),
            sysrootTriples = listOf("arm-none-eabi"),
            multilibHints = listOf("thumb/v6-m/nofp"),
            packageId = "rp2040:rp2040",
            supportsBuiltinAvrccFallback = true,
        ),
        OfflineTargetSpec(
            targetId = "rp2350",
            displayName = "Raspberry Pi Pico 2 / RP2350 (ARM Cortex-M33)",
            familyLabel = "RP2350",
            compilerCandidates = listOf("arm-none-eabi-g++", "arm-none-eabi-gcc"),
            sysrootTriples = listOf("arm-none-eabi"),
            multilibHints = listOf("thumb/v8-m.main+fp/hard", "thumb/v8-m.main+fp/softfp"),
            packageId = "rp2040:rp2040",
            supportsBuiltinAvrccFallback = true,
        ),
    )

    companion object {
        const val MANIFEST_ASSET_PATH = "ardroid_offline/offline_bundle_manifest.json"
        private val jsonCodec = Json { ignoreUnknownKeys = true }

        const val ARCHIVE_SHA256_MARKER = ".ardroid_archive_sha256"

        const val ARCHIVE_SHA256_MARKER = ".ardroid_archive_sha256"

        fun parseManifest(rawJson: String): OfflineBundleManifest =
            jsonCodec.decodeFromString(rawJson)

        fun areRequiredPathsPresent(rootDir: File, requiredPaths: List<String>): Boolean {
            if (!rootDir.isDirectory) return false
            if (requiredPaths.isEmpty()) return rootDir.listFiles()?.isNotEmpty() == true
            return requiredPaths.all { rel ->
                val direct = File(rootDir, rel)
                direct.exists() || rootDir.walkTopDown().maxDepth(3).any { sub ->
                    sub.isDirectory && File(sub, rel).exists()
                }
            }
        }

        fun recordExtractedArchiveSha256(destDir: File, sha256: String) {
            if (sha256.isBlank()) return
            destDir.mkdirs()
            File(destDir, ARCHIVE_SHA256_MARKER).writeText(sha256.trim().lowercase() + "\n")
        }

        fun shouldSkipArchiveExtraction(
            destDir: File,
            requiredPaths: List<String>,
            expectedSha256: String,
        ): Boolean {
            if (!areRequiredPathsPresent(destDir, requiredPaths)) return false
            if (expectedSha256.isBlank()) return true
            val marker = File(destDir, ARCHIVE_SHA256_MARKER)
            if (!marker.isFile) return false
            return marker.readText().trim().equals(expectedSha256.trim(), ignoreCase = true)
        }

        fun recordExtractedArchiveSha256(destDir: File, sha256: String) {
            if (sha256.isBlank()) return
            destDir.mkdirs()
            File(destDir, ARCHIVE_SHA256_MARKER).writeText(sha256.trim().lowercase() + "\n")
        }

        fun shouldSkipArchiveExtraction(
            destDir: File,
            requiredPaths: List<String>,
            expectedSha256: String,
        ): Boolean {
            if (!areRequiredPathsPresent(destDir, requiredPaths)) return false
            if (expectedSha256.isBlank()) return true
            val marker = File(destDir, ARCHIVE_SHA256_MARKER)
            if (!marker.isFile) return false
            return marker.readText().trim().equals(expectedSha256.trim(), ignoreCase = true)
        }

        /**
         * Inspects a file header purely from bytes to detect ELF executables (`ET_EXEC = 2` or `ET_DYN = 3`).
         * Static libraries (`ET_REL` or `.a` ar archives), headers, and linker scripts return `false`.
         */
        fun isElfExecutableFile(file: File): Boolean {
            if (!file.isFile || file.length() < 20) return false
            return runCatching {
                file.inputStream().use { input ->
                    val hdr = ByteArray(20)
                    if (input.read(hdr) < 20) return@use false
                    if (hdr[0] != 0x7F.toByte() || hdr[1] != 'E'.code.toByte() ||
                        hdr[2] != 'L'.code.toByte() || hdr[3] != 'F'.code.toByte()
                    ) {
                        return@use false
                    }
                    val littleEndian = hdr[5].toInt() != 2
                    val eType = if (littleEndian) {
                        (hdr[16].toInt() and 0xFF) or ((hdr[17].toInt() and 0xFF) shl 8)
                    } else {
                        ((hdr[16].toInt() and 0xFF) shl 8) or (hdr[17].toInt() and 0xFF)
                    }
                    eType == 2 || eType == 3
                }
            }.getOrDefault(false)
        }

        /**
         * Enforces SELinux W^X hygiene by removing any executable/shared ELF files inside `filesDir`
         * after extracting sysroot or core archives.
         */
        fun stripNonDataElfExecutables(dir: File): Int {
            if (!dir.isDirectory) return 0
            var removed = 0
            dir.walkTopDown().filter { it.isFile }.forEach { file ->
                if (isElfExecutableFile(file)) {
                    if (file.delete()) removed++
                }
            }
            return removed
        }

        /**
         * Honest evaluator determining component status from actual bundled binaries, sysroots,
         * cores, chip SDKs, and real compilation smoke-test results.
         */
        fun evaluateTargetReadiness(
            targetId: String,
            displayName: String,
            familyLabel: String,
            compilerExec: File?,
            elfInfo: ElfInspection?,
            execProbe: NativeExecResult?,
            stagesReady: Boolean,
            sysrootReady: Boolean,
            coreReady: Boolean,
            sdkLibsReady: Boolean,
            builtinFallbackUsed: Boolean,
            smokeTestPassed: Boolean,
            smokeTestSummary: String,
            requiredCompilerName: String,
            requiredSysrootLabel: String,
            requiredPackageId: String,
            requiredSdkLibsLabel: String,
            dynPluginMcu: String? = null,
            dynPluginReady: Boolean = true,
        ): OfflineToolchainComponentReport {
            val elfBad = elfInfo != null && (!elfInfo.validElf || !elfInfo.isBionicCompatible)
            val probeFailed = execProbe != null && (!execProbe.execveSucceeded || execProbe.exitCode != 0)
            if (compilerExec != null && (elfBad || probeFailed)) {
                return OfflineToolchainComponentReport(
                    targetId = targetId,
                    displayName = displayName,
                    familyLabel = familyLabel,
                    status = OfflineComponentStatus.INCOMPATIBLE,
                    compilerReady = false,
                    sysrootReady = sysrootReady,
                    coreReady = coreReady,
                    sdkLibsReady = sdkLibsReady,
                    smokeTestPassed = false,
                    compilerPath = compilerExec.absolutePath,
                    elfSummary = elfInfo?.summary.orEmpty(),
                    smokeTestSummary = smokeTestSummary,
                    detail = execProbe?.errorReason?.ifBlank { "Incompatible ELF (${elfInfo?.summary.orEmpty()})" }
                        ?: "Incompatible ELF (${elfInfo?.summary.orEmpty()})",
                    missingItems = listOf("Android Bionic PIE $requiredCompilerName in jniLibs/arm64-v8a"),
                )
            }

            val missing = buildList {
                if (compilerExec == null) add("$requiredCompilerName in jniLibs")
                if (compilerExec != null && !stagesReady) add("compiler stages (cc1plus/as/ld)")
                if (dynPluginMcu != null && compilerExec != null && !dynPluginReady) add("libxtensa_${dynPluginMcu}.so")
                if (!sysrootReady && requiredSysrootLabel.isNotBlank()) add("$requiredSysrootLabel sysroot")
                if (!coreReady) add("$requiredPackageId core")
                if (!sdkLibsReady && requiredSdkLibsLabel.isNotBlank()) add(requiredSdkLibsLabel)
            }

            val compilerReady = compilerExec != null && stagesReady && dynPluginReady && !elfBad && !probeFailed
            val fullStackReady = compilerReady && sysrootReady && coreReady && sdkLibsReady && smokeTestPassed

            val status = when {
                fullStackReady -> OfflineComponentStatus.VERIFIED_READY
                builtinFallbackUsed && smokeTestPassed -> OfflineComponentStatus.PARTIAL_MISSING_RESOURCES
                compilerReady || sysrootReady || coreReady || sdkLibsReady -> OfflineComponentStatus.PARTIAL_MISSING_RESOURCES
                else -> OfflineComponentStatus.NOT_BUNDLED_IN_APK
            }

            val detail = when {
                fullStackReady -> "All components present and smoke test passed offline."
                builtinFallbackUsed && smokeTestPassed ->
                    "Built-in NDK freestanding C/Arduino compiler verified offline; full GNU toolchain & core (${missing.joinToString(", ")}) not bundled in this APK."
                missing.isEmpty() -> smokeTestSummary.ifBlank { "Smoke test did not pass." }
                else -> "Missing: ${missing.joinToString(", ")}"
            }

            return OfflineToolchainComponentReport(
                targetId = targetId,
                displayName = displayName,
                familyLabel = familyLabel,
                status = status,
                compilerReady = compilerReady || (builtinFallbackUsed && smokeTestPassed),
                sysrootReady = sysrootReady,
                coreReady = coreReady,
                sdkLibsReady = sdkLibsReady,
                smokeTestPassed = smokeTestPassed,
                compilerPath = compilerExec?.absolutePath.orEmpty(),
                elfSummary = elfInfo?.summary.orEmpty(),
                smokeTestSummary = smokeTestSummary,
                detail = detail,
                missingItems = missing,
            )
        }
    }
}
