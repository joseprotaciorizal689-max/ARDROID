package com.example.ardroid.boardmanager

import com.example.ardroid.core.model.BoardPackageInfo
import com.example.ardroid.core.model.BoardPackageVersion
import com.example.ardroid.core.model.ToolchainInfo
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull

data class ParsedPackageIndex(
    val packages: List<BoardPackageInfo>,
    val tools: List<ToolchainInfo>,
    val versionedTools: Map<String, ToolchainInfo> = emptyMap(),
)

object PackageIndexParser {

    private val jsonParser = Json { ignoreUnknownKeys = true }

    fun parse(jsonText: String, sourceIndexUrl: String): ParsedPackageIndex {
        val root = jsonParser.parseToJsonElement(jsonText).jsonObject
        val packagesArray = root["packages"] as? JsonArray
            ?: return ParsedPackageIndex(emptyList(), emptyList(), emptyMap())

        val latestPlatforms = linkedMapOf<String, Pair<BoardPackageInfo, String>>()
        val versionsByPkg = linkedMapOf<String, MutableMap<String, BoardPackageVersion>>()
        val parsedTools = linkedMapOf<String, ToolchainInfo>()
        val versionedTools = linkedMapOf<String, ToolchainInfo>()

        for (pkgElem in packagesArray) {
            val pkgObj = pkgElem as? JsonObject ?: continue
            val pkgName = pkgObj.str("name", "unknown")
            val maintainer = pkgObj.str("maintainer", pkgName)

            val platformsArr = pkgObj["platforms"] as? JsonArray
            if (platformsArr != null) {
                for (platElem in platformsArr) {
                    val plat = platElem as? JsonObject ?: continue
                    val arch = plat.str("architecture", "")
                    // Exclude STM32 per initial version specification
                    if (arch.contains("stm32", ignoreCase = true)) continue
                    if (arch !in setOf("avr", "esp32", "rp2040")) continue

                    val version = plat.str("version", "0.0.0")
                    val pkgId = "$pkgName:$arch"

                    val boardsArr = plat["boards"] as? JsonArray
                    val boardNames = buildList {
                        if (boardsArr != null) {
                            for (bElem in boardsArr) {
                                val bName = (bElem as? JsonObject)?.str("name", "").orEmpty()
                                if (bName.isNotBlank()) add(bName)
                            }
                        }
                    }

                    val depsArr = plat["toolsDependencies"] as? JsonArray
                    val reqTools = buildList {
                        if (depsArr != null) {
                            for (dElem in depsArr) {
                                val dep = dElem as? JsonObject ?: continue
                                val tName = dep.str("name", "")
                                val tVer = dep.str("version", "")
                                if (tName.isNotBlank()) add("$tName@$tVer")
                            }
                        }
                    }

                    val checksum = plat.str("checksum", "")
                        .removePrefix("SHA-256:")
                        .trim()

                    val sizeVal = plat["size"]?.jsonPrimitive?.longOrNull
                        ?: plat["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                        ?: 0L

                    val archiveUrl = plat.str("url", "")
                    val desc = "${plat.str("category", "Embedded")} core for $arch (${boardNames.size} boards declared in index)"

                    val verEntry = BoardPackageVersion(
                        version = version,
                        archiveUrl = archiveUrl,
                        archiveSizeBytes = sizeVal,
                        sha256 = checksum,
                        requiredTools = reqTools,
                        supportedBoardNames = boardNames,
                        description = desc,
                    )
                    versionsByPkg.getOrPut(pkgId) { linkedMapOf() }[version] = verEntry

                    val info = BoardPackageInfo(
                        packageId = pkgId,
                        maintainer = maintainer,
                        name = plat.str("name", "$pkgName $arch"),
                        architecture = arch,
                        version = version,
                        description = desc,
                        indexUrl = sourceIndexUrl,
                        archiveUrl = archiveUrl,
                        archiveSizeBytes = sizeVal,
                        sha256 = checksum,
                        requiredTools = reqTools,
                        supportedBoardNames = boardNames,
                    )

                    val existing = latestPlatforms[pkgId]
                    if (existing == null || compareVersions(version, existing.second) > 0) {
                        latestPlatforms[pkgId] = info to version
                    }
                }
            }

            val toolsArr = pkgObj["tools"] as? JsonArray
            if (toolsArr != null) {
                for (tElem in toolsArr) {
                    val toolObj = tElem as? JsonObject ?: continue
                    val toolName = toolObj.str("name", "")
                    val toolVersion = toolObj.str("version", "")
                    if (toolName.isBlank()) continue
                    val systemsArr = toolObj["systems"] as? JsonArray ?: continue

                    var arm64HostUrl = ""
                    var arm64Size = 0L
                    var arm64Sha = ""
                    var hostLabel = ""

                    for (sElem in systemsArr) {
                        val sysObj = sElem as? JsonObject ?: continue
                        val host = sysObj.str("host", "")
                        val isArm64 = host.contains("aarch64", true) || host.contains("arm64", true)
                        val isAll = host.equals("all", true) || host.equals("any", true)
                        if (isArm64 || (isAll && arm64HostUrl.isEmpty())) {
                            if (host.contains("linux", true) || hostLabel.isEmpty() || !hostLabel.contains("linux", true)) {
                                hostLabel = host
                                arm64HostUrl = sysObj.str("url", "")
                                arm64Size = sysObj["size"]?.jsonPrimitive?.longOrNull
                                    ?: sysObj["size"]?.jsonPrimitive?.contentOrNull?.toLongOrNull()
                                    ?: 0L
                                arm64Sha = sysObj.str("checksum", "").removePrefix("SHA-256:").trim()
                            }
                        }
                    }

                    if (arm64HostUrl.isNotBlank()) {
                        val id = "$pkgName:$toolName"
                        val isDataOnlyArchive = hostLabel.equals("all", true) ||
                            hostLabel.equals("any", true) ||
                            toolName.endsWith("-libs", true)
                        val isDesktopGlibc = !isDataOnlyArchive &&
                            !hostLabel.contains("android", true) &&
                            (hostLabel.contains("linux", true) ||
                                arm64HostUrl.contains("linux-gnu", true) ||
                                arm64HostUrl.contains("aarch64-linux", true))
                        val sysrootUrl = inferBionicSysrootUrl(toolName)
                        val displayArch = when {
                            isDesktopGlibc -> "${hostLabel.ifEmpty { "aarch64-linux-gnu" }} (Desktop glibc — incompatible on Android)"
                            hostLabel.isNotBlank() -> hostLabel
                            else -> "aarch64-linux-android"
                        }
                        val desc = if (isDesktopGlibc) {
                            "Upstream $pkgName tool ($hostLabel desktop glibc ELF; requires Android Bionic PIE build in jniLibs + executable-free sysroot)."
                        } else {
                            "Upstream tool from $pkgName index ($hostLabel)"
                        }
                        val toolInfo = ToolchainInfo(
                            id = id,
                            name = toolName,
                            targetArch = displayArch,
                            version = toolVersion,
                            description = desc,
                            binaries = inferBinariesForTool(toolName),
                            downloadUrl = arm64HostUrl,
                            sha256 = arm64Sha,
                            sizeBytes = arm64Size,
                            isDesktopGlibcArchive = isDesktopGlibc,
                            bionicSysrootUrl = sysrootUrl,
                        )
                        versionedTools["$id@$toolVersion"] = toolInfo
                        versionedTools["$toolName@$toolVersion"] = toolInfo
                        val existing = parsedTools[id]
                        if (existing == null || compareVersions(toolVersion, existing.version) > 0) {
                            parsedTools[id] = toolInfo
                        }
                    }
                }
            }
        }

        val finalPackages = latestPlatforms.entries.map { (pkgId, pair) ->
            val sortedVersions = versionsByPkg[pkgId]?.values
                ?.sortedWith { a, b -> compareVersions(b.version, a.version) }
                .orEmpty()
            pair.first.copy(availableVersions = sortedVersions)
        }

        return ParsedPackageIndex(
            packages = finalPackages,
            tools = parsedTools.values.toList(),
            versionedTools = versionedTools,
        )
    }

    private fun JsonObject.str(key: String, default: String = ""): String =
        this[key]?.jsonPrimitive?.contentOrNull ?: default

    const val XTENSA_BIONIC_SYSROOT_URL =
        "https://github.com/joseprotaciorizal689-max/ARDROID/releases/download/bionic-esp32-esp-15.2.0_20251204/ardroid-xtensa-esp-elf-sysroot.tar.xz"
    const val RISCV32_BIONIC_SYSROOT_URL =
        "https://github.com/joseprotaciorizal689-max/ARDROID/releases/download/bionic-esp32-esp-15.2.0_20251204/ardroid-riscv32-esp-elf-sysroot.tar.xz"

    private fun inferBionicSysrootUrl(toolName: String): String = when {
        toolName.equals("esp-x32", true) || toolName.contains("xtensa-esp", true) -> XTENSA_BIONIC_SYSROOT_URL
        toolName.equals("esp-rv32", true) || toolName.contains("riscv32-esp", true) -> RISCV32_BIONIC_SYSROOT_URL
        else -> ""
    }

    private fun inferBinariesForTool(toolName: String): List<String> = when {
        toolName.contains("avr-gcc", true) -> listOf("avr-gcc", "avr-g++", "avr-ar", "avr-objcopy", "avr-size")
        toolName.contains("avrdude", true) -> listOf("avrdude")
        toolName.equals("esp-x32", true) || toolName.contains("xtensa-esp", true) -> listOf(
            "xtensa-esp32s3-elf-g++",
            "xtensa-esp-elf-g++",
            "xtensa-esp32-elf-g++",
            "xtensa-esp32s3-elf-gcc",
            "xtensa-esp-elf-gcc",
            "xtensa-esp32s3-elf-gcc-ar",
            "xtensa-esp-elf-gcc-ar",
            "xtensa-esp32s3-elf-size",
            "xtensa-esp-elf-size",
        )
        toolName.equals("esp-rv32", true) || toolName.contains("riscv32-esp", true) -> listOf(
            "riscv32-esp-elf-g++",
            "riscv32-esp-elf-gcc",
            "riscv32-esp-elf-gcc-ar",
            "riscv32-esp-elf-size",
        )
        toolName.endsWith("-libs", true) -> listOf(toolName)
        toolName.contains("arm-none-eabi", true) || toolName.contains("pqt-gcc", true) -> listOf("arm-none-eabi-gcc", "arm-none-eabi-g++", "arm-none-eabi-objcopy")
        toolName.contains("esptool", true) -> listOf("esptool", "esptool.py")
        toolName.contains("picotool", true) -> listOf("picotool")
        toolName.contains("cmake", true) -> listOf("cmake")
        toolName.contains("ninja", true) -> listOf("ninja")
        else -> listOf(toolName)
    }

    fun compareVersions(v1: String, v2: String): Int {
        val p1 = v1.split(Regex("[^0-9]+")).mapNotNull { it.toIntOrNull() }
        val p2 = v2.split(Regex("[^0-9]+")).mapNotNull { it.toIntOrNull() }
        val maxLen = maxOf(p1.size, p2.size)
        for (i in 0 until maxLen) {
            val a = p1.getOrElse(i) { 0 }
            val b = p2.getOrElse(i) { 0 }
            if (a != b) return a.compareTo(b)
        }
        return v1.compareTo(v2)
    }
}
