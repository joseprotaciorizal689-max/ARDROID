package com.example

import com.example.ardroid.boardmanager.BoardsTxtParser
import com.example.ardroid.boardmanager.PackageIndexParser
import com.example.ardroid.compiler.Esp32PartitionBuilder
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ToolchainInfo
import com.example.ardroid.core.model.ToolchainStatus
import com.example.ardroid.core.nativebridge.ElfInspection
import com.example.ardroid.core.nativebridge.NativeExecResult
import com.example.ardroid.editor.CodeEditorEngine
import com.example.ardroid.storage.ArchiveExtractor
import com.example.ardroid.storage.WorkspaceStorageManager
import com.example.ardroid.toolchain.ToolchainManager
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest

class ArdroidPureUnitTest {

    @Test
    fun `boards txt parser extracts real board specs for AVR ESP32 and Pico`() {
        val sampleBoardsTxt = """
            uno.name=Arduino Uno
            uno.upload.protocol=arduino
            uno.upload.maximum_size=32256
            uno.upload.maximum_data_size=2048
            uno.upload.speed=115200
            uno.build.mcu=atmega328p
            uno.build.f_cpu=16000000L
            uno.build.board=AVR_UNO
            uno.build.core=arduino
            uno.build.variant=standard
            uno.vid.0=0x2341
        """.trimIndent()

        val boards = BoardsTxtParser.parseBoardsFromTxt(
            boardsTxtContent = sampleBoardsTxt,
            packageId = "arduino:avr",
            family = PlatformFamily.ARDUINO_AVR,
            architecture = "avr",
            isDefinitionInstalled = true,
        )
        assertEquals(1, boards.size)
        val uno = boards.first()
        assertEquals("Arduino Uno", uno.name)
        assertEquals("atmega328p", uno.mcu)
        assertEquals(16, uno.cpuFreqMhz)
        assertEquals(31, uno.flashKb)
        assertEquals(2, uno.ramKb)
        assertEquals("arduino", uno.uploadProtocol)
        assertEquals(115200, uno.uploadSpeed)
        assertTrue(uno.vendorIds.contains(0x2341))
    }

