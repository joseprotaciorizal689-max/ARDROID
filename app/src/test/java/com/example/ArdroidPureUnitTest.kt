package com.example

import com.example.ardroid.boardmanager.BoardsTxtParser
import com.example.ardroid.boardmanager.PackageIndexParser
import com.example.ardroid.compiler.CompilerEngine
import com.example.ardroid.compiler.Esp32PartitionBuilder
import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.OfflineArchiveKind
import com.example.ardroid.core.model.OfflineComponentStatus
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ToolchainInfo
import com.example.ardroid.core.model.ToolchainStatus
import com.example.ardroid.core.model.UsbDriverKind
import com.example.ardroid.core.nativebridge.ElfInspection
import com.example.ardroid.core.nativebridge.NativeExecResult
import com.example.ardroid.editor.CodeEditorEngine
import com.example.ardroid.serialmonitor.SerialMonitorManager
import com.example.ardroid.storage.ArchiveExtractor
import com.example.ardroid.storage.ArdroidDatabase
import com.example.ardroid.storage.BuildRecordEntity
import com.example.ardroid.storage.InstalledLibraryEntity
import com.example.ardroid.storage.InstalledPackageEntity
import com.example.ardroid.storage.InstalledToolchainEntity
import com.example.ardroid.storage.ProjectEntity
import com.example.ardroid.storage.WorkspaceStorageManager
import com.example.ardroid.toolchain.OfflineBootstrapManager
import com.example.ardroid.toolchain.TargetSysrootLayout
import com.example.ardroid.toolchain.ToolchainManager
import com.example.ardroid.uploader.FirmwareUploader
import com.example.ardroid.usb.SerialReadResult
import com.example.ardroid.usb.SerialReadStatus
import com.example.ardroid.usb.SerialTransport
import com.example.ardroid.usb.UsbPermissionEvent
import com.example.ardroid.usb.UsbPermissionRequiredException
import com.example.ardroid.usb.UsbProtocolSupport
import com.example.ardroid.usb.UsbSerialGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.runBlocking
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveOutputStream
import org.apache.commons.compress.compressors.gzip.GzipCompressorOutputStream
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.security.MessageDigest
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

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

    @Test
    fun `toolchain manager maps jniLibs companion binaries accurately`() {
        assertEquals("libavr_gpp.so", ToolchainManager.toJniLibName("avr-g++"))
        assertEquals("libxtensa_esp_elf_gcc_ar.so", ToolchainManager.toJniLibName("xtensa-esp-elf-gcc-ar"))

        val avrGccCandidates = ToolchainManager.companionToolCandidates("libavr_gpp.so", "gcc")
        assertTrue(avrGccCandidates.contains("avr-gcc"))
        assertTrue(avrGccCandidates.contains("libavr_gcc.so"))

        val avrObjcopyCandidates = ToolchainManager.companionToolCandidates("avr-g++", "objcopy")
        assertTrue(avrObjcopyCandidates.contains("avr-objcopy"))
        assertTrue(avrObjcopyCandidates.contains("libavr_objcopy.so"))

        val xtensaArCandidates = ToolchainManager.companionToolCandidates("libxtensa_esp_elf_gpp.so", "gcc-ar")
        assertTrue(xtensaArCandidates.contains("xtensa-esp-elf-gcc-ar"))
        assertTrue(xtensaArCandidates.contains("libxtensa_esp_elf_gcc_ar.so"))

        assertTrue(ToolchainManager.isXtensaUnifiedBinary(File("/data/app/lib/arm64/libxtensa_esp_elf_gpp.so")))
        assertTrue(ToolchainManager.isXtensaUnifiedBinary(File("/opt/xtensa/bin/xtensa-esp32s3-elf-g++")))
    }

    @Test
    fun `esp32 uploader plans S3 vs classic flash regions and decodes SLIP responses`() {
        assertEquals(0x0, FirmwareUploader.esp32BootloaderOffsetForMcu("esp32s3"))
        assertEquals(0x0, FirmwareUploader.esp32BootloaderOffsetForMcu("esp32c3"))
        assertEquals(0x1000, FirmwareUploader.esp32BootloaderOffsetForMcu("esp32"))
        assertEquals(0x1000, FirmwareUploader.esp32BootloaderOffsetForMcu("esp32s2"))

        val tempDir = Files.createTempDirectory("ardroid_esp_flash_test").toFile()
        try {
            File(tempDir, "Blink.bootloader.bin").writeBytes(byteArrayOf(0xE9.toByte(), 0x01, 0x02))
            File(tempDir, "Blink.partitions.bin").writeBytes(byteArrayOf(0xAA.toByte(), 0x50, 0x00))
            File(tempDir, "boot_app0.bin").writeBytes(byteArrayOf(0x01, 0x02))
            val appBin = File(tempDir, "Blink.bin").apply {
                writeBytes(byteArrayOf(0xE9.toByte(), 0x04, 0x02, 0x0F))
            }
            val s3Board = BoardSpec(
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
                usbSupport = "Native USB",
                uploadProtocol = "esptool",
                uploadSpeed = 921600,
                buildBoard = "ESP32S3_DEV",
                buildCore = "esp32",
                buildVariant = "esp32s3",
                supportedUploadMethods = listOf("esptool"),
            )
            val regions = FirmwareUploader.buildEsp32FlashRegions(s3Board, appBin)
            assertEquals(4, regions.size)
            assertEquals(0x0, regions[0].offset)
            assertEquals(0x8000, regions[1].offset)
            assertEquals(0xE000, regions[2].offset)
            assertEquals(0x10000, regions[3].offset)

            // SLIP command escaping: payload containing 0xC0 and 0xDB must escape cleanly
            val cmd = FirmwareUploader.buildSlipCommand(0x03, byteArrayOf(0xC0.toByte(), 0xDB.toByte()))
            assertEquals(0xC0.toByte(), cmd.first())
            assertEquals(0xC0.toByte(), cmd.last())
            val inner = FirmwareUploader.slipUnescape(cmd.copyOfRange(1, cmd.size - 1))
            assertEquals(0x00.toByte(), inner[0])
            assertEquals(0x03.toByte(), inner[1])
            assertEquals(0xC0.toByte(), inner[8])
            assertEquals(0xDB.toByte(), inner[9])

            // Valid SLIP ROM response frame (dir=1, cmd=0x08, size=2, val=0x20120707, status=0, err=0)
            val rawResp = byteArrayOf(
                0x01, 0x08, 0x02, 0x00,
                0x07, 0x07, 0x12, 0x20,
                0x00, 0x00,
            )
            val parsed = FirmwareUploader.parseSlipResponse(rawResp)
            assertNotNull(parsed)
            assertEquals(0x08, parsed!!.command)
            assertEquals(0, parsed.status)
            assertEquals(0, parsed.errorCode)
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `usb protocol support distinguishes CH9102 CDC ACM from CH340 vendor mode and computes baud registers`() {
        // CH9102 / CH343 ("USB Single Serial" 1A86:55D4) uses CDC-ACM framing when USB_CLASS_COMM (2) is present
        assertEquals(
            UsbDriverKind.CDC_ACM,
            UsbProtocolSupport.classifyDriver(0x1A86, 0x55D4, listOf(2, 10)),
        )
        assertEquals(
            UsbDriverKind.CDC_ACM,
            UsbProtocolSupport.classifyDriver(0x1A86, 0x55D4, emptyList()),
        )
        // CH340G (1A86:7523) uses vendor-specific 0xFF interface
        assertEquals(
            UsbDriverKind.CH340,
            UsbProtocolSupport.classifyDriver(0x1A86, 0x7523, listOf(255)),
        )
        // Espressif Native USB JTAG / Serial & CP210x
        assertEquals(
            UsbDriverKind.CDC_ACM,
            UsbProtocolSupport.classifyDriver(0x303A, 0x1001, listOf(2, 10, 255)),
        )
        assertEquals(
            UsbDriverKind.CP210X,
            UsbProtocolSupport.classifyDriver(0x10C4, 0xEA60, listOf(255)),
        )

        for (baud in listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600)) {
            val (reg1312, reg0f2c) = UsbProtocolSupport.computeCh340BaudParams(baud)
            assertTrue("CH340 prescaler bit 7 must be set for $baud", (reg1312 and 0x80) != 0)
            assertTrue("CH340 offset reg valid for $baud", reg0f2c == 0x0007 || reg0f2c == 0x0008)
        }
        assertEquals(0x9F, UsbProtocolSupport.computeCh340ModemControl(dtr = false, rts = false))
        assertEquals(0xFF, UsbProtocolSupport.computeCh340ModemControl(dtr = true, rts = true))
        assertEquals(0xC3, UsbProtocolSupport.computeCh340Lcr(dataBits = 8, stopBits = 1, parity = 0))
    }

    @Test
    fun `serial monitor stays connected across idle timeouts auto connects on permission and handles detach`() = runBlocking {
        class FakeTransport(override val deviceId: Int) : SerialTransport {
            override val deviceName: String = "ESP32-S3 USB Single Serial"
            override val driverKind: UsbDriverKind = UsbDriverKind.CDC_ACM
            private val openFlag = AtomicBoolean(true)
            val rxQueue = ArrayBlockingQueue<SerialReadResult>(32)
            val payloadQueue = ArrayBlockingQueue<ByteArray>(32)

            override fun configurePort(baudRate: Int, dataBits: Int, stopBits: Int, parity: Int) = Unit
            override fun setDtrRts(dtr: Boolean, rts: Boolean) = Unit
            override fun write(data: ByteArray, timeoutMs: Int): Int = data.size
            override fun read(buffer: ByteArray, timeoutMs: Int): Int = -1
            override fun readWithStatus(buffer: ByteArray, timeoutMs: Int): SerialReadResult {
                val res = rxQueue.poll()
                if (res != null) {
                    if (res.status == SerialReadStatus.DATA) {
                        val bytes = payloadQueue.poll() ?: ByteArray(0)
                        bytes.copyInto(buffer, 0, 0, minOf(bytes.size, buffer.size))
                        return SerialReadResult(SerialReadStatus.DATA, bytes.size)
                    }
                    return res
                }
                Thread.sleep(20)
                return SerialReadResult(SerialReadStatus.TIMEOUT, -1)
            }

            override fun purgeRx() = Unit
            override fun isOpen(): Boolean = openFlag.get()
            override fun close() {
                openFlag.set(false)
            }
        }

        val permissionGranted = AtomicBoolean(false)
        val attached = AtomicBoolean(true)
        val openCalls = AtomicInteger(0)
        val activeTransport = FakeTransport(42)

        val gateway = object : UsbSerialGateway {
            val permFlow = MutableSharedFlow<UsbPermissionEvent>(extraBufferCapacity = 8)
            val detachFlow = MutableSharedFlow<Int>(extraBufferCapacity = 8)
            override val permissionEventsFlow = permFlow.asSharedFlow()
            override val detachedDeviceIdsFlow = detachFlow.asSharedFlow()
            override fun hasPermission(deviceId: Int): Boolean = permissionGranted.get()
            override fun isDeviceAttached(deviceId: Int): Boolean = attached.get()
            override fun requestPermission(deviceId: Int): Boolean = permissionGranted.get()
            override fun openConnection(deviceId: Int, baudRate: Int): Result<SerialTransport> {
                if (!permissionGranted.get()) {
                    return Result.failure(UsbPermissionRequiredException(deviceId, "ESP32-S3", "Needs permission"))
                }
                openCalls.incrementAndGet()
                return Result.success(activeTransport)
            }
        }

        val monitor = SerialMonitorManager(gateway)
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            // 1. First connect prompts permission and queues pending auto-connect
            monitor.connect(42, 115200, scope)
            assertFalse(monitor.connectedFlow.value)
            assertEquals(0, openCalls.get())

            // 2. Grant USB permission -> auto-connects without requiring second tap
            permissionGranted.set(true)
            gateway.permFlow.emit(UsbPermissionEvent(42, "ESP32-S3", granted = true))
            val deadline = System.currentTimeMillis() + 1500L
            while (!monitor.connectedFlow.value && System.currentTimeMillis() < deadline) {
                Thread.sleep(15)
            }
            assertTrue("Expected auto-connect after permission grant", monitor.connectedFlow.value)

            // 3. Emit 6 idle bulkTransfer -1 timeouts -> must NOT self-disconnect
            repeat(6) {
                activeTransport.rxQueue.offer(SerialReadResult(SerialReadStatus.TIMEOUT, -1))
            }
            Thread.sleep(120)
            assertTrue("Idle USB timeouts must preserve serial connection", monitor.connectedFlow.value)

            // 4. Receive serial line -> appears in monitor output
            val lineBytes = "NeoPixel ready!\r\n".toByteArray()
            activeTransport.payloadQueue.offer(lineBytes)
            activeTransport.rxQueue.offer(SerialReadResult(SerialReadStatus.DATA, lineBytes.size))
            val rxDeadline = System.currentTimeMillis() + 1500L
            while (monitor.messagesFlow.value.none { it.text == "NeoPixel ready!" } && System.currentTimeMillis() < rxDeadline) {
                Thread.sleep(15)
            }
            assertTrue(monitor.messagesFlow.value.any { it.text == "NeoPixel ready!" })

            // 5. Detach event disconnects cleanly
            attached.set(false)
            gateway.detachFlow.emit(42)
            val detachDeadline = System.currentTimeMillis() + 1500L
            while (monitor.connectedFlow.value && System.currentTimeMillis() < detachDeadline) {
                Thread.sleep(15)
            }
            assertFalse(monitor.connectedFlow.value)
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun `package index parser preserves all selectable core versions sorted descending`() {
        val multiVerJson = """
            {
              "packages": [
                {
                  "name": "esp32",
                  "maintainer": "Espressif Systems",
                  "platforms": [
                    {
                      "name": "esp32",
                      "architecture": "esp32",
                      "version": "2.0.17",
                      "url": "https://example.com/esp32-2.0.17.zip",
                      "size": "42000000",
                      "boards": [{"name": "ESP32S3 Dev Module"}],
                      "toolsDependencies": [{"name": "esp-x32", "version": "2321"}]
                    },
                    {
                      "name": "esp32",
                      "architecture": "esp32",
                      "version": "3.1.1",
                      "url": "https://example.com/esp32-3.1.1.zip",
                      "size": "61000000",
                      "boards": [{"name": "ESP32S3 Dev Module"}, {"name": "ESP32C6 Dev Module"}],
                      "toolsDependencies": [{"name": "esp-x32", "version": "2512"}]
                    },
                    {
                      "name": "esp32",
                      "architecture": "esp32",
                      "version": "3.0.7",
                      "url": "https://example.com/esp32-3.0.7.zip",
                      "size": "55000000",
                      "boards": [{"name": "ESP32S3 Dev Module"}],
                      "toolsDependencies": [{"name": "esp-x32", "version": "2405"}]
                    }
                  ],
                  "tools": [
                    {
                      "name": "esp-x32",
                      "version": "2321",
                      "systems": [{"host": "aarch64-linux-gnu", "url": "https://example.com/x32-2321.tar.gz", "size": "200000000"}]
                    },
                    {
                      "name": "esp-x32",
                      "version": "2512",
                      "systems": [{"host": "aarch64-linux-gnu", "url": "https://example.com/x32-2512.tar.gz", "size": "250000000"}]
                    }
                  ]
                }
              ]
            }
        """.trimIndent()

        val parsed = PackageIndexParser.parse(multiVerJson, "package_esp32_index.json")
        assertEquals(1, parsed.packages.size)
        val pkg = parsed.packages.first()
        assertEquals("3.1.1", pkg.version)
        assertEquals(listOf("3.1.1", "3.0.7", "2.0.17"), pkg.availableVersions.map { it.version })
        assertTrue(parsed.versionedTools.containsKey("esp32:esp-x32@2321"))
        assertTrue(parsed.versionedTools.containsKey("esp32:esp-x32@2512"))
    }

    @Test
    fun `toolchain manager discovers Bionic direct stages and RISC-V Xtensa sysroot trees`() {
        val tempRoot = Files.createTempDirectory("ardroid_sysroot_test").toFile()
        try {
            val sysRoot = File(tempRoot, "riscv32-esp-elf-sysroot")
            File(sysRoot, "riscv32-esp-elf/include/c++/15.2.0/riscv32-esp-elf").mkdirs()
            File(sysRoot, "riscv32-esp-elf/include/c++/15.2.0/backward").mkdirs()
            File(sysRoot, "lib/gcc/riscv32-esp-elf/15.2.0/include").mkdirs()
            File(sysRoot, "lib/gcc/riscv32-esp-elf/15.2.0/rv32imc/ilp32").apply {
                mkdirs()
                File(this, "crtbegin.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
                File(this, "crtend.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }
            File(sysRoot, "riscv32-esp-elf/lib/rv32imc/ilp32").apply {
                mkdirs()
                File(this, "crt0.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }

            val discovered = ToolchainManager.inspectSysrootRoots(
                candidateRoots = listOf(tempRoot),
                targetTriples = listOf("riscv32-esp-elf"),
                mcuMultilibHints = listOf("rv32imc/ilp32", "esp32c3"),
            )
            assertNotNull(discovered)
            assertEquals(sysRoot.canonicalFile, discovered!!.rootDir.canonicalFile)
            assertTrue(discovered.includeDirs.any { it.endsWith(File("riscv32-esp-elf/include/c++/15.2.0")) })
            assertTrue(discovered.includeDirs.any { it.endsWith(File("lib/gcc/riscv32-esp-elf/15.2.0/include")) })
            assertTrue(discovered.crtObjects.containsKey("crtbegin.o"))
            assertTrue(discovered.crtObjects.containsKey("crt0.o"))

            val rvCc1Plus = ToolchainManager.companionToolCandidates("libriscv32_esp_elf_gpp.so", "cc1plus")
            assertTrue(rvCc1Plus.contains("riscv32-esp-elf-cc1plus"))
            assertTrue(rvCc1Plus.contains("libriscv32_esp_elf_cc1plus.so"))

            val xtLd = ToolchainManager.companionToolCandidates("libxtensa_esp_elf_gpp.so", "ld")
            assertTrue(xtLd.contains("xtensa-esp-elf-ld"))
            assertTrue(xtLd.contains("libxtensa_esp_elf_ld.so"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `compiler engine splits flags cleanly for direct Bionic cc1plus as and ld stages`() {
        val tempRoot = Files.createTempDirectory("ardroid_stage_flags").toFile()
        try {
            val definesFile = File(tempRoot, "defines").apply {
                writeText("-DESP32=ESP32 -DARDUINO_BOARD=\"ESP32S3_DEV\" -MMD -MF /tmp/out.d\n")
            }
            val sdkDir = File(tempRoot, "sdk").apply { mkdirs() }
            val sysrootDir = File(tempRoot, "sysroot").apply { mkdirs() }
            val incDir = File(sysrootDir, "xtensa-esp-elf/include").apply { mkdirs() }
            val libDir = File(sysrootDir, "xtensa-esp-elf/lib/esp32s3").apply { mkdirs() }
            val crtBegin = File(libDir, "crtbegin.o").apply { writeBytes(byteArrayOf(1, 2)) }
            val crtEnd = File(libDir, "crtend.o").apply { writeBytes(byteArrayOf(1, 2)) }

            val expanded = CompilerEngine.expandResponseArgs(
                listOf("@${definesFile.absolutePath}", "-mlongcalls", "-Wl,--gc-sections,-EL", "-c")
            )
            assertTrue(expanded.contains("-DESP32=ESP32"))
            assertTrue(expanded.contains("-DARDUINO_BOARD=ESP32S3_DEV"))

            val cc1Flags = CompilerEngine.filterFlagsForCc1(expanded)
            assertTrue(cc1Flags.contains("-DESP32=ESP32"))
            assertFalse(cc1Flags.contains("-c"))
            assertFalse(cc1Flags.contains("-MMD"))
            assertFalse(cc1Flags.contains("-MF"))
            assertFalse(cc1Flags.contains("/tmp/out.d"))
            assertFalse(cc1Flags.any { it.startsWith("-Wl,") })

            val xtAsFlags = CompilerEngine.extractAsFlags(expanded, isRiscV = false)
            assertTrue(xtAsFlags.contains("--longcalls"))

            val rvAsFlags = CompilerEngine.extractAsFlags(
                listOf("-march=rv32imc_zicsr_zifencei", "-mabi=ilp32", "-Wa,-mno-relax"),
                isRiscV = true,
            )
            assertEquals(listOf("-march=rv32imc_zicsr_zifencei", "-mabi=ilp32", "-mno-relax"), rvAsFlags)

            val ldArgs = CompilerEngine.buildDirectLdArgs(
                ldExec = File("/data/app/lib/arm64/libxtensa_esp_elf_ld.so"),
                elfFile = File(tempRoot, "NeoPixel.elf"),
                mapFile = File(tempRoot, "NeoPixel.map"),
                sdkDir = sdkDir,
                memoryType = "qio_qspi",
                sysroot = TargetSysrootLayout(
                    rootDir = sysrootDir,
                    includeDirs = listOf(incDir),
                    libDirs = listOf(libDir),
                    crtObjects = mapOf("crtbegin.o" to crtBegin, "crtend.o" to crtEnd),
                ),
                expandedLdFlags = CompilerEngine.splitLinkArgsFromDriverFlags(listOf("-Wl,--gc-sections", "-Os", "-Tsections.ld")),
                expandedLdLibs = listOf("-lhal", "-lesp_system"),
                objectFiles = listOf(File(tempRoot, "NeoPixel.o")),
                coreArchiveOrObjects = listOf(File(tempRoot, "core.a")),
            )
            assertTrue(ldArgs.contains("--gc-sections"))
            assertTrue(ldArgs.contains("-Tsections.ld"))
            assertTrue(ldArgs.contains("--start-group"))
            assertTrue(ldArgs.contains("-lstdc++"))
            assertTrue(ldArgs.contains("-lgcc"))
            assertFalse(ldArgs.contains("-Os"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `esp32 devkit s3 and c3 sysroot multilib discovery and flash offsets stay aligned`() {
        val tempRoot = Files.createTempDirectory("ardroid_multichip_sysroot").toFile()
        try {
            // Xtensa unified sysroot hosting both esp32 and esp32s3 multilib directories
            val xtSysroot = File(tempRoot, "xtensa-esp-elf-sysroot")
            File(xtSysroot, "xtensa-esp-elf/include/c++/15.2.0/xtensa-esp-elf").mkdirs()
            File(xtSysroot, "lib/gcc/xtensa-esp-elf/15.2.0/include").mkdirs()
            File(xtSysroot, "lib/gcc/xtensa-esp-elf/15.2.0/esp32").apply {
                mkdirs()
                File(this, "crtbegin.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }
            File(xtSysroot, "lib/gcc/xtensa-esp-elf/15.2.0/esp32s3").apply {
                mkdirs()
                File(this, "crtbegin.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }

            // RISC-V sysroot hosting esp32c3 rv32imc/ilp32 multilib
            val rvSysroot = File(tempRoot, "riscv32-esp-elf-sysroot")
            File(rvSysroot, "riscv32-esp-elf/include/c++/15.2.0/riscv32-esp-elf").mkdirs()
            File(rvSysroot, "lib/gcc/riscv32-esp-elf/15.2.0/rv32imc/ilp32").apply {
                mkdirs()
                File(this, "crtbegin.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }

            val esp32Layout = ToolchainManager.inspectSysrootRoots(
                candidateRoots = listOf(tempRoot),
                targetTriples = listOf("xtensa-esp-elf"),
                mcuMultilibHints = listOf("esp32"),
            )
            assertNotNull(esp32Layout)
            assertTrue(esp32Layout!!.libDirs.first().endsWith(File("esp32")))
            assertEquals(0x1000, FirmwareUploader.esp32BootloaderOffsetForMcu("esp32"))

            val s3Layout = ToolchainManager.inspectSysrootRoots(
                candidateRoots = listOf(tempRoot),
                targetTriples = listOf("xtensa-esp-elf"),
                mcuMultilibHints = listOf("esp32s3"),
            )
            assertNotNull(s3Layout)
            assertTrue(s3Layout!!.libDirs.first().endsWith(File("esp32s3")))
            assertEquals(0x0, FirmwareUploader.esp32BootloaderOffsetForMcu("esp32s3"))

            val c3Layout = ToolchainManager.inspectSysrootRoots(
                candidateRoots = listOf(tempRoot),
                targetTriples = listOf("riscv32-esp-elf"),
                mcuMultilibHints = listOf("rv32imc/ilp32", "esp32c3"),
            )
            assertNotNull(c3Layout)
            assertTrue(c3Layout!!.libDirs.first().endsWith(File("rv32imc/ilp32")))
            assertEquals(0x0, FirmwareUploader.esp32BootloaderOffsetForMcu("esp32c3"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `ardroid room database impl and dao schema remain compatible for apk upgrades`() {
        val implClass = Class.forName("com.example.ardroid.storage.ArdroidDatabase_Impl")
        assertTrue(ArdroidDatabase::class.java.isAssignableFrom(implClass))
        val daoMethods = ArdroidDatabase::class.java.methods.map { it.name }.toSet()
        assertTrue(daoMethods.contains("projectDao"))
        assertTrue(daoMethods.contains("installedPackageDao"))
        assertTrue(daoMethods.contains("installedLibraryDao"))
        assertTrue(daoMethods.contains("installedToolchainDao"))
        assertTrue(daoMethods.contains("buildRecordDao"))

        // Instantiate entities with canonical defaults to confirm backward-compatible v1 field layout
        val proj = ProjectEntity(
            id = "p1",
            name = "NeoPixel",
            rootPath = "/tmp/p1",
            platformFamily = "ESP32",
            buildSystem = "ARDUINO_SKETCH",
            targetBoardId = "esp32:esp32:esp32s3",
            activeFileRelativePath = "NeoPixel.ino",
        )
        assertEquals("", proj.customBuildFlags)
    }

    @Test
    fun `bionic jniLibs directory strictly shadows legacy desktop binaries in filesDir`() {
        val tempRoot = Files.createTempDirectory("ardroid_precedence_test").toFile()
        try {
            val nativeLibDir = File(tempRoot, "nativeLibraryDir").apply { mkdirs() }
            val filesToolDir = File(tempRoot, "filesToolchains/esp32_xtensa-esp32s3-elf-gcc/bin").apply { mkdirs() }

            val bionicGpp = File(nativeLibDir, "libxtensa_esp_elf_gpp.so").apply {
                writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }
            File(filesToolDir, "xtensa-esp32s3-elf-g++").apply {
                writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }

            // Even when xtensa-esp32s3-elf-g++ is listed before xtensa-esp-elf-g++,
            // nativeLibraryDir (dir[0]) must win over filesToolDir (dir[1])
            val resolved = ToolchainManager.findFirstExecutableInOrder(
                candidates = listOf("xtensa-esp32s3-elf-g++", "xtensa-esp-elf-g++", "xtensa-esp32-elf-g++"),
                searchDirs = listOf(nativeLibDir, filesToolDir.parentFile!!),
            )
            assertNotNull(resolved)
            assertEquals(bionicGpp.canonicalFile, resolved!!.canonicalFile)

            assertEquals("esp32:xtensa-esp32-elf-gcc", ToolchainManager.canonicalIdFor("esp32:xtensa-esp32s3-elf-gcc"))
            assertEquals("esp32:xtensa-esp32-elf-gcc", ToolchainManager.canonicalIdFor("esp32:esp-x32"))
            assertEquals("esp32:riscv32-esp-elf-gcc", ToolchainManager.canonicalIdFor("esp32:esp-rv32"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `offline bundle manifest parses and bundled esp32 partition csvs compile cleanly`() {
        val manifestFile = File("src/main/assets/ardroid_offline/offline_bundle_manifest.json")
        assertTrue("Expected offline_bundle_manifest.json at ${manifestFile.absolutePath}", manifestFile.isFile)
        val manifest = OfflineBootstrapManager.parseManifest(manifestFile.readText())
        assertTrue(manifest.archives.any { it.kind == OfflineArchiveKind.PARTITIONS && !it.optional })
        assertTrue(manifest.archives.any { it.kind == OfflineArchiveKind.SYSROOT && it.toolchainId == "arduino:avr-gcc" })
        assertTrue(manifest.archives.any { it.kind == OfflineArchiveKind.SYSROOT && it.toolchainId == "rp2040:arm-none-eabi-gcc" })
        assertTrue(manifest.archives.any { it.kind == OfflineArchiveKind.CHIP_SDK_LIBS && it.architecture == "esp32s3" })
        assertTrue(manifest.archives.any { it.kind == OfflineArchiveKind.CHIP_SDK_LIBS && it.architecture == "esp32c6" })

        val partDir = File("src/main/assets/ardroid_offline/partitions")
        for (name in listOf("default.csv", "default_8MB.csv", "huge_app.csv", "min_spiffs.csv")) {
            val csv = File(partDir, name)
            assertTrue("Missing partition asset $name", csv.isFile)
            val bin = Esp32PartitionBuilder.buildBinaryFromCsv(csv.readText())
            assertEquals("Partition binary for $name must be 3072 bytes", 3072, bin.size)
        }
    }

    @Test
    fun `offline bootstrap strips elf executables from filesDir while preserving crt objects and static libs`() {
        val tempRoot = Files.createTempDirectory("ardroid_wx_strip").toFile()
        try {
            val hdrDir = File(tempRoot, "xtensa-esp-elf/include").apply { mkdirs() }
            val headerFile = File(hdrDir, "Arduino.h").apply { writeText("#pragma once\n") }
            val libDir = File(tempRoot, "xtensa-esp-elf/lib").apply { mkdirs() }

            // ELF ET_REL (e_type = 1) object file (CRT object - MUST BE KEPT)
            val crtObj = File(libDir, "crtbegin.o").apply {
                writeBytes(ByteArray(32).apply {
                    this[0] = 0x7F; this[1] = 'E'.code.toByte(); this[2] = 'L'.code.toByte(); this[3] = 'F'.code.toByte()
                    this[5] = 1 // little-endian
                    this[16] = 1; this[17] = 0 // ET_REL
                })
            }
            // ar static library (MUST BE KEPT)
            val staticLib = File(libDir, "libc.a").apply { writeText("!<arch>\ndummy") }
            // Desktop ELF ET_EXEC (e_type = 2) executable (MUST BE STRIPPED)
            val etExec = File(libDir, "cc1plus").apply {
                writeBytes(ByteArray(32).apply {
                    this[0] = 0x7F; this[1] = 'E'.code.toByte(); this[2] = 'L'.code.toByte(); this[3] = 'F'.code.toByte()
                    this[5] = 1
                    this[16] = 2; this[17] = 0 // ET_EXEC
                })
            }
            // Shared / PIE ELF ET_DYN (e_type = 3) (MUST BE STRIPPED)
            val etDyn = File(libDir, "libxtensa_esp32s3.so").apply {
                writeBytes(ByteArray(32).apply {
                    this[0] = 0x7F; this[1] = 'E'.code.toByte(); this[2] = 'L'.code.toByte(); this[3] = 'F'.code.toByte()
                    this[5] = 1
                    this[16] = 3; this[17] = 0 // ET_DYN
                })
            }

            val strippedCount = OfflineBootstrapManager.stripNonDataElfExecutables(tempRoot)
            assertEquals(2, strippedCount)
            assertFalse(etExec.exists())
            assertFalse(etDyn.exists())
            assertTrue(crtObj.exists())
            assertTrue(staticLib.exists())
            assertTrue(headerFile.exists())
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `offline readiness evaluator accurately distinguishes full partial unbundled and incompatible states`() {
        val bionicElf = ElfInspection(true, true, 0xB7, "ELF64 AArch64 | ET_DYN(PIE) | PT_INTERP=/system/bin/linker64 | Align=16KB")
        val glibcElf = ElfInspection(true, false, 0xB7, "ELF64 AArch64 | ET_EXEC(non-PIE) | PT_INTERP=/lib/ld-linux-aarch64.so.1 | Align=64KB")
        val okProbe = NativeExecResult(true, true, true, 0, 0, "", "xtensa-esp-elf-g++ 15.2.0")
        val wxFailProbe = NativeExecResult(true, true, false, 127, 13, "execve() blocked by SELinux W^X", "")

        val ready = OfflineBootstrapManager.evaluateTargetReadiness(
            targetId = "esp32s3",
            displayName = "ESP32-S3",
            familyLabel = "ESP32-S3",
            compilerExec = File("/data/app/lib/arm64/libxtensa_esp_elf_gpp.so"),
            elfInfo = bionicElf,
            execProbe = okProbe,
            stagesReady = true,
            sysrootReady = true,
            coreReady = true,
            sdkLibsReady = true,
            builtinFallbackUsed = false,
            smokeTestPassed = true,
            smokeTestSummary = "GNU Bionic stages compiled smoke.o",
            requiredCompilerName = "xtensa-esp-elf-g++",
            requiredSysrootLabel = "xtensa-esp-elf",
            requiredPackageId = "esp32:esp32",
            requiredSdkLibsLabel = "esp32s3-libs",
            dynPluginMcu = "esp32s3",
            dynPluginReady = true,
        )
        assertEquals(OfflineComponentStatus.VERIFIED_READY, ready.status)
        assertTrue(ready.missingItems.isEmpty())

        val partialBuiltIn = OfflineBootstrapManager.evaluateTargetReadiness(
            targetId = "avr",
            displayName = "Arduino AVR",
            familyLabel = "AVR",
            compilerExec = null,
            elfInfo = null,
            execProbe = null,
            stagesReady = false,
            sysrootReady = false,
            coreReady = false,
            sdkLibsReady = true,
            builtinFallbackUsed = true,
            smokeTestPassed = true,
            smokeTestSummary = "Built-in libardroid_avrcc.so -> Intel HEX (180B flash)",
            requiredCompilerName = "avr-g++",
            requiredSysrootLabel = "avr",
            requiredPackageId = "arduino:avr",
            requiredSdkLibsLabel = "",
        )
        assertEquals(OfflineComponentStatus.PARTIAL_MISSING_RESOURCES, partialBuiltIn.status)
        assertTrue(partialBuiltIn.smokeTestPassed)

        val unbundled = OfflineBootstrapManager.evaluateTargetReadiness(
            targetId = "esp32c6",
            displayName = "ESP32-C6",
            familyLabel = "ESP32-C6",
            compilerExec = null,
            elfInfo = null,
            execProbe = null,
            stagesReady = false,
            sysrootReady = false,
            coreReady = false,
            sdkLibsReady = false,
            builtinFallbackUsed = false,
            smokeTestPassed = false,
            smokeTestSummary = "",
            requiredCompilerName = "riscv32-esp-elf-g++",
            requiredSysrootLabel = "riscv32-esp-elf",
            requiredPackageId = "esp32:esp32",
            requiredSdkLibsLabel = "esp32c6-libs",
        )
        assertEquals(OfflineComponentStatus.NOT_BUNDLED_IN_APK, unbundled.status)

        val incompatible = OfflineBootstrapManager.evaluateTargetReadiness(
            targetId = "esp32",
            displayName = "ESP32",
            familyLabel = "ESP32",
            compilerExec = File("/data/user/0/files/xtensa-esp32-elf-g++"),
            elfInfo = glibcElf,
            execProbe = wxFailProbe,
            stagesReady = true,
            sysrootReady = true,
            coreReady = true,
            sdkLibsReady = true,
            builtinFallbackUsed = false,
            smokeTestPassed = false,
            smokeTestSummary = "",
            requiredCompilerName = "xtensa-esp-elf-g++",
            requiredSysrootLabel = "xtensa-esp-elf",
            requiredPackageId = "esp32:esp32",
            requiredSdkLibsLabel = "esp32-libs",
        )
        assertEquals(OfflineComponentStatus.INCOMPATIBLE, incompatible.status)
    }

    @Test
    fun `avr and arm none eabi sysroot layouts and jni stage names resolve cleanly`() {
        val tempRoot = Files.createTempDirectory("ardroid_avr_arm_sysroot").toFile()
        try {
            val avrSysroot = File(tempRoot, "avr-sysroot")
            File(avrSysroot, "avr/include/avr").apply {
                mkdirs()
                File(this, "io.h").writeText("/* io.h */\n")
            }
            File(avrSysroot, "avr/lib/avr5").apply {
                mkdirs()
                File(this, "crtatmega328p.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }

            val avrLayout = ToolchainManager.inspectSysrootRoots(
                candidateRoots = listOf(tempRoot),
                targetTriples = listOf("avr"),
                mcuMultilibHints = listOf("avr5"),
            )
            assertNotNull(avrLayout)
            assertTrue(avrLayout!!.libDirs.first().endsWith(File("avr5")))

            val armSysroot = File(tempRoot, "arm-none-eabi-sysroot")
            File(armSysroot, "arm-none-eabi/include/c++/12.3.0/arm-none-eabi").mkdirs()
            File(armSysroot, "arm-none-eabi/lib/thumb/v8-m.main+fp/hard").apply {
                mkdirs()
                File(this, "crt0.o").writeBytes(byteArrayOf(0x7F, 'E'.code.toByte(), 'L'.code.toByte(), 'F'.code.toByte()))
            }

            val rp2350Layout = ToolchainManager.inspectSysrootRoots(
                candidateRoots = listOf(tempRoot),
                targetTriples = listOf("arm-none-eabi"),
                mcuMultilibHints = listOf("thumb/v8-m.main+fp/hard"),
            )
            assertNotNull(rp2350Layout)
            assertTrue(rp2350Layout!!.crtObjects.containsKey("crt0.o"))

            assertEquals(listOf("arm-none-eabi-cc1plus", "libarm_none_eabi_cc1plus.so"),
                ToolchainManager.companionToolCandidates("libarm_none_eabi_gpp.so", "cc1plus"))
            assertEquals(listOf("avr-ld", "libavr_ld.so"),
                ToolchainManager.companionToolCandidates("libavr_gpp.so", "ld"))
        } finally {
            tempRoot.deleteRecursively()
        }
    }

    @Test
    fun `version properties enforces semantic versionName and monotonic versionCode above r7`() {
        val propsFile = File("../version.properties").let { if (it.isFile) it else File("version.properties") }
        assertTrue("Expected version.properties at ${propsFile.absolutePath}", propsFile.isFile)
        val props = java.util.Properties().apply { propsFile.inputStream().use { load(it) } }
        val code = props.getProperty("ARDROID_VERSION_CODE")?.toIntOrNull() ?: 0
        val name = props.getProperty("ARDROID_VERSION_NAME").orEmpty()
        assertTrue("versionCode ($code) must stay strictly > 107 for r7 upgrade compatibility", code > 107)
        assertTrue("versionName ($name) must follow semantic MAJOR.MINOR.PATCH format",
            Regex("""^\d+\.\d+\.\d+(-[0-9A-Za-z.-]+)?$""").matches(name))
    }

    @Test
    fun `offline bootstrap preserves extracted resources when sha256 matches and updates on change`() {
        val tempDir = Files.createTempDirectory("ardroid_upgrade_skip").toFile()
        try {
            File(tempDir, "avr/include/avr").apply {
                mkdirs()
                File(this, "io.h").writeText("#pragma once\n")
            }
            val shaV1 = "abc123def456"
            OfflineBootstrapManager.recordExtractedArchiveSha256(tempDir, shaV1)

            // Same SHA-256 across APK upgrade -> skip redundant re-extraction
            assertTrue(
                OfflineBootstrapManager.shouldSkipArchiveExtraction(
                    destDir = tempDir,
                    requiredPaths = listOf("avr/include/avr/io.h"),
                    expectedSha256 = shaV1,
                )
            )

            // Updated SHA-256 in a newer APK -> do not skip, trigger clean re-extraction
            assertFalse(
                OfflineBootstrapManager.shouldSkipArchiveExtraction(
                    destDir = tempDir,
                    requiredPaths = listOf("avr/include/avr/io.h"),
                    expectedSha256 = "999888777666",
                )
            )
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ci workflows and offline manifest agree on all mandatory archive and jni stage names`() {
        val manifest = OfflineBootstrapManager.parseManifest(
            File("src/main/assets/ardroid_offline/offline_bundle_manifest.json").readText()
        )
        val rootDir = File("..").let { if (File(it, ".github/workflows").isDirectory) it else File(".") }
        val toolchainWf = File(rootDir, ".github/workflows/build-esp32-bionic-toolchain.yml").readText()
        val apkWf = File(rootDir, ".github/workflows/build-apk.yml").readText()

        // Every .tar.xz declared in offline_bundle_manifest.json must be produced by toolchain CI and verified by APK CI
        val declaredTarXzs = manifest.archives
            .map { it.assetPath.substringAfterLast('/') }
            .filter { it.endsWith(".tar.xz") }
        assertEquals(12, declaredTarXzs.size)
        for (tarName in declaredTarXzs) {
            assertTrue("Toolchain CI missing $tarName", toolchainWf.contains(tarName))
            assertTrue("APK CI missing $tarName", apkWf.contains(tarName))
        }

        // All 4 jniLibs Bionic archives must be produced and verified across both workflows
        for (jniTar in listOf(
            "ardroid-avr-jnilibs-arm64.tar.xz",
            "ardroid-arm-none-eabi-jnilibs-arm64.tar.xz",
            "ardroid-xtensa-esp-elf-jnilibs-arm64.tar.xz",
            "ardroid-riscv32-esp-elf-jnilibs-arm64.tar.xz",
        )) {
            assertTrue("Toolchain CI missing $jniTar", toolchainWf.contains(jniTar))
            assertTrue("APK CI missing $jniTar", apkWf.contains(jniTar))
        }

        // Verify fail-closed complete-offline gate and signing key protection are present
        assertTrue(apkWf.contains("COMPLETE OFFLINE BUILD"))
        assertTrue(apkWf.contains("PARTIAL / DEVELOPMENT BUILD"))
        assertTrue(apkWf.contains("Missing DEBUG_KEYSTORE_BASE64 secret"))
        assertTrue(toolchainWf.contains("workflow_call:"))
    }

    @Test
    fun `ci canadian cross workflows provide clang integrated assembler wrapper for all architectures`() {
        val rootDir = File("..").let { if (File(it, ".github/workflows").isDirectory) it else File(".") }
        val wrapperScript = File(rootDir, "scripts/toolchain/setup_ndk_host_wrappers.sh")
        assertTrue("Expected NDK host wrapper script at ${wrapperScript.absolutePath}", wrapperScript.isFile)
        val scriptText = wrapperScript.readText()

        assertTrue(scriptText.contains("aarch64-linux-android-as"))
        assertTrue(scriptText.contains("\"-c\" \"-x\" \"assembler\""))
        assertTrue(scriptText.contains("must NOT point to llvm-as"))
        assertTrue(scriptText.contains("PREFLIGHT PASSED"))

        val toolchainWf = File(rootDir, ".github/workflows/build-esp32-bionic-toolchain.yml").readText()
        val apkWf = File(rootDir, ".github/workflows/build-apk.yml").readText()

        val wrapperInvocations = Regex("""setup_ndk_host_wrappers\.sh""").findAll(toolchainWf).count()
        assertTrue(
            "Both build-esp-bionic-toolchain and build-avr-arm-bionic-toolchain must invoke setup_ndk_host_wrappers.sh",
            wrapperInvocations >= 3 // CFG_HASH + 2 build jobs
        )
        val asExports = Regex("""AS_FOR_HOST="/tmp/ndk-ctng-host/bin/aarch64-linux-android-as"""").findAll(toolchainWf).count()
        assertEquals("Both Canadian-cross jobs must export AS_FOR_HOST", 2, asExports)
        val ldExports = Regex("""LD_FOR_HOST="/tmp/ndk-ctng-host/bin/aarch64-linux-android-ld"""").findAll(toolchainWf).count()
        assertEquals("Both Canadian-cross jobs must export LD_FOR_HOST", 2, ldExports)

        val cfgHashRegex = Regex("""CFG_HASH="\$\(sha256sum ([^|]+) \| sha256sum""")
        val toolchainCfgInputs = cfgHashRegex.find(toolchainWf)?.groupValues?.get(1)?.trim()
        val apkCfgInputs = cfgHashRegex.find(apkWf)?.groupValues?.get(1)?.trim()
        assertNotNull("Toolchain workflow CFG_HASH missing", toolchainCfgInputs)
        assertNotNull("APK workflow CFG_HASH missing", apkCfgInputs)
        assertEquals("Both workflows must hash identical files for deterministic toolchain tag", toolchainCfgInputs, apkCfgInputs)
    }
}
