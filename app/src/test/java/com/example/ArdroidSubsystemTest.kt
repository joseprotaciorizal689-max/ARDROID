package com.example

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.example.ardroid.boardmanager.BoardsTxtParser
import com.example.ardroid.boardmanager.PackageIndexParser
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ProjectBuildSystem
import com.example.ardroid.editor.CodeEditorEngine
import com.example.ardroid.project.ProjectManager
import com.example.ardroid.storage.ArdroidDatabase
import com.example.ardroid.storage.WorkspaceStorageManager
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ArdroidSubsystemTest {

    @Test
    fun `app name matches ARDROID`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertEquals("ARDROID", ctx.getString(R.string.app_name))
    }

    @Test
    fun `boards txt parser extracts real board specs`() {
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
    fun `code editor auto indent bracket matching and search work`() {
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
    }

    @Test
    fun `project manager creates AVR ESP32 Pico2 templates and exports imports zip`() = runTest {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = ArdroidDatabase.getInstance(ctx)
        val storage = WorkspaceStorageManager(ctx)
        val pm = ProjectManager(db.projectDao(), storage)

        val avrProj = pm.createProject("TestAvr", PlatformFamily.ARDUINO_AVR, ProjectBuildSystem.ARDUINO_SKETCH, "arduino:avr:uno")
        val pico2Proj = pm.createProject("TestPico2", PlatformFamily.RP_PICO2, ProjectBuildSystem.PICO_SDK_CMAKE, "rp2040:rp2040:rpipico2")
        val espProj = pm.createProject("TestEspIdf", PlatformFamily.ESP32, ProjectBuildSystem.ESP_IDF_CMAKE, "esp32:esp32:esp32s3")

        val picoFiles = pm.listProjectFiles(pico2Proj)
        assertTrue(picoFiles.any { it.name == "CMakeLists.txt" })
        assertTrue(picoFiles.any { it.name == "main.c" })
        val picoCmake = pm.readFile(pico2Proj, "CMakeLists.txt")
        assertTrue(picoCmake.contains("rp2350"))

        val espFiles = pm.listProjectFiles(espProj)
        assertTrue(espFiles.any { it.relativePath == "main/main.c" || it.relativePath == "main\\main.c" })

        val baos = ByteArrayOutputStream()
        pm.exportProjectZip(avrProj, baos)
        assertTrue(baos.size() > 50)

        val reimported = pm.importProjectZip("ReimportedAvr", ByteArrayInputStream(baos.toByteArray()))
        val reimportedFiles = pm.listProjectFiles(reimported)
        assertTrue(reimportedFiles.any { it.name.endsWith(".ino") })

        val all = pm.projectsFlow.first()
        assertTrue(all.size >= 4)
    }
}