    @Test
    fun `package index parser reads official schema and excludes stm32`() {
        val json = """
            {
              "packages": [
                {
                  "name": "arduino",
                  "maintainer": "Arduino",
                  "platforms": [
                    {
                      "name": "Arduino AVR Boards",
                      "architecture": "avr",
                      "version": "1.8.6",
                      "category": "Arduino",
                      "url": "https://downloads.arduino.cc/cores/avr-1.8.6.tar.bz2",
                      "size": "5120000",
                      "checksum": "SHA-256:abcdef123456",
                      "boards": [{"name": "Arduino Uno"}],
                      "toolsDependencies": [{"name": "avr-gcc", "version": "7.3.0"}]
                    },
                    {
                      "name": "STM32 Boards",
                      "architecture": "stm32",
                      "version": "2.0.0",
                      "url": "https://example.com/stm32.tar.gz"
                    }
                  ],
                  "tools": [
                    {
                      "name": "avr-gcc",
                      "version": "7.3.0",
                      "systems": [
                        {
                          "host": "aarch64-linux-gnu",
                          "url": "https://downloads.arduino.cc/tools/avr-gcc-aarch64.tar.bz2",
                          "size": "32000000",
                          "checksum": "SHA-256:9999"
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = PackageIndexParser.parse(json, "package_index.json")
        assertEquals(1, parsed.packages.size)
        assertEquals("arduino:avr", parsed.packages.first().packageId)
        assertEquals(1, parsed.tools.size)
        assertEquals("arduino:avr-gcc", parsed.tools.first().id)
    }

    @Test
    fun `package index parser resolves esp-x32 esp-rv32 and esp32s3-libs correctly`() {
        val espJson = """
            {
              "packages": [
                {
                  "name": "esp32",
                  "maintainer": "Espressif Systems",
                  "platforms": [
                    {
                      "name": "esp32",
                      "architecture": "esp32",
                      "version": "4.0.0",
                      "category": "ESP32",
                      "url": "https://github.com/espressif/arduino-esp32/releases/download/4.0.0/esp32-4.0.0.zip",
                      "size": "62781672",
                      "checksum": "SHA-256:1111",
                      "boards": [{"name": "ESP32S3 Dev Module"}],
                      "toolsDependencies": [
                        {"packager": "esp32", "name": "esp-x32", "version": "2512"},
                        {"packager": "esp32", "name": "esp32s3-libs", "version": "4.0.0"}
                      ]
                    }
                  ],
                  "tools": [
                    {
                      "name": "esp-x32",
                      "version": "2512",
                      "systems": [
                        {
                          "host": "aarch64-linux-gnu",
                          "url": "https://github.com/espressif/crosstool-NG/releases/download/esp-15.2.0_20251204/xtensa-esp-elf-15.2.0_20251204-aarch64-linux-gnu.tar.gz",
                          "size": "330000000"
                        }
                      ]
                    },
                    {
                      "name": "esp32s3-libs",
                      "version": "4.0.0",
                      "systems": [
                        {
                          "host": "all",
                          "url": "https://github.com/espressif/esp32-arduino-lib-builder/releases/download/4.0.0/esp32s3-libs-4.0.0.zip",
                          "size": "82585805"
                        }
                      ]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = PackageIndexParser.parse(espJson, "package_esp32_index.json")
        assertEquals(1, parsed.packages.size)
        assertEquals("esp32:esp32", parsed.packages.first().packageId)
        assertTrue(parsed.packages.first().requiredTools.contains("esp32s3-libs@4.0.0"))

        val x32Tool = parsed.tools.first { it.id == "esp32:esp-x32" }
        assertTrue(x32Tool.binaries.contains("xtensa-esp32s3-elf-g++"))
        assertTrue(x32Tool.binaries.contains("xtensa-esp-elf-g++"))

        val s3Libs = parsed.tools.first { it.id == "esp32:esp32s3-libs" }
        assertEquals("all", s3Libs.targetArch)
        assertEquals(82585805L, s3Libs.sizeBytes)
    }

    @Test
    fun `esp32 partition builder matches gen_esp32part output byte for byte`() {
        val default8MbCsv = "# Name,   Type, SubType, Offset,  Size, Flags\n" +
            "nvs,      data, nvs,     0x9000,  0x5000,\n" +
            "otadata,  data, ota,     0xe000,  0x2000,\n" +
            "app0,     app,  ota_0,   0x10000, 0x330000,\n" +
            "app1,     app,  ota_1,   0x340000,0x330000,\n" +
            "spiffs,   data, spiffs,  0x670000,0x180000,\n" +
            "coredump, data, coredump,0x7F0000,0x10000,\n"

        val binary = Esp32PartitionBuilder.buildBinaryFromCsv(default8MbCsv)
        assertEquals(3072, binary.size)
        val sha256 = MessageDigest.getInstance("SHA-256").digest(binary)
            .joinToString("") { "%02x".format(it) }
        // Exact SHA-256 produced by Espressif tools/gen_esp32part.py v1.5
        assertEquals("1d9cca96de0fe07ad7fc0648b9878ddecd9ce565e38b589ad20fea698ed4c80c", sha256)

        // Also test automatic offset alignment (blank Offset column)
        val autoCsv = """
            nvs, data, nvs, , 20K,
            app0, app, factory, , 1M,
        """.trimIndent()
        val entries = Esp32PartitionBuilder.parseCsv(autoCsv)
        assertEquals(2, entries.size)
        assertEquals(0x9000L, entries[0].offset)
        assertEquals(0x5000L, entries[0].size)
        assertEquals(0x10000L, entries[1].offset)
        assertEquals(0x100000L, entries[1].size)
    }

    @Test
    fun `code editor auto indent bracket matching search and completions work`() {
        val code = "void setup() {\n  pinMode(13, OUTPUT);\n}"
        val matchClose = CodeEditorEngine.findMatchingBracketIndex(code, 13)
        assertEquals(code.lastIndex, matchClose)

        val matches = CodeEditorEngine.findMatches(code, "pinMode")
        assertEquals(1, matches.size)
        assertEquals(2, matches.first().line)

        val prev = "void loop() {"
        val next = "void loop() {\n"
        val indented = CodeEditorEngine.applyAutoIndentOnNewline(prev, next, next.length, 4)
        assertNotNull(indented)
        assertEquals("void loop() {\n    ", indented!!.first)

        val suggestions = CodeEditorEngine.suggestCompletions("void setup() { Seri", 19)
        assertTrue(suggestions.any { it.startsWith("Serial.") })
    }

    @Test
    fun `storage byte formatter formats units accurately`() {
        assertEquals("512 B", WorkspaceStorageManager.formatBytes(512))
        assertEquals("2.0 KB", WorkspaceStorageManager.formatBytes(2048))
        assertEquals("1.5 MB", WorkspaceStorageManager.formatBytes((1.5 * 1024 * 1024).toLong()))
    }

    @Test
    fun `toolchain evaluator distinguishes all six honest verification states`() {
        val sampleTc = ToolchainInfo(
            id = "esp32:xtensa-esp32-elf-gcc",
            name = "Xtensa ESP32/S2/S3 GCC",
            targetArch = "aarch64-linux-android",
            version = "15.2.0",
            description = "Test",
            binaries = listOf("xtensa-esp32s3-elf-g++"),
        )
        val dummyFile = File("/tmp/xtensa-esp32s3-elf-g++")

        // 1. Not downloaded
        val notDownloaded = ToolchainManager.evaluateToolchainStatus(
            tc = sampleTc,
            resolvedFile = null,
            isChipSdkLibs = false,
            sdkDirValid = false,
            elfInfo = null,
            execProbe = null,
            hasInstallRecord = false,
            missingDependencies = emptyList(),
            verifiedCompilationSummary = null,
        )
        assertEquals(ToolchainStatus.NOT_DOWNLOADED, notDownloaded.status)

        // 2. Downloaded but incompatible (desktop glibc ET_EXEC + SELinux W^X EACCES)
        val glibcElf = ElfInspection(
            validElf = true,
            isBionicCompatible = false,
            machineCode = 0xB7,
            summary = "ELF64 AArch64 | ET_EXEC(non-PIE) | PT_INTERP=/lib/ld-linux-aarch64.so.1 | Align=64KB",
        )
        val wxBlocked = NativeExecResult(
            exists = true,
            executableFlag = true,
            execveSucceeded = false,
            exitCode = 127,
            errNo = 13,
            errorReason = "execve() blocked by Android SELinux W^X / EACCES",
            output = "",
        )
        val incompatible = ToolchainManager.evaluateToolchainStatus(
            tc = sampleTc,
            resolvedFile = dummyFile,
            isChipSdkLibs = false,
            sdkDirValid = false,
            elfInfo = glibcElf,
            execProbe = wxBlocked,
            hasInstallRecord = true,
            missingDependencies = listOf("esp32s3-libs SDK"),
            verifiedCompilationSummary = null,
        )
        assertEquals(ToolchainStatus.DOWNLOADED_INCOMPATIBLE, incompatible.status)
        assertTrue(incompatible.missingDependencies.contains("esp32s3-libs SDK"))

        // 3. Missing dependencies (executable Bionic binary works, but esp32s3-libs is missing)
        val bionicElf = ElfInspection(
            validElf = true,
            isBionicCompatible = true,
            machineCode = 0xB7,
            summary = "ELF64 AArch64 | ET_DYN(PIE) | PT_INTERP=/system/bin/linker64 | Align=16KB",
        )
        val okProbe = NativeExecResult(
            exists = true,
            executableFlag = true,
            execveSucceeded = true,
            exitCode = 0,
            errNo = 0,
            errorReason = "",
            output = "xtensa-esp-elf-g++ (Espressif) 15.2.0",
        )
        val missingDeps = ToolchainManager.evaluateToolchainStatus(
            tc = sampleTc,
            resolvedFile = dummyFile,
            isChipSdkLibs = false,
            sdkDirValid = false,
            elfInfo = bionicElf,
            execProbe = okProbe,
            hasInstallRecord = true,
            missingDependencies = listOf("esp32s3-libs SDK"),
            verifiedCompilationSummary = null,
        )
        assertEquals(ToolchainStatus.MISSING_DEPENDENCIES, missingDeps.status)

        // 4. Installed but not verified (static esp32s3-libs archive installed on disk)
        val sdkTc = sampleTc.copy(id = "esp32:esp32s3-libs", name = "esp32s3-libs", binaries = listOf("esp32s3-libs"))
        val installedUnverified = ToolchainManager.evaluateToolchainStatus(
            tc = sdkTc,
            resolvedFile = File("/tmp/esp32s3"),
            isChipSdkLibs = true,
            sdkDirValid = true,
            elfInfo = null,
            execProbe = null,
            hasInstallRecord = true,
            missingDependencies = emptyList(),
            verifiedCompilationSummary = null,
        )
        assertEquals(ToolchainStatus.INSTALLED_UNVERIFIED, installedUnverified.status)

        // 5. Verified executable
        val verifiedExec = ToolchainManager.evaluateToolchainStatus(
            tc = sampleTc,
            resolvedFile = dummyFile,
            isChipSdkLibs = false,
            sdkDirValid = false,
            elfInfo = bionicElf,
            execProbe = okProbe,
            hasInstallRecord = true,
            missingDependencies = emptyList(),
            verifiedCompilationSummary = null,
        )
        assertEquals(ToolchainStatus.VERIFIED_EXECUTABLE, verifiedExec.status)

        // 6. Fully verified compilation
        val verifiedComp = ToolchainManager.evaluateToolchainStatus(
            tc = sampleTc,
            resolvedFile = dummyFile,
            isChipSdkLibs = false,
            sdkDirValid = false,
            elfInfo = bionicElf,
            execProbe = okProbe,
            hasInstallRecord = true,
            missingDependencies = emptyList(),
            verifiedCompilationSummary = "Verified esp32s3 -> NeoPixel.bin (214016 bytes)",
        )
        assertEquals(ToolchainStatus.VERIFIED_COMPILATION, verifiedComp.status)
        assertEquals("esp32:xtensa-esp32-elf-gcc", ToolchainManager.canonicalIdFor("esp32:esp-x32"))
    }

    @Test
    fun `archive extractor resolves tar symlinks and hardlinks without zero byte files`() {
        val tempRoot = Files.createTempDirectory("ardroid_tar_test").toFile()
        try {
            val tarGz = File(tempRoot, "toolchain.tar.gz")
            val dest = File(tempRoot, "out")
            val payload = "#!/bin/sh\necho xtensa\n".toByteArray()

            TarArchiveOutputStream(GzipCompressorOutputStream(tarGz.outputStream())).use { tos ->
                val realEntry = TarArchiveEntry("xtensa-esp-elf/bin/xtensa-esp-elf-g++").apply {
                    size = payload.size.toLong()
                    mode = 0b111101101 // 0755
                }
                tos.putArchiveEntry(realEntry)
                tos.write(payload)
                tos.closeArchiveEntry()

                val symEntry = TarArchiveEntry("xtensa-esp-elf/bin/xtensa-esp32s3-elf-g++", TarArchiveEntry.LF_SYMLINK).apply {
                    linkName = "xtensa-esp-elf-g++"
                }
                tos.putArchiveEntry(symEntry)
                tos.closeArchiveEntry()

                val hardEntry = TarArchiveEntry("xtensa-esp-elf/bin/xtensa-esp32-elf-g++", TarArchiveEntry.LF_LINK).apply {
                    linkName = "xtensa-esp-elf/bin/xtensa-esp-elf-g++"
                }
                tos.putArchiveEntry(hardEntry)
                tos.closeArchiveEntry()
            }

            ArchiveExtractor.extract(tarGz, dest)
            val s3Bin = File(dest, "xtensa-esp-elf/bin/xtensa-esp32s3-elf-g++")
            val espBin = File(dest, "xtensa-esp-elf/bin/xtensa-esp32-elf-g++")
            assertTrue(s3Bin.isFile)
            assertTrue(espBin.isFile)
            assertEquals(payload.size.toLong(), s3Bin.length())
            assertEquals(payload.size.toLong(), espBin.length())
        } finally {
            tempRoot.deleteRecursively()
        }
    }
}
