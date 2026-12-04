package com.example.ardroid.compiler

import android.os.Build
import com.example.ardroid.boardmanager.BoardRepository
import com.example.ardroid.boardmanager.BoardsTxtParser
import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.BuildArtifact
import com.example.ardroid.core.model.BuildResult
import com.example.ardroid.core.model.DiagnosticItem
import com.example.ardroid.core.model.DiagnosticSeverity
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ProjectBuildSystem
import com.example.ardroid.core.nativebridge.NativeBridge
import com.example.ardroid.librarymanager.LibraryRepository
import com.example.ardroid.storage.BuildRecordDao
import com.example.ardroid.storage.BuildRecordEntity
import com.example.ardroid.storage.InstalledLibraryDao
import com.example.ardroid.storage.ProjectEntity
import com.example.ardroid.storage.WorkspaceStorageManager
import com.example.ardroid.toolchain.ToolchainManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicReference

class CompilerEngine(
    private val storage: WorkspaceStorageManager,
    private val boardRepository: BoardRepository,
    private val libraryRepository: LibraryRepository,
    private val installedLibraryDao: InstalledLibraryDao,
    private val toolchainManager: ToolchainManager,
    private val buildRecordDao: BuildRecordDao,
) {
    private val activeProcess = AtomicReference<Process?>(null)

    fun cancelCurrentBuild() {
        activeProcess.getAndSet(null)?.let { proc ->
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    proc.destroyForcibly()
                } else {
                    proc.destroy()
                }
            }
        }
    }

    suspend fun compileProject(
        project: ProjectEntity,
        board: BoardSpec,
        customToolchainDir: String,
        onLogLine: (String) -> Unit,
    ): BuildResult = withContext(Dispatchers.IO) {
        val startMs = System.currentTimeMillis()
        val console = StringBuilder()
        fun emit(line: String) {
            console.appendLine(line)
            onLogLine(line)
        }

        val buildSystem = runCatching { ProjectBuildSystem.valueOf(project.buildSystem) }
            .getOrDefault(ProjectBuildSystem.ARDUINO_SKETCH)
        val projectRoot = File(project.rootPath)
        val buildOutDir = File(storage.buildsDir, project.id).apply {
            deleteRecursively()
            mkdirs()
        }
        val objDir = File(buildOutDir, "obj").apply { mkdirs() }
        val sketchOutDir = File(buildOutDir, "sketch").apply { mkdirs() }

        emit("=== ARDROID Local Build Pipeline ===")
        emit("Project: ${project.name} (${buildSystem.label})")
        emit("Target Board: ${board.name} [${board.id}]")
        emit("MCU: ${board.mcu} @ ${board.cpuFreqMhz} MHz | Flash: ${board.flashKb} KB | RAM: ${board.ramKb} KB")
        emit("Native Engine: ${NativeBridge.engineInfo()}")

        var preprocessedPath: String? = null
        val diagnostics = mutableListOf<DiagnosticItem>()
        val artifacts = mutableListOf<BuildArtifact>()

        try {
            currentCoroutineContext().ensureActive()

            // Step 1: Collect source files
            val allFiles = projectRoot.walkTopDown().filter { it.isFile }.toList()
            val inoFiles = allFiles.filter { it.extension.equals("ino", true) }
                .sortedWith(compareBy<File> { !it.name.equals("${project.name}.ino", true) }.thenBy { it.name })
            val cFiles = allFiles.filter { it.extension.equals("c", true) }
            val cppFiles = allFiles.filter { it.extension.lowercase() in setOf("cpp", "cxx") }
            val headerFiles = allFiles.filter { it.extension.lowercase() in setOf("h", "hpp") }

            // Step 2: Preprocess .ino sketch using C++20 native preprocessor
            val detectedIncludes = linkedSetOf<String>()
            if (buildSystem == ProjectBuildSystem.ARDUINO_SKETCH && inoFiles.isNotEmpty()) {
                val combined = buildString {
                    for (f in inoFiles) {
                        append("// File: ${f.name}\n")
                        append(f.readText())
                        append("\n")
                    }
                }
                val preprocessed = NativeBridge.preprocessSketch(project.name, combined, 0)
                val outCpp = File(sketchOutDir, "${project.name}.ino.cpp")
                outCpp.writeText(preprocessed)
                preprocessedPath = outCpp.absolutePath
                emit("[PREPROC] Generated ${outCpp.name} (${preprocessed.length} bytes)")

                // Extract #include <...> names
                Regex("""#include\s*[<"]([^>"]+)[>"]""").findAll(combined).forEach { m ->
                    detectedIncludes.add(m.groupValues[1])
                }
            } else {
                (cFiles + cppFiles + headerFiles).forEach { f ->
                    Regex("""#include\s*[<"]([^>"]+)[>"]""").findAll(f.readText()).forEach { m ->
                        detectedIncludes.add(m.groupValues[1])
                    }
                }
            }

            // Step 3: Resolve installed libraries
            val installedLibs = installedLibraryDao.getAll()
            val libIncludeDirs = mutableListOf<File>()
            val matchedLibRoots = linkedSetOf<File>()
            val standardHeaders = setOf(
                "Arduino.h", "stdio.h", "stdint.h", "stdbool.h", "stdlib.h", "string.h", "math.h",
                "pico/stdlib.h", "freertos/FreeRTOS.h", "freertos/task.h", "esp_chip_info.h",
                "Wire.h", "SPI.h", "WiFi.h", "EEPROM.h",
            )
            val projectHeaderNames = headerFiles.map { it.name }.toSet()

            for (inc in detectedIncludes) {
                if (inc in projectHeaderNames || inc in standardHeaders) continue
                val matchedLib = installedLibs.firstOrNull { lib ->
                    val libRoot = File(lib.installPath)
                    val srcDir = File(libRoot, "src").takeIf { it.isDirectory } ?: libRoot
                    File(srcDir, inc).exists() || File(libRoot, inc).exists()
                }
                if (matchedLib != null) {
                    val libRoot = File(matchedLib.installPath)
                    val srcDir = File(libRoot, "src").takeIf { it.isDirectory } ?: libRoot
                    if (libIncludeDirs.none { it.absolutePath == srcDir.absolutePath }) {
                        libIncludeDirs.add(srcDir)
                    }
                    matchedLibRoots.add(libRoot)
                    val archs = matchedLib.architectures.split(',').map { it.trim().lowercase() }
                    if (archs.isNotEmpty() && !archs.contains("*") && !archs.contains(board.architecture.lowercase())) {
                        emit("[WARN] Library '${matchedLib.name}' declares architectures ${matchedLib.architectures}, may be incompatible with ${board.architecture}")
                    } else {
                        emit("[LIB] Resolved <$inc> -> ${matchedLib.name} v${matchedLib.version}")
                    }
                }
            }

            // Step 4: Check board package core & platform.txt
            val platformTxtFile = boardRepository.findInstalledPlatformTxt(board.packageId)
            val platformProps = if (platformTxtFile != null) {
                emit("[CORE] Loaded platform.txt: ${platformTxtFile.absolutePath}")
                BoardsTxtParser.parseKeyValueFile(platformTxtFile.readText())
            } else {
                emit("[CORE] Board package '${board.packageId}' is not installed locally in packagesDir.")
                emptyMap()
            }

            val coreDir = platformTxtFile?.parentFile?.let { File(it, "cores/${board.buildCore}") }
            val variantDir = platformTxtFile?.parentFile?.let { File(it, "variants/${board.buildVariant}") }

            // Step 5: Locate required executable toolchain binaries
            val compilerCandidates = when (board.family) {
                PlatformFamily.ARDUINO_AVR -> listOf("avr-g++")
                PlatformFamily.ESP32 -> {
                    val mcu = board.mcu.lowercase()
                    when {
                        mcu.contains("c3") || mcu.contains("c6") || mcu.contains("c2") ||
                            mcu.contains("h2") || mcu.contains("c5") || mcu.contains("p4") -> listOf("riscv32-esp-elf-g++")
                        mcu.contains("s3") -> listOf("xtensa-esp32s3-elf-g++", "xtensa-esp-elf-g++")
                        mcu.contains("s2") -> listOf("xtensa-esp32s2-elf-g++", "xtensa-esp-elf-g++")
                        else -> listOf("xtensa-esp32-elf-g++", "xtensa-esp-elf-g++")
                    }
                }
                PlatformFamily.RP_PICO, PlatformFamily.RP_PICO2 -> {
                    if (buildSystem == ProjectBuildSystem.PICO_SDK_CMAKE) listOf("cmake") else listOf("arm-none-eabi-g++")
                }
            }
            val requiredCompilerBin = compilerCandidates.first()

            val compilerExec = toolchainManager.resolveFirstExecutable(compilerCandidates, customToolchainDir)
            val builtinCompilerExec = if (
                compilerExec == null &&
                buildSystem != ProjectBuildSystem.PICO_SDK_CMAKE &&
                buildSystem != ProjectBuildSystem.ESP_IDF_CMAKE &&
                board.family in setOf(PlatformFamily.ARDUINO_AVR, PlatformFamily.RP_PICO, PlatformFamily.RP_PICO2)
            ) {
                toolchainManager.resolveExecutable("ardroid-avrcc", customToolchainDir)
            } else null

            if (compilerExec == null && builtinCompilerExec != null) {
                val elfInfo = NativeBridge.inspectElf(builtinCompilerExec.absolutePath)
                val probe = NativeBridge.probeAndRun(
                    builtinCompilerExec.absolutePath,
                    listOf("--version"),
                    buildOutDir.absolutePath,
                )
                if (!probe.execveSucceeded) {
                    emit("[ERROR] Bundled NDK compiler execve() failed: ${probe.errorReason}")
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, probe.exitCode, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "EXECVE_BLOCKED",
                    )
                }
                emit("[TOOLCHAIN] External '$requiredCompilerBin' not installed.")
                emit("[TOOLCHAIN] Using bundled NDK Bionic PIE compiler: ${builtinCompilerExec.name}")
                emit("[ELF] ${elfInfo.summary}")
                emit("[INFO] ${probe.output.lineSequence().firstOrNull().orEmpty()}")
                emit("[SCOPE] Freestanding Arduino/C AVR & RP2040 codegen active (GPIO, delay, Serial, control flow, arithmetic). Unsupported external C++ headers/STL will emit explicit diagnostics.")

                val inputSources = buildList {
                    if (preprocessedPath != null) add(preprocessedPath)
                    cppFiles.forEach { add(it.absolutePath) }
                    cFiles.forEach { add(it.absolutePath) }
                }
                if (inputSources.isEmpty()) {
                    emit("[ERROR] No .ino/.c/.cpp source files in project.")
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, 1, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "NO_SOURCES",
                    )
                }

                val primaryOutFile = if (board.family == PlatformFamily.ARDUINO_AVR) {
                    File(buildOutDir, "${project.name}.hex")
                } else {
                    File(buildOutDir, "${project.name}.uf2")
                }

                val cmd = buildList {
                    add(builtinCompilerExec.absolutePath)
                    add("-mmcu=${board.mcu}")
                    add("-DF_CPU=${board.cpuFreqMhz}000000L")
                    add("-DARDUINO=10819")
                    add("-DARDUINO_${board.buildBoard}")
                    add("-I${projectRoot.absolutePath}")
                    libIncludeDirs.forEach { add("-I${it.absolutePath}") }
                    addAll(inputSources)
                    add("-o")
                    add(primaryOutFile.absolutePath)
                }
                emit("[CC] ${builtinCompilerExec.name} -mmcu=${board.mcu} -> ${primaryOutFile.name}")
                val rc = runProcessStreaming(cmd, projectRoot, ::emit)
                parseGccDiagnostics(console.toString(), diagnostics)
                if (rc != 0) {
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, rc, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "COMPILE_ERROR",
                    )
                }

                if (board.family == PlatformFamily.ARDUINO_AVR && primaryOutFile.exists()) {
                    val inspect = NativeBridge.inspectIntelHex(primaryOutFile.readText())
                    artifacts.add(
                        BuildArtifact(
                            fileName = primaryOutFile.name,
                            absolutePath = primaryOutFile.absolutePath,
                            format = "IHEX",
                            sizeBytes = primaryOutFile.length(),
                            isValid = inspect.valid,
                            summary = if (inspect.valid) "Flash payload: ${inspect.dataBytes} bytes (${board.flashKb} KB max)" else inspect.errorMessage,
                        )
                    )
                } else if (primaryOutFile.exists()) {
                    val ver = NativeBridge.verifyUf2(primaryOutFile.readBytes())
                    artifacts.add(
                        BuildArtifact(
                            fileName = primaryOutFile.name,
                            absolutePath = primaryOutFile.absolutePath,
                            format = "UF2",
                            sizeBytes = primaryOutFile.length(),
                            isValid = ver.valid,
                            summary = "${ver.blockCount} UF2 blocks (${ver.payloadBytes} bytes @ 0x${ver.baseAddress.toString(16)})",
                        )
                    )
                }

                if (artifacts.isEmpty()) {
                    emit("[ERROR] Bundled compiler exited 0 without producing output artifact.")
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, 1, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "NO_ARTIFACT",
                    )
                }
                emit("=== Build Succeeded (${System.currentTimeMillis() - startMs} ms) ===")
                return@withContext recordAndReturn(
                    project, board, buildSystem, true, 0, startMs, console.toString(),
                    diagnostics, artifacts, preprocessedPath, null,
                    verifiedToolchainId = "ardroid:builtin-avrcc",
                    verifiedCompilationSummary = "Compiled ${board.mcu} -> ${primaryOutFile.name} (${primaryOutFile.length()} bytes)",
                )
            }

            if (compilerExec == null) {
                val sdkDirCheck = if (board.family == PlatformFamily.ESP32) boardRepository.findEsp32SdkDir(board) else null
                val msg = buildString {
                    appendLine("[ERROR] Required compiler binary '$requiredCompilerBin' (or compatible alias ${compilerCandidates.joinToString(" / ")}) is not installed or not executable on this device.")
                    appendLine("Board package installed: ${platformTxtFile != null}")
                    if (board.family == PlatformFamily.ESP32) {
                        appendLine("Target SDK libs (${board.mcu}-libs) installed: ${sdkDirCheck != null}")
                        appendLine("ESP32 Note: Official Espressif 'esp-x32' Linux-ARM64 archives target desktop glibc (/lib/ld-linux-aarch64.so.1) rather than Android Bionic (/system/bin/linker64), and upstream NDK Clang does not include the Xtensa backend.")
                    }
                    appendLine("Target SDK W^X note: Android API 29+ forbids executing downloaded binaries from app_data_file (filesDir). Only Bionic PIE executables in nativeLibraryDir (jniLibs) are executable under SELinux W^X.")
                    appendLine("Action: Open Toolchains tab to inspect toolchain compatibility or supply an Android Bionic PIE build in jniLibs / custom toolchain path.")
                }
                emit(msg)
                diagnostics.add(
                    DiagnosticItem(
                        file = project.activeFileRelativePath,
                        line = 1,
                        column = 1,
                        severity = DiagnosticSeverity.ERROR,
                        message = "Missing local compiler binary '$requiredCompilerBin'",
                    )
                )
                return@withContext recordAndReturn(
                    project, board, buildSystem, false, 127, startMs, console.toString(),
                    diagnostics, artifacts, preprocessedPath, "MISSING_TOOLCHAIN",
                )
            }

            // Probe binary via native ELF/execve check first
            val elfInfo = NativeBridge.inspectElf(compilerExec.absolutePath)
            val probe = NativeBridge.probeAndRun(
                compilerExec.absolutePath,
                listOf("--version"),
                buildOutDir.absolutePath,
            )
            if (!probe.execveSucceeded || (elfInfo.validElf && !elfInfo.isBionicCompatible)) {
                emit("[ERROR] Compiler binary at ${compilerExec.absolutePath} is not compatible or blocked on Android.")
                if (elfInfo.summary.isNotBlank()) emit("[ELF] ${elfInfo.summary}")
                if (probe.errorReason.isNotBlank()) emit(probe.errorReason)
                if (board.family == PlatformFamily.ESP32) {
                    val sdkDirCheck = boardRepository.findEsp32SdkDir(board)
                    emit("Board package installed: ${platformTxtFile != null}")
                    emit("Target SDK libs (${board.mcu}-libs) installed: ${sdkDirCheck != null}")
                }
                diagnostics.add(
                    DiagnosticItem(
                        file = project.activeFileRelativePath,
                        line = 1,
                        column = 1,
                        severity = DiagnosticSeverity.ERROR,
                        message = probe.errorReason.ifBlank { "Incompatible ELF / ABI: ${elfInfo.summary}" },
                    )
                )
                return@withContext recordAndReturn(
                    project, board, buildSystem, false, probe.exitCode, startMs, console.toString(),
                    diagnostics, artifacts, preprocessedPath, "EXECVE_BLOCKED",
                )
            }
            emit("[TOOLCHAIN] ${compilerExec.name}: ${probe.output.lineSequence().firstOrNull().orEmpty()}")

            // Step 6: Execute real compilation according to build system
            if (buildSystem == ProjectBuildSystem.PICO_SDK_CMAKE || buildSystem == ProjectBuildSystem.ESP_IDF_CMAKE) {
                val cmakeExec = toolchainManager.resolveExecutable("cmake", customToolchainDir)
                val ninjaExec = toolchainManager.resolveExecutable("ninja", customToolchainDir)
                if (cmakeExec == null) {
                    emit("[ERROR] CMake binary not found for ${buildSystem.label}.")
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, 127, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "MISSING_CMAKE",
                    )
                }
                val cmakeArgs = mutableListOf(
                    cmakeExec.absolutePath,
                    "-S", projectRoot.absolutePath,
                    "-B", buildOutDir.absolutePath,
                )
                if (ninjaExec != null) {
                    cmakeArgs.addAll(listOf("-G", "Ninja", "-DCMAKE_MAKE_PROGRAM=${ninjaExec.absolutePath}"))
                }
                val cfgCode = runProcessStreaming(cmakeArgs, projectRoot, ::emit)
                if (cfgCode != 0) {
                    parseGccDiagnostics(console.toString(), diagnostics)
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, cfgCode, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "CMAKE_CONFIGURE_FAILED",
                    )
                }
                val buildCode = runProcessStreaming(
                    listOf(cmakeExec.absolutePath, "--build", buildOutDir.absolutePath),
                    projectRoot,
                    ::emit,
                )
                parseGccDiagnostics(console.toString(), diagnostics)
                if (buildCode != 0) {
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, buildCode, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "BUILD_FAILED",
                    )
                }
                collectProducedArtifacts(buildOutDir, board, artifacts)
            } else if (board.family == PlatformFamily.ESP32) {
                val espOk = compileEsp32ArduinoProject(
                    project = project,
                    board = board,
                    projectRoot = projectRoot,
                    buildOutDir = buildOutDir,
                    objDir = objDir,
                    preprocessedPath = preprocessedPath,
                    cFiles = cFiles,
                    cppFiles = cppFiles,
                    libIncludeDirs = libIncludeDirs,
                    matchedLibRoots = matchedLibRoots.toList(),
                    coreDir = coreDir,
                    variantDir = variantDir,
                    platformTxtFile = platformTxtFile,
                    compilerExec = compilerExec,
                    customToolchainDir = customToolchainDir,
                    diagnostics = diagnostics,
                    artifacts = artifacts,
                    console = console,
                    emit = ::emit,
                )
                if (!espOk) {
                    val failCat = if (diagnostics.any { it.message.contains("link", true) }) "LINK_ERROR" else "COMPILE_ERROR"
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, 1, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, failCat,
                    )
                }
            } else {
                // Arduino / C++ direct compilation via resolved GCC toolchain
                val cCompiler = resolveSiblingOrTool(compilerExec, "g++", "gcc", customToolchainDir) ?: compilerExec
                val objcopyExec = resolveSiblingOrTool(compilerExec, "g++", "objcopy", customToolchainDir)

                val commonFlags = buildList {
                    if (board.family == PlatformFamily.ARDUINO_AVR) {
                        add("-mmcu=${board.mcu}")
                        add("-DF_CPU=${board.cpuFreqMhz}000000L")
                        add("-DARDUINO=10819")
                        add("-DARDUINO_${board.buildBoard}")
                        add("-DARDUINO_ARCH_AVR")
                        add("-Os")
                        add("-ffunction-sections")
                        add("-fdata-sections")
                    } else {
                        add("-DF_CPU=${board.cpuFreqMhz}000000L")
                        add("-DARDUINO=10819")
                        add("-DARDUINO_${board.buildBoard}")
                        add("-Os")
                    }
                    add("-I${projectRoot.absolutePath}")
                    if (coreDir != null && coreDir.isDirectory) add("-I${coreDir.absolutePath}")
                    if (variantDir != null && variantDir.isDirectory) add("-I${variantDir.absolutePath}")
                    libIncludeDirs.forEach { add("-I${it.absolutePath}") }
                    if (project.customBuildFlags.isNotBlank()) {
                        addAll(project.customBuildFlags.split(Regex("\\s+")).filter { it.isNotBlank() })
                    }
                    val extraFlags = platformProps["compiler.cpp.flags"]
                    if (!extraFlags.isNullOrBlank()) {
                        emit("[FLAGS] platform.txt compiler.cpp.flags detected")
                    }
                }

                val objectFiles = mutableListOf<File>()
                val libSources = collectLibrarySourceFiles(matchedLibRoots)
                val sourcesToCompile = buildList {
                    if (preprocessedPath != null) add(File(preprocessedPath))
                    addAll(cppFiles)
                    addAll(cFiles)
                    addAll(libSources)
                }

                for ((srcIdx, src) in sourcesToCompile.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val objFile = File(objDir, "${srcIdx}_${src.name}.o")
                    val isC = src.extension.equals("c", true)
                    val cc = if (isC) cCompiler else compilerExec
                    val cmd = buildList {
                        add(cc.absolutePath)
                        add("-c")
                        add(if (isC) "-std=gnu11" else "-std=gnu++17")
                        addAll(commonFlags)
                        add(src.absolutePath)
                        add("-o")
                        add(objFile.absolutePath)
                    }
                    emit("[CC] ${cc.name} ${src.name}")
                    val rc = runProcessStreaming(cmd, projectRoot, ::emit)
                    if (rc != 0) {
                        parseGccDiagnostics(console.toString(), diagnostics)
                        return@withContext recordAndReturn(
                            project, board, buildSystem, false, rc, startMs, console.toString(),
                            diagnostics, artifacts, preprocessedPath, "COMPILE_ERROR",
                        )
                    }
                    objectFiles.add(objFile)
                }

                // Link ELF
                val elfFile = File(buildOutDir, "${project.name}.elf")
                val linkCmd = buildList {
                    add(cCompiler.absolutePath)
                    if (board.family == PlatformFamily.ARDUINO_AVR) add("-mmcu=${board.mcu}")
                    add("-Wl,--gc-sections")
                    add("-o")
                    add(elfFile.absolutePath)
                    objectFiles.forEach { add(it.absolutePath) }
                    add("-lm")
                }
                emit("[LD] Linking ${elfFile.name}")
                val linkRc = runProcessStreaming(linkCmd, projectRoot, ::emit)
                if (linkRc != 0) {
                    parseGccDiagnostics(console.toString(), diagnostics)
                    return@withContext recordAndReturn(
                        project, board, buildSystem, false, linkRc, startMs, console.toString(),
                        diagnostics, artifacts, preprocessedPath, "LINK_ERROR",
                    )
                }

                // Generate HEX / BIN / UF2 via objcopy + native C++ UF2 generator
                if (objcopyExec != null && elfFile.exists()) {
                    if (board.family == PlatformFamily.ARDUINO_AVR) {
                        val hexFile = File(buildOutDir, "${project.name}.hex")
                        val ocRc = runProcessStreaming(
                            listOf(objcopyExec.absolutePath, "-O", "ihex", "-R", ".eeprom", elfFile.absolutePath, hexFile.absolutePath),
                            projectRoot,
                            ::emit,
                        )
                        if (ocRc == 0 && hexFile.exists()) {
                            val inspect = NativeBridge.inspectIntelHex(hexFile.readText())
                            artifacts.add(
                                BuildArtifact(
                                    fileName = hexFile.name,
                                    absolutePath = hexFile.absolutePath,
                                    format = "IHEX",
                                    sizeBytes = hexFile.length(),
                                    isValid = inspect.valid,
                                    summary = if (inspect.valid) "Flash payload: ${inspect.dataBytes} bytes (${board.flashKb} KB max)" else inspect.errorMessage,
                                )
                            )
                        }
                    } else {
                        val binFile = File(buildOutDir, "${project.name}.bin")
                        val ocRc = runProcessStreaming(
                            listOf(objcopyExec.absolutePath, "-O", "binary", elfFile.absolutePath, binFile.absolutePath),
                            projectRoot,
                            ::emit,
                        )
                        if (ocRc == 0 && binFile.exists()) {
                            artifacts.add(
                                BuildArtifact(
                                    fileName = binFile.name,
                                    absolutePath = binFile.absolutePath,
                                    format = "BIN",
                                    sizeBytes = binFile.length(),
                                    isValid = binFile.length() > 0,
                                    summary = "Raw binary: ${binFile.length()} bytes",
                                )
                            )
                            if (board.uf2FamilyId != 0L) {
                                val uf2Bytes = NativeBridge.buildUf2(binFile.readBytes(), 0x10000000L, board.uf2FamilyId)
                                if (uf2Bytes != null) {
                                    val uf2File = File(buildOutDir, "${project.name}.uf2")
                                    uf2File.writeBytes(uf2Bytes)
                                    val ver = NativeBridge.verifyUf2(uf2Bytes)
                                    artifacts.add(
                                        BuildArtifact(
                                            fileName = uf2File.name,
                                            absolutePath = uf2File.absolutePath,
                                            format = "UF2",
                                            sizeBytes = uf2File.length(),
                                            isValid = ver.valid,
                                            summary = "${ver.blockCount} UF2 blocks (${ver.payloadBytes} bytes)",
                                        )
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (artifacts.isEmpty()) {
                emit("[ERROR] Build finished without producing flashable firmware artifact (.hex/.bin/.uf2).")
                return@withContext recordAndReturn(
                    project, board, buildSystem, false, 1, startMs, console.toString(),
                    diagnostics, artifacts, preprocessedPath, "NO_ARTIFACT",
                )
            }

            val resolvedId = when {
                buildSystem == ProjectBuildSystem.PICO_SDK_CMAKE || buildSystem == ProjectBuildSystem.ESP_IDF_CMAKE -> "common:cmake-ninja"
                board.family == PlatformFamily.ARDUINO_AVR -> "arduino:avr-gcc"
                board.family == PlatformFamily.ESP32 && (board.mcu.contains("c3", true) || board.mcu.contains("c6", true)) -> "esp32:riscv32-esp-elf-gcc"
                board.family == PlatformFamily.ESP32 -> "esp32:xtensa-esp32-elf-gcc"
                else -> "rp2040:arm-none-eabi-gcc"
            }
            val verifiedDeps = if (board.family == PlatformFamily.ESP32) {
                listOf("esp32:${board.mcu.lowercase()}-libs")
            } else emptyList()
            val primaryArt = artifacts.firstOrNull { it.isValid }
            emit("=== Build Succeeded (${System.currentTimeMillis() - startMs} ms) ===")
            recordAndReturn(
                project, board, buildSystem, true, 0, startMs, console.toString(),
                diagnostics, artifacts, preprocessedPath, null,
                verifiedToolchainId = resolvedId,
                verifiedDependencyIds = verifiedDeps,
                verifiedCompilationSummary = "Verified ${board.mcu} -> ${primaryArt?.fileName.orEmpty()} (${primaryArt?.sizeBytes ?: 0} bytes)",
            )
        } catch (ce: CancellationException) {
            cancelCurrentBuild()
            emit("[CANCELLED] Compilation cancelled by user.")
            throw ce
        } catch (t: Throwable) {
            emit("[ERROR] Unexpected build failure: ${t.message}")
            recordAndReturn(
                project, board, buildSystem, false, -1, startMs, console.toString(),
                diagnostics, artifacts, preprocessedPath, "EXCEPTION",
            )
        }
    }

    private fun runProcessStreaming(
        command: List<String>,
        workDir: File,
        onLine: (String) -> Unit,
    ): Int {
        val pb = ProcessBuilder(command)
            .directory(workDir)
            .redirectErrorStream(true)
        command.firstOrNull()?.let { exe ->
            val binDir = File(exe).parentFile
            if (binDir != null) {
                val rootDir = binDir.parentFile ?: binDir
                val libDirs = buildList {
                    add(binDir.absolutePath)
                    File(rootDir, "lib").takeIf { it.isDirectory }?.let { add(it.absolutePath) }
                    pb.environment()["LD_LIBRARY_PATH"]?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
                pb.environment()["LD_LIBRARY_PATH"] = libDirs.joinToString(":")

                val compilerPaths = buildList {
                    add(binDir.absolutePath)
                    File(rootDir, "libexec").takeIf { it.isDirectory }?.walkTopDown()?.maxDepth(4)
                        ?.filter { it.isDirectory }?.forEach { add(it.absolutePath) }
                    pb.environment()["COMPILER_PATH"]?.takeIf { it.isNotBlank() }?.let { add(it) }
                }
                pb.environment()["COMPILER_PATH"] = compilerPaths.distinct().joinToString(":")
            }
        }
        val proc = pb.start()
        activeProcess.set(proc)
        BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
            var line: String? = reader.readLine()
            while (line != null) {
                onLine(line)
                line = reader.readLine()
            }
        }
        val code = proc.waitFor()
        activeProcess.compareAndSet(proc, null)
        return code
    }

    private fun parseGccDiagnostics(output: String, target: MutableList<DiagnosticItem>) {
        val regex = Regex("""^(.+?):(\d+):(?:(\d+):)?\s*(error|fatal error|warning|note):\s*(.+)$""")
        output.lineSequence().forEach { line ->
            val m = regex.matchEntire(line.trim())
            if (m != null) {
                val file = m.groupValues[1].substringAfterLast('/')
                val lineNum = m.groupValues[2].toIntOrNull() ?: 1
                val colNum = m.groupValues[3].toIntOrNull() ?: 1
                val sev = when {
                    m.groupValues[4].contains("error", true) -> DiagnosticSeverity.ERROR
                    m.groupValues[4].contains("warning", true) -> DiagnosticSeverity.WARNING
                    else -> DiagnosticSeverity.NOTE
                }
                target.add(DiagnosticItem(file, lineNum, colNum, sev, m.groupValues[5]))
            }
        }
    }

    private fun collectProducedArtifacts(buildDir: File, board: BoardSpec, out: MutableList<BuildArtifact>) {
        buildDir.walkTopDown().filter { it.isFile }.forEach { f ->
            when (f.extension.lowercase()) {
                "uf2" -> {
                    val v = NativeBridge.verifyUf2(f.readBytes())
                    out.add(BuildArtifact(f.name, f.absolutePath, "UF2", f.length(), v.valid, "${v.blockCount} blocks"))
                }
                "hex" -> {
                    val v = NativeBridge.inspectIntelHex(f.readText())
                    out.add(BuildArtifact(f.name, f.absolutePath, "IHEX", f.length(), v.valid, "${v.dataBytes} bytes"))
                }
                "bin" -> {
                    out.add(BuildArtifact(f.name, f.absolutePath, "BIN", f.length(), f.length() > 0, "${f.length()} bytes (${board.mcu})"))
                }
            }
        }
    }

    private suspend fun recordAndReturn(
        project: ProjectEntity,
        board: BoardSpec,
        buildSystem: ProjectBuildSystem,
        success: Boolean,
        exitCode: Int,
        startMs: Long,
        console: String,
        diagnostics: List<DiagnosticItem>,
        artifacts: List<BuildArtifact>,
        preprocessedCppPath: String?,
        failureCategory: String?,
        verifiedToolchainId: String? = null,
        verifiedDependencyIds: List<String> = emptyList(),
        verifiedCompilationSummary: String? = null,
    ): BuildResult {
        val duration = System.currentTimeMillis() - startMs
        buildRecordDao.insert(
            BuildRecordEntity(
                projectId = project.id,
                boardId = board.id,
                success = success,
                durationMs = duration,
                artifactPath = artifacts.firstOrNull()?.absolutePath,
                summary = if (success) "Built ${artifacts.firstOrNull()?.fileName.orEmpty()}" else (failureCategory ?: "Failed ($exitCode)"),
            )
        )
        return BuildResult(
            success = success,
            exitCode = exitCode,
            durationMs = duration,
            boardName = board.name,
            buildSystem = buildSystem,
            consoleOutput = console,
            diagnostics = diagnostics,
            artifacts = artifacts,
            preprocessedCppPath = preprocessedCppPath,
            failureCategory = failureCategory,
            verifiedToolchainId = verifiedToolchainId,
            verifiedDependencyIds = verifiedDependencyIds,
            verifiedCompilationSummary = verifiedCompilationSummary,
        )
    }

    private suspend fun compileEsp32ArduinoProject(
        project: ProjectEntity,
        board: BoardSpec,
        projectRoot: File,
        buildOutDir: File,
        objDir: File,
        preprocessedPath: String?,
        cFiles: List<File>,
        cppFiles: List<File>,
        libIncludeDirs: List<File>,
        matchedLibRoots: List<File>,
        coreDir: File?,
        variantDir: File?,
        platformTxtFile: File?,
        compilerExec: File,
        customToolchainDir: String,
        diagnostics: MutableList<DiagnosticItem>,
        artifacts: MutableList<BuildArtifact>,
        console: StringBuilder,
        emit: (String) -> Unit,
    ): Boolean {
        val mcu = board.mcu.lowercase()
        val sdkDir = boardRepository.findEsp32SdkDir(board)
            ?: boardRepository.ensureEsp32ChipLibsInstalled(board, emit)
        if (sdkDir == null || !File(sdkDir, "flags/defines").isFile) {
            emit("[ERROR] Missing ESP32 SDK libraries (${mcu}-libs) containing flags/defines, lib/, and ld/.")
            emit("[ACTION] Open Boards Manager and install/update 'esp32 by Espressif Systems' while online.")
            diagnostics.add(
                DiagnosticItem(
                    file = project.activeFileRelativePath,
                    line = 1,
                    column = 1,
                    severity = DiagnosticSeverity.ERROR,
                    message = "Missing ESP32 SDK libraries ($mcu-libs)",
                )
            )
            return false
        }
        emit("[SDK] Using ESP-IDF Arduino libs: ${sdkDir.absolutePath}")

        if (coreDir == null || !coreDir.isDirectory) {
            emit("[ERROR] Missing ESP32 Arduino core directory (${board.buildCore}). Install 'esp32 by Espressif Systems' first.")
            diagnostics.add(
                DiagnosticItem(
                    file = project.activeFileRelativePath,
                    line = 1,
                    column = 1,
                    severity = DiagnosticSeverity.ERROR,
                    message = "Missing ESP32 Arduino core files",
                )
            )
            return false
        }

        // Parse board key settings from boards.txt if installed
        val boardsKv = platformTxtFile?.parentFile?.let { platDir ->
            File(platDir, "boards.txt").takeIf { it.isFile }?.let { BoardsTxtParser.parseKeyValueFile(it.readText()) }
        }.orEmpty()
        val boardKey = board.id.substringAfterLast(':')
        val flashMode = boardsKv["$boardKey.build.flash_mode"] ?: "dio"
        val flashFreq = boardsKv["$boardKey.build.flash_freq"] ?: "80m"
        val flashSize = boardsKv["$boardKey.build.flash_size"] ?: "${(board.flashKb / 1024).coerceAtLeast(4)}MB"
        val bootMode = boardsKv["$boardKey.build.boot"] ?: "qio"
        val bootFreq = boardsKv["$boardKey.build.boot_freq"] ?: flashFreq
        val psramType = boardsKv["$boardKey.build.psram_type"] ?: "qspi"
        val requestedMemoryType = "${bootMode}_${psramType}"
        val memoryType = if (File(sdkDir, requestedMemoryType).isDirectory) {
            requestedMemoryType
        } else {
            sdkDir.listFiles()?.firstOrNull {
                it.isDirectory && File(it, "sections.ld").isFile
            }?.name ?: "qio_qspi"
        }
        val partitionsName = boardsKv["$boardKey.build.partitions"] ?: "default"
        val usbMode = boardsKv["$boardKey.build.usb_mode"] ?: if (mcu == "esp32s3" || mcu == "esp32c3" || mcu == "esp32c6") "1" else "0"
        val cdcOnBoot = boardsKv["$boardKey.build.cdc_on_boot"] ?: "0"
        val mscOnBoot = boardsKv["$boardKey.build.msc_on_boot"] ?: "0"
        val dfuOnBoot = boardsKv["$boardKey.build.dfu_on_boot"] ?: "0"
        emit("[ESP32] Config: mcu=$mcu memType=$memoryType flash=$flashMode/$flashFreq/$flashSize partitions=$partitionsName")

        // Prebuild artifacts: sdkconfig, link_libs.txt, build.opt, file_opts, partitions.bin, bootloader.bin, boot_app0.bin
        val buildOpt = File(buildOutDir, "build.opt").apply { writeText("") }
        val fileOpts = File(buildOutDir, "file_opts").apply { writeText("") }
        File(sdkDir, "sdkconfig").takeIf { it.isFile }?.copyTo(File(buildOutDir, "sdkconfig"), overwrite = true)

        val ldLibsSrc = File(sdkDir, "flags/ld_libs")
        val linkLibsTxt = File(buildOutDir, "link_libs.txt")
        if (ldLibsSrc.isFile) {
            val matterLib = File(sdkDir, "lib/libbt.matter.a")
            val usesMatter = matchedLibRoots.any { it.name.equals("Matter", ignoreCase = true) } && matterLib.isFile
            val content = ldLibsSrc.readText()
            linkLibsTxt.writeText(
                if (usesMatter) content.replace(Regex("""(^| )-lbt( |$)"""), "$1-lbt.matter$2") else content
            )
        } else {
            linkLibsTxt.writeText("")
        }

        val chipId = espChipIdForMcu(mcu)
        val flashModeCode = espFlashModeCode(flashMode)
        val flashSizeCode = espFlashSizeCode(flashSize)
        val flashFreqCode = espFlashFreqCode(flashFreq)

        // Generate partitions.bin natively (no Python required)
        val partitionsCsv = File(projectRoot, "partitions.csv").takeIf { it.isFile }
            ?: boardRepository.findEsp32PartitionCsv(board, partitionsName)
        if (partitionsCsv != null && partitionsCsv.isFile) {
            val outCsvCopy = File(buildOutDir, "partitions.csv")
            partitionsCsv.copyTo(outCsvCopy, overwrite = true)
            val partBinBytes = Esp32PartitionBuilder.buildBinaryFromCsv(partitionsCsv.readText())
            val partBinFile = File(buildOutDir, "${project.name}.partitions.bin")
            partBinFile.writeBytes(partBinBytes)
            emit("[PART] Built ${partBinFile.name} (${partBinBytes.size} bytes) from ${partitionsCsv.name}")
            artifacts.add(
                BuildArtifact(
                    fileName = partBinFile.name,
                    absolutePath = partBinFile.absolutePath,
                    format = "PARTITIONS",
                    sizeBytes = partBinFile.length(),
                    isValid = partBinBytes.size == 3072,
                    summary = "ESP32 partition table (${partitionsCsv.name}, 3072B + MD5)",
                )
            )
        }

        // Generate bootloader.bin natively from bootloader_*.elf if present
        val customBootBin = File(projectRoot, "bootloader.bin").takeIf { it.isFile }
            ?: variantDir?.let { File(it, "bootloader.bin").takeIf { f -> f.isFile } }
        val outBootBin = File(buildOutDir, "${project.name}.bootloader.bin")
        if (customBootBin != null) {
            customBootBin.copyTo(outBootBin, overwrite = true)
            emit("[BOOT] Copied custom bootloader.bin (${outBootBin.length()} bytes)")
        } else {
            val bootElf = File(sdkDir, "bin/bootloader_${bootMode}_${bootFreq}.elf").takeIf { it.isFile }
                ?: File(sdkDir, "bin/bootloader_dio_80m.elf").takeIf { it.isFile }
            if (bootElf != null) {
                val bootRes = NativeBridge.buildEspImageFromElf(
                    elfPath = bootElf.absolutePath,
                    outBinPath = outBootBin.absolutePath,
                    chipId = chipId,
                    flashMode = espFlashModeCode(bootMode),
                    flashSizeCode = flashSizeCode,
                    flashFreqCode = espFlashFreqCode(bootFreq),
                    elfSha256Offset = -1,
                )
                if (bootRes.valid) {
                    emit("[BOOT] Built ${outBootBin.name} (${bootRes.imageSizeBytes} bytes) from ${bootElf.name}")
                }
            }
        }
        if (outBootBin.isFile && outBootBin.length() > 0) {
            artifacts.add(
                BuildArtifact(
                    fileName = outBootBin.name,
                    absolutePath = outBootBin.absolutePath,
                    format = "BOOTLOADER",
                    sizeBytes = outBootBin.length(),
                    isValid = true,
                    summary = "ESP32 2nd-stage bootloader (${outBootBin.length()} bytes)",
                )
            )
        }

        boardRepository.findEsp32BootApp0(board)?.let { bootApp0 ->
            val dest = File(buildOutDir, "boot_app0.bin")
            bootApp0.copyTo(dest, overwrite = true)
        }

        // Resolve sibling compiler tools
        val cCompiler = resolveSiblingOrTool(compilerExec, "g++", "gcc", customToolchainDir) ?: compilerExec
        val arTool = resolveSiblingOrTool(compilerExec, "g++", "gcc-ar", customToolchainDir)
            ?: resolveSiblingOrTool(compilerExec, "g++", "ar", customToolchainDir)
        val sizeTool = resolveSiblingOrTool(compilerExec, "g++", "size", customToolchainDir)
        val dynConfigFile = if (compilerExec.name.contains("xtensa-esp-elf", ignoreCase = true)) {
            toolchainManager.resolveDynConfigPlugin(mcu, customToolchainDir, compilerExec.parentFile)
        } else null
        val dynConfigFlag = if (compilerExec.name.contains("xtensa-esp-elf", ignoreCase = true)) {
            "-mdynconfig=${dynConfigFile?.absolutePath ?: "xtensa_${mcu}.so"}"
        } else null

        val extraBoardDefines = buildList {
            add("-DF_CPU=${board.cpuFreqMhz}000000L")
            add("-DARDUINO=10819")
            add("-DARDUINO_${board.buildBoard}")
            add("-DARDUINO_ARCH_ESP32")
            add("-DARDUINO_BOARD=\"${board.buildBoard}\"")
            add("-DARDUINO_VARIANT=\"${board.buildVariant}\"")
            add("-DARDUINO_PARTITION_$partitionsName")
            add("-DARDUINO_HOST_OS=\"android\"")
            add("-DARDUINO_FQBN=\"esp32:esp32:$boardKey\"")
            add("-DESP32=ESP32")
            add("-DCORE_DEBUG_LEVEL=0")
            add("-DARDUINO_RUNNING_CORE=1")
            add("-DARDUINO_EVENT_RUNNING_CORE=1")
            if (mcu == "esp32s3" || mcu == "esp32s2") {
                add("-DARDUINO_USB_MODE=$usbMode")
                add("-DARDUINO_USB_CDC_ON_BOOT=$cdcOnBoot")
                add("-DARDUINO_USB_MSC_ON_BOOT=$mscOnBoot")
                add("-DARDUINO_USB_DFU_ON_BOOT=$dfuOnBoot")
            } else if (mcu == "esp32c3" || mcu == "esp32c6" || mcu == "esp32h2") {
                add("-DARDUINO_USB_MODE=1")
                add("-DARDUINO_USB_CDC_ON_BOOT=$cdcOnBoot")
            }
            if (project.customBuildFlags.isNotBlank()) {
                addAll(project.customBuildFlags.split(Regex("\\s+")).filter { it.isNotBlank() })
            }
        }

        val commonIncAndSdkFlags = buildList {
            add("@${File(sdkDir, "flags/defines").absolutePath}")
            add("-I${projectRoot.absolutePath}")
            add("-iprefix")
            add("${File(sdkDir, "include").absolutePath}/")
            add("@${File(sdkDir, "flags/includes").absolutePath}")
            val memInc = File(sdkDir, "$memoryType/include")
            if (memInc.isDirectory) add("-I${memInc.absolutePath}")
            add("-I${coreDir.absolutePath}")
            if (variantDir != null && variantDir.isDirectory) add("-I${variantDir.absolutePath}")
            libIncludeDirs.forEach { add("-I${it.absolutePath}") }
            add("@${buildOpt.absolutePath}")
            add("@${fileOpts.absolutePath}")
        }

        suspend fun compileSingleUnit(src: File, outObj: File): Boolean {
            currentCoroutineContext().ensureActive()
            val ext = src.extension.lowercase()
            val isAsm = ext == "s"
            val isC = ext == "c"
            val cc = if (isC || isAsm) cCompiler else compilerExec
            val cmd = buildList {
                add(cc.absolutePath)
                if (dynConfigFlag != null) add(dynConfigFlag)
                add("-MMD")
                add("-c")
                when {
                    isAsm -> {
                        add("-x")
                        add("assembler-with-cpp")
                        File(sdkDir, "flags/S_flags").takeIf { it.isFile }?.let { add("@${it.absolutePath}") }
                    }
                    isC -> {
                        File(sdkDir, "flags/c_flags").takeIf { it.isFile }?.let { add("@${it.absolutePath}") }
                        add("-Werror=return-type")
                    }
                    else -> {
                        File(sdkDir, "flags/cpp_flags").takeIf { it.isFile }?.let { add("@${it.absolutePath}") }
                        add("-Werror=return-type")
                    }
                }
                add("-w")
                add("-Os")
                addAll(extraBoardDefines)
                addAll(commonIncAndSdkFlags)
                add(src.absolutePath)
                add("-o")
                add(outObj.absolutePath)
            }
            val rc = runProcessStreaming(cmd, projectRoot, emit)
            if (rc != 0) {
                parseGccDiagnostics(console.toString(), diagnostics)
                return false
            }
            return true
        }

        // 1. Compile sketch + project sources + resolved library sources
        val sketchAndLibObjs = mutableListOf<File>()
        val libSources = collectLibrarySourceFiles(matchedLibRoots)
        val projectSources = buildList {
            if (preprocessedPath != null) add(File(preprocessedPath))
            addAll(cppFiles)
            addAll(cFiles)
            addAll(libSources)
        }
        emit("[CC] Compiling ${projectSources.size} sketch & library source unit(s)...")
        for ((idx, src) in projectSources.withIndex()) {
            val obj = File(objDir, "sketch_${idx}_${src.name}.o")
            emit("[CC] ${src.name}")
            if (!compileSingleUnit(src, obj)) return false
            sketchAndLibObjs.add(obj)
        }

        // 2. Compile ESP32 Arduino core + variant sources into core.a
        val coreSources = buildList {
            coreDir.walkTopDown().filter {
                it.isFile && it.extension.lowercase() in setOf("c", "cpp", "cxx", "s")
            }.forEach { add(it) }
            variantDir?.takeIf { it.isDirectory }?.walkTopDown()?.filter {
                it.isFile && it.extension.lowercase() in setOf("c", "cpp", "cxx", "s")
            }?.forEach { add(it) }
        }.sortedBy { it.absolutePath }

        val coreObjDir = File(buildOutDir, "core_obj").apply { mkdirs() }
        val coreObjs = mutableListOf<File>()
        emit("[CORE] Compiling ${coreSources.size} ESP32 core & variant source file(s)...")
        for ((idx, src) in coreSources.withIndex()) {
            val obj = File(coreObjDir, "core_${idx}_${src.name}.o")
            if (!compileSingleUnit(src, obj)) return false
            coreObjs.add(obj)
        }

        val coreArchive = File(buildOutDir, "core.a")
        if (arTool != null && coreObjs.isNotEmpty()) {
            emit("[AR] Archiving core.a (${coreObjs.size} objects) using ${arTool.name}...")
            for (batch in coreObjs.chunked(24)) {
                val arCmd = buildList {
                    add(arTool.absolutePath)
                    add("cr")
                    add(coreArchive.absolutePath)
                    batch.forEach { add(it.absolutePath) }
                }
                val arRc = runProcessStreaming(arCmd, buildOutDir, emit)
                if (arRc != 0) {
                    emit("[ERROR] Archiver failed creating core.a (exit=$arRc)")
                    return false
                }
            }
        }

        // 3. Final Link
        val elfFile = File(buildOutDir, "${project.name}.elf")
        val mapFile = File(buildOutDir, "${project.name}.map")
        val linkCmd = buildList {
            add(compilerExec.absolutePath)
            if (dynConfigFlag != null) add(dynConfigFlag)
            add("-Wl,--Map=${mapFile.absolutePath}")
            add("-L${File(sdkDir, "lib").absolutePath}")
            add("-L${File(sdkDir, "ld").absolutePath}")
            add("-L${File(sdkDir, memoryType).absolutePath}")
            add("-Wl,--wrap=esp_panic_handler")
            add("-Wl,--wrap=esp_bt_mem_release")
            add("-Wl,--wrap=esp_bt_controller_mem_release")
            add("-Wl,--wrap=_Z21esp_matter_mem_callocjj")
            add("-Wl,--wrap=_Z22esp_matter_mem_reallocPvj")
            add("-Wl,--wrap=_Z19esp_matter_mem_freePv")
            File(sdkDir, "flags/ld_flags").takeIf { it.isFile }?.let { add("@${it.absolutePath}") }
            File(sdkDir, "flags/ld_scripts").takeIf { it.isFile }?.let { add("@${it.absolutePath}") }
            add("-Wl,--start-group")
            sketchAndLibObjs.forEach { add(it.absolutePath) }
            if (coreArchive.isFile) {
                add(coreArchive.absolutePath)
            } else {
                coreObjs.forEach { add(it.absolutePath) }
            }
            if (linkLibsTxt.isFile && linkLibsTxt.length() > 0) {
                add("@${linkLibsTxt.absolutePath}")
            }
            add("-Wl,--end-group")
            add("-Wl,-EL")
            add("-o")
            add(elfFile.absolutePath)
        }
        emit("[LD] Linking ${elfFile.name} (${compilerExec.name})...")
        val linkRc = runProcessStreaming(linkCmd, buildOutDir, emit)
        if (linkRc != 0 || !elfFile.isFile) {
            parseGccDiagnostics(console.toString(), diagnostics)
            diagnostics.add(
                DiagnosticItem(
                    file = project.activeFileRelativePath,
                    line = 1,
                    column = 1,
                    severity = DiagnosticSeverity.ERROR,
                    message = "ESP32 linker failed with exit code $linkRc",
                )
            )
            return false
        }

        // 4. Size inspection & ELF-to-BIN native ESP image generation
        if (sizeTool != null) {
            runProcessStreaming(listOf(sizeTool.absolutePath, "-A", elfFile.absolutePath), buildOutDir, emit)
        }

        val binFile = File(buildOutDir, "${project.name}.bin")
        val imgRes = NativeBridge.buildEspImageFromElf(
            elfPath = elfFile.absolutePath,
            outBinPath = binFile.absolutePath,
            chipId = chipId,
            flashMode = flashModeCode,
            flashSizeCode = flashSizeCode,
            flashFreqCode = flashFreqCode,
            elfSha256Offset = 0xb0,
        )
        if (!imgRes.valid || !binFile.isFile) {
            emit("[ERROR] Native elf2image failed: ${imgRes.errorMessage}")
            return false
        }

        emit(
            "[IMG] Generated ${binFile.name} (${imgRes.imageSizeBytes} bytes, " +
                "${imgRes.segmentCount} segments, entry=0x${imgRes.entryPoint.toString(16)}, " +
                "flash=${imgRes.flashBytes}B, staticRAM=${imgRes.ramBytes}B)"
        )
        artifacts.add(
            BuildArtifact(
                fileName = binFile.name,
                absolutePath = binFile.absolutePath,
                format = "BIN",
                sizeBytes = binFile.length(),
                isValid = true,
                summary = "ESP32-$mcu app image (${imgRes.imageSizeBytes}B, ${imgRes.segmentCount} segs, staticRAM=${imgRes.ramBytes}B)",
            )
        )
        artifacts.add(
            BuildArtifact(
                fileName = elfFile.name,
                absolutePath = elfFile.absolutePath,
                format = "ELF",
                sizeBytes = elfFile.length(),
                isValid = true,
                summary = "Linked ELF32 (${elfFile.length()} bytes)",
            )
        )
        return true
    }

    private fun resolveSiblingOrTool(compilerExec: File, fromSuffix: String, toSuffix: String, customToolchainDir: String): File? {
        val siblingName = compilerExec.name.replace(fromSuffix, toSuffix)
        val sibling = File(compilerExec.parentFile, siblingName)
        if (sibling.isFile) return sibling
        return toolchainManager.resolveExecutable(siblingName, customToolchainDir)
    }

    private fun collectLibrarySourceFiles(libRoots: Collection<File>): List<File> {
        val validExts = setOf("c", "cpp", "cxx", "s")
        val result = mutableListOf<File>()
        for (root in libRoots) {
            val srcDir = File(root, "src")
            if (srcDir.isDirectory) {
                srcDir.walkTopDown().filter {
                    it.isFile && it.extension.lowercase() in validExts
                }.forEach { result.add(it) }
            } else {
                // Arduino 1.0 library layout: sources in root and optional utility/
                root.listFiles()?.filter {
                    it.isFile && it.extension.lowercase() in validExts
                }?.forEach { result.add(it) }
                File(root, "utility").takeIf { it.isDirectory }?.walkTopDown()?.filter {
                    it.isFile && it.extension.lowercase() in validExts
                }?.forEach { result.add(it) }
            }
        }
        return result.sortedBy { it.absolutePath }
    }

    private fun espChipIdForMcu(mcu: String): Int = when {
        mcu.contains("s3") -> 0x0009
        mcu.contains("s2") -> 0x0002
        mcu.contains("c3") -> 0x0005
        mcu.contains("c2") -> 0x000C
        mcu.contains("c6") -> 0x000D
        mcu.contains("h2") -> 0x0010
        else -> 0x0000
    }

    private fun espFlashModeCode(mode: String): Int = when (mode.lowercase()) {
        "qio" -> 0
        "qout" -> 1
        "dio" -> 2
        "dout" -> 3
        else -> 2
    }

    private fun espFlashSizeCode(sizeStr: String): Int = when {
        sizeStr.contains("1MB", true) -> 0
        sizeStr.contains("2MB", true) -> 1
        sizeStr.contains("4MB", true) -> 2
        sizeStr.contains("8MB", true) -> 3
        sizeStr.contains("16MB", true) -> 4
        sizeStr.contains("32MB", true) -> 5
        else -> 2
    }

    private fun espFlashFreqCode(freqStr: String): Int = when {
        freqStr.contains("80", true) || freqStr.contains("120", true) -> 0xF
        freqStr.contains("40", true) -> 0
        freqStr.contains("26", true) -> 1
        freqStr.contains("20", true) -> 2
        else -> 0xF
    }
}
