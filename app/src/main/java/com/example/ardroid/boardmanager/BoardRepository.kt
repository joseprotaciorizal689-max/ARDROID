package com.example.ardroid.boardmanager

import com.example.ardroid.core.model.BoardPackageInfo
import com.example.ardroid.core.model.BoardPackageVersion
import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ToolchainInfo
import com.example.ardroid.storage.ArchiveExtractor
import com.example.ardroid.storage.InstalledPackageDao
import com.example.ardroid.storage.InstalledPackageEntity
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

class BoardRepository(
    private val installedPackageDao: InstalledPackageDao,
    private val storage: WorkspaceStorageManager,
) {
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    val installedPackagesFlow: Flow<List<InstalledPackageEntity>> = installedPackageDao.observeAll()

    private val _packages = MutableStateFlow<List<BoardPackageInfo>>(defaultManifestPackages())
    val packagesFlow: StateFlow<List<BoardPackageInfo>> = _packages.asStateFlow()

    private val _boards = MutableStateFlow<List<BoardSpec>>(baselineBoardCatalog())
    val boardsFlow: StateFlow<List<BoardSpec>> = _boards.asStateFlow()

    private val _indexToolchains = MutableStateFlow<List<ToolchainInfo>>(emptyList())
    val indexToolchainsFlow: StateFlow<List<ToolchainInfo>> = _indexToolchains.asStateFlow()

    private val versionedIndexToolchains = linkedMapOf<String, ToolchainInfo>()

    private val _esp32MissingChipLibs = MutableStateFlow<List<String>>(emptyList())
    val esp32MissingChipLibsFlow: StateFlow<List<String>> = _esp32MissingChipLibs.asStateFlow()

    companion object {
        val OFFICIAL_INDEX_URLS = listOf(
            "https://downloads.arduino.cc/packages/package_index.json",
            "https://espressif.github.io/arduino-esp32/package_esp32_index.json",
            "https://github.com/earlephilhower/arduino-pico/releases/download/global/package_rp2040_index.json",
        )
    }

    suspend fun loadCachedIndexesAndInstalledBoards() = withContext(Dispatchers.IO) {
        val installedList = installedPackageDao.getAll()
        val installedById = installedList.associateBy { it.packageId }

        val aggregatedPackages = linkedMapOf<String, BoardPackageInfo>()
        defaultManifestPackages().forEach { aggregatedPackages[it.packageId] = it }

        val aggregatedTools = linkedMapOf<String, ToolchainInfo>()
        versionedIndexToolchains.clear()
        val cacheFiles = storage.indexesDir.listFiles()?.filter { it.name.endsWith(".json") }.orEmpty()
        for (cacheFile in cacheFiles) {
            runCatching {
                val parsed = PackageIndexParser.parse(cacheFile.readText(), cacheFile.name)
                parsed.packages.forEach { pkg -> aggregatedPackages[pkg.packageId] = pkg }
                parsed.tools.forEach { t -> aggregatedTools[t.id] = t }
                versionedIndexToolchains.putAll(parsed.versionedTools)
            }
        }

        val finalPackages = aggregatedPackages.values.map { pkg ->
            val inst = installedById[pkg.packageId]
            val mergedVersions = pkg.availableVersions.ifEmpty {
                listOf(
                    BoardPackageVersion(
                        version = pkg.version,
                        archiveUrl = pkg.archiveUrl,
                        archiveSizeBytes = pkg.archiveSizeBytes,
                        sha256 = pkg.sha256,
                        requiredTools = pkg.requiredTools,
                        supportedBoardNames = pkg.supportedBoardNames,
                        description = pkg.description,
                    )
                )
            }
            if (inst != null) {
                val hasUpdate = PackageIndexParser.compareVersions(pkg.version, inst.version) > 0
                pkg.copy(
                    isInstalled = true,
                    installedPath = inst.installPath,
                    updateAvailableVersion = if (hasUpdate) pkg.version else null,
                    version = inst.version,
                    availableVersions = mergedVersions,
                )
            } else {
                pkg.copy(availableVersions = mergedVersions)
            }
        }
        _packages.value = finalPackages
        _indexToolchains.value = aggregatedTools.values.toList()

        // Rebuild board catalog from installed boards.txt first, plus catalog fallback
        val boardsMap = linkedMapOf<String, BoardSpec>()
        baselineBoardCatalog().forEach { boardsMap[it.id] = it }

        for (inst in installedList) {
            val pkgDir = File(inst.installPath)
            val boardsTxtFiles = pkgDir.walkTopDown().filter { it.isFile && it.name == "boards.txt" }.toList()
            for (bt in boardsTxtFiles) {
                val family = when (inst.architecture) {
                    "esp32" -> PlatformFamily.ESP32
                    "rp2040" -> PlatformFamily.RP_PICO
                    else -> PlatformFamily.ARDUINO_AVR
                }
                val parsedBoards = BoardsTxtParser.parseBoardsFromTxt(
                    boardsTxtContent = bt.readText(),
                    packageId = inst.packageId,
                    family = family,
                    architecture = inst.architecture,
                    isDefinitionInstalled = true,
                )
                parsedBoards.forEach { b -> boardsMap[b.id] = b }
            }
        }
        _boards.value = boardsMap.values.toList()
        _esp32MissingChipLibs.value = computeMissingEsp32ChipLibs(installedById.containsKey("esp32:esp32"))
    }

    private fun computeMissingEsp32ChipLibs(esp32CoreInstalled: Boolean, extraMcus: List<String> = emptyList()): List<String> {
        if (!esp32CoreInstalled) return emptyList()
        val requiredMcus = (listOf("esp32s3", "esp32") + extraMcus.map { it.lowercase() }).distinct()
        return requiredMcus.filter { mcu -> findEsp32SdkDirForMcu(mcu) == null }
            .map { "${it}-libs" }
    }

    suspend fun refreshRemoteIndexes(onStatus: (String) -> Unit): Result<Int> = withContext(Dispatchers.IO) {
        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Offline: using cached package indexes."))
        }
        var updatedCount = 0
        val errors = mutableListOf<String>()
        for ((idx, url) in OFFICIAL_INDEX_URLS.withIndex()) {
            val fileName = url.substringAfterLast('/')
            onStatus("Fetching $fileName (${idx + 1}/${OFFICIAL_INDEX_URLS.size})...")
            try {
                val req = Request.Builder().url(url).header("User-Agent", "ARDROID-IDE/1.0").build()
                httpClient.newCall(req).execute().use { resp ->
                    if (!resp.isSuccessful) {
                        errors.add("$fileName: HTTP ${resp.code}")
                        return@use
                    }
                    val body = resp.body?.string().orEmpty()
                    if (body.isNotBlank()) {
                        File(storage.indexesDir, fileName).writeText(body)
                        updatedCount++
                    }
                }
            } catch (t: Throwable) {
                errors.add("$fileName: ${t.message}")
            }
        }
        loadCachedIndexesAndInstalledBoards()
        if (updatedCount == 0 && errors.isNotEmpty()) {
            Result.failure(IllegalStateException(errors.joinToString("; ")))
        } else {
            Result.success(updatedCount)
        }
    }

    suspend fun installOrUpdatePackage(
        pkg: BoardPackageInfo,
        selectedVersion: BoardPackageVersion? = null,
        onProgress: (Float, String) -> Unit,
    ): Result<InstalledPackageEntity> = withContext(Dispatchers.IO) {
        val targetVersion = selectedVersion ?: pkg.availableVersions.firstOrNull {
            if (pkg.updateAvailableVersion != null) it.version == pkg.updateAvailableVersion else true
        }
        val resolvedVersion = targetVersion?.version ?: pkg.updateAvailableVersion ?: pkg.version
        val resolvedArchiveUrl = targetVersion?.archiveUrl?.ifBlank { pkg.archiveUrl } ?: pkg.archiveUrl
        val resolvedSizeBytes = targetVersion?.archiveSizeBytes?.takeIf { it > 0L } ?: pkg.archiveSizeBytes
        val resolvedSha256 = targetVersion?.sha256?.ifBlank { pkg.sha256 } ?: pkg.sha256
        val resolvedRequiredTools = targetVersion?.requiredTools?.ifEmpty { pkg.requiredTools } ?: pkg.requiredTools

        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Internet connection required to download ${pkg.name} v$resolvedVersion"))
        }
        if (resolvedArchiveUrl.isBlank()) {
            return@withContext Result.failure(IllegalStateException("Package index has no archive URL for v$resolvedVersion; refresh remote indexes first."))
        }
        if (!storage.hasMinimumFreeSpace(maxOf(32L * 1024 * 1024, resolvedSizeBytes * 3))) {
            return@withContext Result.failure(IllegalStateException("Insufficient storage space to install ${pkg.name}"))
        }

        val safeDirName = pkg.packageId.replace(":", "_")
        val archiveFile = File(storage.tempCacheDir, resolvedArchiveUrl.substringAfterLast('/'))
        val destDir = File(storage.packagesDir, safeDirName)

        try {
            onProgress(0.05f, "Downloading ${pkg.name} v$resolvedVersion (${WorkspaceStorageManager.formatBytes(resolvedSizeBytes)})...")
            val req = Request.Builder().url(resolvedArchiveUrl).header("User-Agent", "ARDROID-IDE/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    return@withContext Result.failure(IllegalStateException("Download failed: HTTP ${resp.code}"))
                }
                val body = resp.body ?: return@withContext Result.failure(IllegalStateException("Empty HTTP body"))
                val total = body.contentLength().takeIf { it > 0 } ?: resolvedSizeBytes
                var downloaded = 0L
                archiveFile.outputStream().use { out ->
                    body.byteStream().use { input ->
                        val buf = ByteArray(16384)
                        while (true) {
                            val read = input.read(buf)
                            if (read <= 0) break
                            out.write(buf, 0, read)
                            downloaded += read
                            if (total > 0) {
                                val pct = (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) * 0.65f
                                onProgress(pct, "Downloaded ${WorkspaceStorageManager.formatBytes(downloaded)}")
                            }
                        }
                    }
                }
            }

            if (resolvedSha256.isNotBlank()) {
                onProgress(0.70f, "Verifying SHA-256 checksum...")
                val actualSha = storage.computeSha256(archiveFile)
                if (!actualSha.equals(resolvedSha256, ignoreCase = true)) {
                    archiveFile.delete()
                    return@withContext Result.failure(
                        IllegalStateException("SHA-256 mismatch: expected ${resolvedSha256.take(12)}..., got ${actualSha.take(12)}...")
                    )
                }
            }

            onProgress(0.75f, "Extracting core files...")
            destDir.deleteRecursively()
            destDir.mkdirs()
            extractArchive(archiveFile, destDir)
            archiveFile.delete()

            // For esp32:esp32, install precompiled chip SDK libs declared by this core version (e.g. esp32s3-libs, esp32-libs)
            if (pkg.architecture.equals("esp32", ignoreCase = true)) {
                val defaultChipLibs = listOf("esp32s3-libs", "esp32-libs")
                val declaredToolSpecs = resolvedRequiredTools.filter { spec ->
                    val base = spec.substringBefore('@').lowercase()
                    base in defaultChipLibs || base.startsWith("esp32") && base.endsWith("-libs")
                }
                val effectiveSpecs = declaredToolSpecs.ifEmpty { defaultChipLibs }
                for ((libIdx, spec) in effectiveSpecs.withIndex()) {
                    val libName = spec.substringBefore('@')
                    val mcu = libName.removeSuffix("-libs").lowercase()
                    if (mcu !in setOf("esp32s3", "esp32", "esp32s2", "esp32c3", "esp32c6")) continue
                    val toolInfo = versionedIndexToolchains[spec]
                        ?: versionedIndexToolchains["${pkg.packageId.substringBefore(':')}:$spec"]
                        ?: _indexToolchains.value.firstOrNull {
                            it.name.equals(libName, ignoreCase = true) && it.downloadUrl.isNotBlank()
                        }
                        ?: continue
                    val targetLibsRoot = File(destDir, "tools/esp32-arduino-libs")
                    val existing = findEsp32SdkDirForMcu(mcu)
                    if (existing == null || !File(existing, "flags/defines").isFile) {
                        val basePct = (0.78f + libIdx * 0.04f).coerceAtMost(0.95f)
                        onProgress(basePct, "Downloading ${toolInfo.name} v${toolInfo.version} (${WorkspaceStorageManager.formatBytes(toolInfo.sizeBytes)})...")
                        downloadAndExtractChipLibs(toolInfo, targetLibsRoot, mcu)
                    }
                }
            }

            val sizeOnDisk = storage.directorySize(destDir)
            val entity = InstalledPackageEntity(
                packageId = pkg.packageId,
                maintainer = pkg.maintainer,
                name = pkg.name,
                architecture = pkg.architecture,
                version = resolvedVersion,
                installPath = destDir.absolutePath,
                sizeBytes = sizeOnDisk,
                sha256 = resolvedSha256,
            )
            installedPackageDao.upsert(entity)
            loadCachedIndexesAndInstalledBoards()
            onProgress(1.0f, "Installed ${pkg.name} v${entity.version}")
            Result.success(entity)
        } catch (t: Throwable) {
            archiveFile.delete()
            Result.failure(t)
        }
    }

    suspend fun removePackage(packageId: String) = withContext(Dispatchers.IO) {
        val safeDirName = packageId.replace(":", "_")
        File(storage.packagesDir, safeDirName).deleteRecursively()
        installedPackageDao.deleteById(packageId)
        loadCachedIndexesAndInstalledBoards()
    }

    fun getBoardById(boardId: String): BoardSpec? = _boards.value.firstOrNull { it.id == boardId }

    fun findInstalledPlatformTxt(packageId: String): File? {
        val safeDir = File(storage.packagesDir, packageId.replace(":", "_"))
        if (!safeDir.exists()) return null
        return safeDir.walkTopDown().firstOrNull { it.isFile && it.name == "platform.txt" }
    }

    fun findEsp32SdkDir(board: BoardSpec): File? = findEsp32SdkDirForMcu(board.mcu)

    fun findEsp32SdkDirForMcu(mcuRaw: String): File? {
        val mcu = mcuRaw.lowercase()
        val pkgDir = File(storage.packagesDir, "esp32_esp32")
        val candidates = buildList {
            if (pkgDir.exists()) {
                add(File(pkgDir, "tools/esp32-arduino-libs/$mcu"))
                add(File(pkgDir, "tools/esp32-arduino-libs/${mcu}-libs"))
                add(File(pkgDir, "tools/${mcu}-libs"))
                add(File(pkgDir, "tools/esp32-arduino-libs"))
                pkgDir.walkTopDown().maxDepth(5).filter {
                    it.isDirectory && (it.name.equals(mcu, true) || it.name.equals("${mcu}-libs", true))
                }.forEach { add(it) }
            }
            add(File(storage.toolchainsDir, "esp32_${mcu}-libs/$mcu"))
            add(File(storage.toolchainsDir, "esp32_${mcu}-libs/${mcu}-libs"))
            add(File(storage.toolchainsDir, "esp32_${mcu}-libs"))
            storage.toolchainsDir.listFiles()?.filter {
                it.isDirectory && it.name.contains(mcu, true)
            }?.forEach {
                add(File(it, mcu))
                add(File(it, "${mcu}-libs"))
                add(it)
            }
        }
        return candidates.firstNotNullOfOrNull { findSdkRootWithFlags(it, mcu) }
    }

    suspend fun ensureEsp32ChipLibsInstalled(
        board: BoardSpec,
        onStatus: (String) -> Unit,
    ): File? = withContext(Dispatchers.IO) {
        findEsp32SdkDir(board)?.let { return@withContext it }
        val mcu = board.mcu.lowercase()
        val libToolName = "${mcu}-libs"
        val toolInfo = _indexToolchains.value.firstOrNull {
            it.name.equals(libToolName, ignoreCase = true) && it.downloadUrl.isNotBlank()
        } ?: return@withContext null
        if (!storage.isOnline()) return@withContext null

        val pkgDir = File(storage.packagesDir, board.packageId.replace(":", "_"))
        val destParent = if (pkgDir.exists()) {
            File(pkgDir, "tools/esp32-arduino-libs")
        } else {
            File(storage.toolchainsDir, "esp32_$libToolName")
        }
        onStatus("[SDK] Downloading missing $libToolName v${toolInfo.version}...")
        runCatching { downloadAndExtractChipLibs(toolInfo, destParent, mcu) }
        loadCachedIndexesAndInstalledBoards()
        findEsp32SdkDir(board)
    }

    suspend fun installMissingEsp32ChipLibs(
        mcus: List<String> = listOf("esp32s3", "esp32"),
        onProgress: (Float, String) -> Unit,
    ): Result<Int> = withContext(Dispatchers.IO) {
        if (!storage.isOnline()) {
            return@withContext Result.failure(IllegalStateException("Internet connection required to download ESP32 SDK libraries."))
        }
        if (_indexToolchains.value.none { it.name.endsWith("-libs", true) }) {
            refreshRemoteIndexes { status -> onProgress(0.05f, status) }
        }
        val missing = mcus.map { it.lowercase() }.filter { findEsp32SdkDirForMcu(it) == null }
        if (missing.isEmpty()) {
            loadCachedIndexesAndInstalledBoards()
            return@withContext Result.success(0)
        }
        val pkgDir = File(storage.packagesDir, "esp32_esp32")
        val targetLibsRoot = if (pkgDir.exists()) {
            File(pkgDir, "tools/esp32-arduino-libs")
        } else {
            File(storage.toolchainsDir, "esp32_sdk_libs")
        }
        var installedCount = 0
        for ((idx, mcu) in missing.withIndex()) {
            val libName = "${mcu}-libs"
            val toolInfo = _indexToolchains.value.firstOrNull {
                it.name.equals(libName, ignoreCase = true) && it.downloadUrl.isNotBlank()
            } ?: return@withContext Result.failure(
                IllegalStateException("Index entry for $libName not found. Tap Sync in Board Manager first.")
            )
            onProgress(
                (idx.toFloat() / missing.size.toFloat()).coerceIn(0.05f, 0.9f),
                "Downloading $libName v${toolInfo.version} (${WorkspaceStorageManager.formatBytes(toolInfo.sizeBytes)})...",
            )
            downloadAndExtractChipLibs(toolInfo, targetLibsRoot, mcu)
            installedCount++
        }
        loadCachedIndexesAndInstalledBoards()
        onProgress(1.0f, "Installed $installedCount ESP32 SDK library package(s)")
        Result.success(installedCount)
    }

    fun findEsp32PartitionCsv(board: BoardSpec, partitionsName: String = "default"): File? {
        val platDir = findInstalledPlatformTxt(board.packageId)?.parentFile
        if (platDir != null) {
            val partDir = File(platDir, "tools/partitions")
            if (partDir.isDirectory) {
                File(partDir, "$partitionsName.csv").takeIf { it.isFile }?.let { return it }
                File(partDir, "default.csv").takeIf { it.isFile }?.let { return it }
            }
        }
        val offlineDir = storage.offlinePartitionsDir
        if (offlineDir.isDirectory) {
            File(offlineDir, "$partitionsName.csv").takeIf { it.isFile }?.let { return it }
            File(offlineDir, "default.csv").takeIf { it.isFile }?.let { return it }
        }
        return null
    }

    fun findEsp32BootApp0(board: BoardSpec): File? {
        val platDir = findInstalledPlatformTxt(board.packageId)?.parentFile ?: return null
        return File(platDir, "tools/partitions/boot_app0.bin").takeIf { it.isFile }
    }

    private fun findSdkRootWithFlags(dir: File, mcu: String? = null): File? {
        if (!dir.isDirectory) return null
        if (File(dir, "flags/defines").isFile && File(dir, "lib").isDirectory && File(dir, "ld").isDirectory) {
            if (mcu == null || dir.name.equals(mcu, true) || dir.name.equals("${mcu}-libs", true) ||
                File(dir, "flags/defines").readText().contains("CONFIG_IDF_TARGET_${mcu.uppercase()}", ignoreCase = true) ||
                File(dir, "ld").listFiles()?.any { it.name.contains(mcu, true) } == true
            ) {
                return dir
            }
        }
        val nested = dir.listFiles()?.firstOrNull { sub ->
            sub.isDirectory &&
                File(sub, "flags/defines").isFile &&
                File(sub, "lib").isDirectory &&
                File(sub, "ld").isDirectory &&
                (mcu == null || sub.name.equals(mcu, true) || sub.name.equals("${mcu}-libs", true) ||
                    File(sub, "ld").listFiles()?.any { it.name.contains(mcu, true) } == true)
        }
        return nested
    }

    private fun downloadAndExtractChipLibs(toolInfo: ToolchainInfo, targetRoot: File, mcu: String) {
        val archiveFile = File(storage.tempCacheDir, toolInfo.downloadUrl.substringAfterLast('/'))
        val stageDir = File(storage.tempCacheDir, "sdk_stage_$mcu").apply {
            deleteRecursively()
            mkdirs()
        }
        try {
            val req = Request.Builder().url(toolInfo.downloadUrl).header("User-Agent", "ARDROID-IDE/1.0").build()
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code} downloading ${toolInfo.name}")
                val body = resp.body ?: error("Empty body downloading ${toolInfo.name}")
                archiveFile.outputStream().use { out -> body.byteStream().use { it.copyTo(out) } }
            }
            if (toolInfo.sha256.isNotBlank()) {
                val actualSha = storage.computeSha256(archiveFile)
                if (!actualSha.equals(toolInfo.sha256, ignoreCase = true)) {
                    error("SHA-256 mismatch for ${toolInfo.name}")
                }
            }
            ArchiveExtractor.extract(archiveFile, stageDir)
            val discoveredSdkRoot = findSdkRootWithFlags(stageDir, mcu)
                ?: stageDir.walkTopDown().maxDepth(3).firstOrNull {
                    it.isDirectory && File(it, "flags/defines").isFile && File(it, "lib").isDirectory
                }
            targetRoot.mkdirs()
            val finalMcuDir = File(targetRoot, mcu)
            if (discoveredSdkRoot != null) {
                finalMcuDir.deleteRecursively()
                discoveredSdkRoot.copyRecursively(finalMcuDir, overwrite = true)
            } else {
                stageDir.copyRecursively(targetRoot, overwrite = true)
            }
        } finally {
            archiveFile.delete()
            stageDir.deleteRecursively()
        }
    }

    private fun extractArchive(archive: File, destDir: File) {
        ArchiveExtractor.extract(archive, destDir)
    }

    private fun defaultManifestPackages(): List<BoardPackageInfo> = listOf(
        BoardPackageInfo(
            packageId = "arduino:avr",
            maintainer = "Arduino",
            name = "Arduino AVR Boards",
            architecture = "avr",
            version = "1.8.6",
            description = "Official Arduino AVR core (Uno R3, Nano, Mega 2560, Leonardo, Micro). Refresh remote index for latest archive URL.",
            indexUrl = OFFICIAL_INDEX_URLS[0],
            archiveUrl = "https://downloads.arduino.cc/cores/avr-1.8.6.tar.bz2",
            archiveSizeBytes = 5_000_000L,
            sha256 = "",
            requiredTools = listOf("avr-gcc@7.3.0-atmel3.6.1-arduino7", "avrdude@6.3.0-arduino17"),
            supportedBoardNames = listOf("Arduino Uno", "Arduino Nano", "Arduino Mega 2560", "Arduino Leonardo", "Arduino Micro"),
        ),
        BoardPackageInfo(
            packageId = "esp32:esp32",
            maintainer = "Espressif Systems",
            name = "esp32 by Espressif Systems",
            architecture = "esp32",
            version = "3.0.7",
            description = "Official Arduino-ESP32 & ESP-IDF board platform (ESP32, S2, S3, C3, C6). Refresh remote index for exact release archive.",
            indexUrl = OFFICIAL_INDEX_URLS[1],
            archiveUrl = "",
            archiveSizeBytes = 0L,
            sha256 = "",
            requiredTools = listOf("esp-x32", "esp-rv32", "esptool_py"),
            supportedBoardNames = listOf("ESP32 Dev Module", "ESP32-S2 Dev Module", "ESP32-S3 Dev Module", "ESP32-C3 Dev Module", "ESP32-C6 Dev Module"),
        ),
        BoardPackageInfo(
            packageId = "rp2040:rp2040",
            maintainer = "Earle F. Philhower, III",
            name = "Raspberry Pi Pico/RP2040/RP2350",
            architecture = "rp2040",
            version = "4.4.0",
            description = "Community & Pico SDK core for Raspberry Pi Pico, Pico W, Pico 2, and Pico 2 W. Refresh remote index for exact release archive.",
            indexUrl = OFFICIAL_INDEX_URLS[2],
            archiveUrl = "",
            archiveSizeBytes = 0L,
            sha256 = "",
            requiredTools = listOf("pqt-gcc", "pqt-picotool"),
            supportedBoardNames = listOf("Raspberry Pi Pico", "Raspberry Pi Pico W", "Raspberry Pi Pico 2", "Raspberry Pi Pico 2 W"),
        ),
    )

    private fun baselineBoardCatalog(): List<BoardSpec> = listOf(
        BoardSpec(
            id = "arduino:avr:uno",
            name = "Arduino Uno R3",
            family = PlatformFamily.ARDUINO_AVR,
            packageId = "arduino:avr",
            architecture = "avr",
            mcu = "atmega328p",
            cpuFreqMhz = 16,
            cores = 1,
            flashKb = 32,
            ramKb = 2,
            usbSupport = "USB-UART Bridge (ATmega16U2)",
            uploadProtocol = "arduino",
            uploadSpeed = 115200,
            buildBoard = "AVR_UNO",
            buildCore = "arduino",
            buildVariant = "standard",
            supportedUploadMethods = listOf("STK500v1 Serial (Optiboot)"),
            vendorIds = listOf(0x2341, 0x2A03, 0x1A86),
        ),
        BoardSpec(
            id = "arduino:avr:nano",
            name = "Arduino Nano (ATmega328P)",
            family = PlatformFamily.ARDUINO_AVR,
            packageId = "arduino:avr",
            architecture = "avr",
            mcu = "atmega328p",
            cpuFreqMhz = 16,
            cores = 1,
            flashKb = 30,
            ramKb = 2,
            usbSupport = "USB-UART (FT232R / CH340)",
            uploadProtocol = "arduino",
            uploadSpeed = 115200,
            buildBoard = "AVR_NANO",
            buildCore = "arduino",
            buildVariant = "eightanaloginputs",
            supportedUploadMethods = listOf("STK500v1 Serial (115200 / 57600 old bootloader)"),
            vendorIds = listOf(0x0403, 0x1A86),
        ),
        BoardSpec(
            id = "arduino:avr:mega",
            name = "Arduino Mega 2560",
            family = PlatformFamily.ARDUINO_AVR,
            packageId = "arduino:avr",
            architecture = "avr",
            mcu = "atmega2560",
            cpuFreqMhz = 16,
            cores = 1,
            flashKb = 253,
            ramKb = 8,
            usbSupport = "USB-UART Bridge (ATmega16U2)",
            uploadProtocol = "wiring",
            uploadSpeed = 115200,
            buildBoard = "AVR_MEGA2560",
            buildCore = "arduino",
            buildVariant = "mega",
            supportedUploadMethods = listOf("STK500v2 Serial (wiring)"),
            vendorIds = listOf(0x2341, 0x2A03),
        ),
        BoardSpec(
            id = "arduino:avr:leonardo",
            name = "Arduino Leonardo",
            family = PlatformFamily.ARDUINO_AVR,
            packageId = "arduino:avr",
            architecture = "avr",
            mcu = "atmega32u4",
            cpuFreqMhz = 16,
            cores = 1,
            flashKb = 28,
            ramKb = 2,
            usbSupport = "Native USB CDC (ATmega32U4)",
            uploadProtocol = "avr109",
            uploadSpeed = 57600,
            buildBoard = "AVR_LEONARDO",
            buildCore = "arduino",
            buildVariant = "leonardo",
            supportedUploadMethods = listOf("AVR109 Native USB CDC (1200bps touch)"),
            vendorIds = listOf(0x2341, 0x2A03),
        ),
        BoardSpec(
            id = "arduino:avr:micro",
            name = "Arduino Micro",
            family = PlatformFamily.ARDUINO_AVR,
            packageId = "arduino:avr",
            architecture = "avr",
            mcu = "atmega32u4",
            cpuFreqMhz = 16,
            cores = 1,
            flashKb = 28,
            ramKb = 2,
            usbSupport = "Native USB CDC (ATmega32U4)",
            uploadProtocol = "avr109",
            uploadSpeed = 57600,
            buildBoard = "AVR_MICRO",
            buildCore = "arduino",
            buildVariant = "micro",
            supportedUploadMethods = listOf("AVR109 Native USB CDC (1200bps touch)"),
            vendorIds = listOf(0x2341, 0x2A03),
        ),
        BoardSpec(
            id = "esp32:esp32:esp32",
            name = "ESP32 Dev Module (WROOM-32)",
            family = PlatformFamily.ESP32,
            packageId = "esp32:esp32",
            architecture = "esp32",
            mcu = "esp32",
            cpuFreqMhz = 240,
            cores = 2,
            flashKb = 4096,
            ramKb = 520,
            psramKb = 0,
            usbSupport = "External USB-UART (CP2102 / CH340)",
            uploadProtocol = "esptool",
            uploadSpeed = 460800,
            buildBoard = "ESP32_DEV",
            buildCore = "esp32",
            buildVariant = "esp32",
            supportedUploadMethods = listOf("ESP32 ROM Serial Bootloader (esptool SLIP)"),
            vendorIds = listOf(0x10C4, 0x1A86, 0x0403),
        ),
        BoardSpec(
            id = "esp32:esp32:esp32wrover",
            name = "ESP32 WROVER Module",
            family = PlatformFamily.ESP32,
            packageId = "esp32:esp32",
            architecture = "esp32",
            mcu = "esp32",
            cpuFreqMhz = 240,
            cores = 2,
            flashKb = 4096,
            ramKb = 520,
            psramKb = 4096,
            usbSupport = "External USB-UART (CP2102 / CH340)",
            uploadProtocol = "esptool",
            uploadSpeed = 460800,
            buildBoard = "ESP32_WROVER",
            buildCore = "esp32",
            buildVariant = "esp32",
            supportedUploadMethods = listOf("ESP32 ROM Serial Bootloader (esptool SLIP)"),
            vendorIds = listOf(0x10C4, 0x1A86),
        ),
        BoardSpec(
            id = "esp32:esp32:esp32s2",
            name = "ESP32-S2 Dev Module",
            family = PlatformFamily.ESP32,
            packageId = "esp32:esp32",
            architecture = "esp32",
            mcu = "esp32s2",
            cpuFreqMhz = 240,
            cores = 1,
            flashKb = 4096,
            ramKb = 320,
            psramKb = 0,
            usbSupport = "Native USB-OTG (CDC / DFU / UF2)",
            uploadProtocol = "esptool",
            uploadSpeed = 460800,
            buildBoard = "ESP32S2_DEV",
            buildCore = "esp32",
            buildVariant = "esp32s2",
            supportedUploadMethods = listOf("ESP32 ROM Serial Bootloader", "Native USB CDC / DFU"),
            vendorIds = listOf(0x303A),
            uf2FamilyId = 0xbfdd4eeeL,
        ),
        BoardSpec(
            id = "esp32:esp32:esp32s3",
            name = "ESP32-S3 Dev Module",
            family = PlatformFamily.ESP32,
            packageId = "esp32:esp32",
            architecture = "esp32",
            mcu = "esp32s3",
            cpuFreqMhz = 240,
            cores = 2,
            flashKb = 8192,
            ramKb = 512,
            psramKb = 8192,
            usbSupport = "Native USB-OTG + USB Serial/JTAG",
            uploadProtocol = "esptool",
            uploadSpeed = 921600,
            buildBoard = "ESP32S3_DEV",
            buildCore = "esp32",
            buildVariant = "esp32s3",
            supportedUploadMethods = listOf("ESP32 ROM Serial Bootloader", "Native USB Serial/JTAG"),
            vendorIds = listOf(0x303A, 0x10C4, 0x1A86),
            uf2FamilyId = 0xc47e5767L,
        ),
        BoardSpec(
            id = "esp32:esp32:esp32s3cam",
            name = "ESP32-S3 CAM (Octal PSRAM)",
            family = PlatformFamily.ESP32,
            packageId = "esp32:esp32",
            architecture = "esp32",
            mcu = "esp32s3",
            cpuFreqMhz = 240,
            cores = 2,
            flashKb = 8192,
            ramKb = 512,
            psramKb = 8192,
            usbSupport = "Native USB-OTG + USB-UART",
            uploadProtocol = "esptool",
            uploadSpeed = 921600,
            buildBoard = "ESP32S3_CAM",
            buildCore = "esp32",
            buildVariant = "esp32s3",
            supportedUploadMethods = listOf("ESP32 ROM Serial Bootloader", "Native USB Serial/JTAG"),
            vendorIds = listOf(0x303A, 0x1A86),
            uf2FamilyId = 0xc47e5767L,
        ),
        BoardSpec(
            id = "esp32:esp32:esp32c3",
            name = "ESP32-C3 Dev Module (RISC-V)",
            family = PlatformFamily.ESP32,
            packageId = "esp32:esp32",
            architecture = "esp32",
            mcu = "esp32c3",
            cpuFreqMhz = 160,
            cores = 1,
            flashKb = 4096,
            ramKb = 400,
            usbSupport = "Native USB Serial/JTAG",
            uploadProtocol = "esptool",
            uploadSpeed = 460800,
            buildBoard = "ESP32C3_DEV",
            buildCore = "esp32",
            buildVariant = "esp32c3",
            supportedUploadMethods = listOf("ESP32 ROM Serial Bootloader", "Native USB Serial/JTAG"),
            vendorIds = listOf(0x303A, 0x10C4, 0x1A86),
        ),
        BoardSpec(
            id = "esp32:esp32:esp32c6",
            name = "ESP32-C6 Dev Module (RISC-V Wi-Fi 6)",
            family = PlatformFamily.ESP32,
            packageId = "esp32:esp32",
            architecture = "esp32",
            mcu = "esp32c6",
            cpuFreqMhz = 160,
            cores = 1,
            flashKb = 4096,
            ramKb = 512,
            usbSupport = "Native USB Serial/JTAG",
            uploadProtocol = "esptool",
            uploadSpeed = 460800,
            buildBoard = "ESP32C6_DEV",
            buildCore = "esp32",
            buildVariant = "esp32c6",
            supportedUploadMethods = listOf("ESP32 ROM Serial Bootloader", "Native USB Serial/JTAG"),
            vendorIds = listOf(0x303A),
        ),
        BoardSpec(
            id = "rp2040:rp2040:rpipico",
            name = "Raspberry Pi Pico",
            family = PlatformFamily.RP_PICO,
            packageId = "rp2040:rp2040",
            architecture = "rp2040",
            mcu = "rp2040",
            cpuFreqMhz = 133,
            cores = 2,
            flashKb = 2048,
            ramKb = 264,
            usbSupport = "Native USB 1.1 CDC + BOOTSEL Mass Storage",
            uploadProtocol = "uf2conv",
            uploadSpeed = 115200,
            buildBoard = "RASPBERRY_PI_PICO",
            buildCore = "rp2040",
            buildVariant = "rpipico",
            supportedUploadMethods = listOf("UF2 Mass Storage (RPI-RP2)", "1200bps CDC Reboot + UF2"),
            vendorIds = listOf(0x2E8A),
            uf2FamilyId = 0xe48bff56L,
        ),
        BoardSpec(
            id = "rp2040:rp2040:rpipicow",
            name = "Raspberry Pi Pico W",
            family = PlatformFamily.RP_PICO,
            packageId = "rp2040:rp2040",
            architecture = "rp2040",
            mcu = "rp2040",
            cpuFreqMhz = 133,
            cores = 2,
            flashKb = 2048,
            ramKb = 264,
            usbSupport = "Native USB 1.1 CDC + CYW43439 Wi-Fi/BLE",
            uploadProtocol = "uf2conv",
            uploadSpeed = 115200,
            buildBoard = "RASPBERRY_PI_PICO_W",
            buildCore = "rp2040",
            buildVariant = "rpipicow",
            supportedUploadMethods = listOf("UF2 Mass Storage (RPI-RP2)", "1200bps CDC Reboot + UF2"),
            vendorIds = listOf(0x2E8A),
            uf2FamilyId = 0xe48bff56L,
        ),
        BoardSpec(
            id = "rp2040:rp2040:rpipico2",
            name = "Raspberry Pi Pico 2 (RP2350)",
            family = PlatformFamily.RP_PICO2,
            packageId = "rp2040:rp2040",
            architecture = "rp2040",
            mcu = "rp2350",
            cpuFreqMhz = 150,
            cores = 2,
            flashKb = 4096,
            ramKb = 520,
            usbSupport = "Native USB 1.1 CDC + RP2350 BOOTSEL",
            uploadProtocol = "uf2conv",
            uploadSpeed = 115200,
            buildBoard = "RASPBERRY_PI_PICO_2",
            buildCore = "rp2040",
            buildVariant = "rpipico2",
            supportedUploadMethods = listOf("UF2 Mass Storage (RP2350)", "1200bps CDC Reboot + UF2"),
            vendorIds = listOf(0x2E8A),
            uf2FamilyId = 0xe48bff59L,
        ),
        BoardSpec(
            id = "rp2040:rp2040:rpipico2w",
            name = "Raspberry Pi Pico 2 W (RP2350)",
            family = PlatformFamily.RP_PICO2,
            packageId = "rp2040:rp2040",
            architecture = "rp2040",
            mcu = "rp2350",
            cpuFreqMhz = 150,
            cores = 2,
            flashKb = 4096,
            ramKb = 520,
            usbSupport = "Native USB 1.1 CDC + CYW43439 Wi-Fi/BLE",
            uploadProtocol = "uf2conv",
            uploadSpeed = 115200,
            buildBoard = "RASPBERRY_PI_PICO_2_W",
            buildCore = "rp2040",
            buildVariant = "rpipico2w",
            supportedUploadMethods = listOf("UF2 Mass Storage (RP2350)", "1200bps CDC Reboot + UF2"),
            vendorIds = listOf(0x2E8A),
            uf2FamilyId = 0xe48bff59L,
        ),
    )
}
