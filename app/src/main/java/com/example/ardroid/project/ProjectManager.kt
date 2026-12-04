package com.example.ardroid.project

import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.model.ProjectBuildSystem
import com.example.ardroid.core.model.ProjectFileItem
import com.example.ardroid.storage.ProjectDao
import com.example.ardroid.storage.ProjectEntity
import com.example.ardroid.storage.WorkspaceStorageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.withContext
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID

class ProjectManager(
    private val projectDao: ProjectDao,
    private val storage: WorkspaceStorageManager,
) {
    val projectsFlow: Flow<List<ProjectEntity>> = projectDao.observeAll()

    suspend fun ensureStarterProjectsIfEmpty() = withContext(Dispatchers.IO) {
        // Only create starter workspace project on very first launch if directory is empty
        val existingDirs = storage.projectsDir.listFiles()?.filter { it.isDirectory }.orEmpty()
        if (existingDirs.isEmpty()) {
            createProject(
                name = "Blink_AVR",
                family = PlatformFamily.ARDUINO_AVR,
                buildSystem = ProjectBuildSystem.ARDUINO_SKETCH,
                boardId = "arduino:avr:uno",
            )
        }
    }

    suspend fun createProject(
        name: String,
        family: PlatformFamily,
        buildSystem: ProjectBuildSystem,
        boardId: String,
    ): ProjectEntity = withContext(Dispatchers.IO) {
        val sanitized = name.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_").ifEmpty { "Sketch" }
        val id = "${sanitized}_${UUID.randomUUID().toString().take(6)}"
        val projectRoot = File(storage.projectsDir, id).apply { mkdirs() }

        val activeFile = when (buildSystem) {
            ProjectBuildSystem.ARDUINO_SKETCH -> {
                val mainName = "$sanitized.ino"
                val code = when (family) {
                    PlatformFamily.ARDUINO_AVR -> """
                        |// ARDROID Arduino AVR Sketch
                        |// Target Board: $boardId
                        |
                        |const uint8_t STATUS_LED = LED_BUILTIN;
                        |unsigned long lastToggleMs = 0;
                        |bool ledState = false;
                        |
                        |void printHeartbeat(bool state);
                        |
                        |void setup() {
                        |    pinMode(STATUS_LED, OUTPUT);
                        |    Serial.begin(115200);
                        |    Serial.println("ARDROID AVR firmware initialized");
                        |}
                        |
                        |void loop() {
                        |    unsigned long now = millis();
                        |    if (now - lastToggleMs >= 500) {
                        |        lastToggleMs = now;
                        |        ledState = !ledState;
                        |        digitalWrite(STATUS_LED, ledState ? HIGH : LOW);
                        |        printHeartbeat(ledState);
                        |    }
                        |}
                        |
                        |void printHeartbeat(bool state) {
                        |    Serial.print("LED=");
                        |    Serial.println(state ? "HIGH" : "LOW");
                        |}
                    """.trimMargin()
                    PlatformFamily.ESP32 -> """
                        |#include <Arduino.h>
                        |
                        |#ifndef LED_BUILTIN
                        |#define LED_BUILTIN 2
                        |#endif
                        |
                        |void setup() {
                        |    pinMode(LED_BUILTIN, OUTPUT);
                        |    Serial.begin(115200);
                        |    delay(100);
                        |    Serial.printf("ESP32 Chip: %s Rev %d (%d cores)\n",
                        |                  ESP.getChipModel(), ESP.getChipRevision(), ESP.getChipCores());
                        |}
                        |
                        |void loop() {
                        |    digitalWrite(LED_BUILTIN, HIGH);
                        |    delay(250);
                        |    digitalWrite(LED_BUILTIN, LOW);
                        |    delay(750);
                        |    Serial.printf("Free Heap: %u bytes\n", ESP.getFreeHeap());
                        |}
                    """.trimMargin()
                    PlatformFamily.RP_PICO, PlatformFamily.RP_PICO2 -> """
                        |#include <Arduino.h>
                        |
                        |void setup() {
                        |    pinMode(LED_BUILTIN, OUTPUT);
                        |    Serial.begin(115200);
                        |    Serial.println("Raspberry Pi Pico ready");
                        |}
                        |
                        |void loop() {
                        |    digitalWrite(LED_BUILTIN, !digitalRead(LED_BUILTIN));
                        |    delay(500);
                        |}
                    """.trimMargin()
                }
                File(projectRoot, mainName).writeText(code)
                File(projectRoot, "board_config.h").writeText(
                    """
                    |#pragma once
                    |
                    |#define ARDROID_TARGET_BOARD "$boardId"
                    |#define ARDROID_SERIAL_BAUD 115200
                    """.trimMargin()
                )
                mainName
            }
            ProjectBuildSystem.ESP_IDF_CMAKE -> {
                val mainDir = File(projectRoot, "main").apply { mkdirs() }
                File(projectRoot, "CMakeLists.txt").writeText(
                    """
                    |cmake_minimum_required(VERSION 3.16)
                    |include(${'$'}ENV{IDF_PATH}/tools/cmake/project.cmake)
                    |project($sanitized)
                    """.trimMargin()
                )
                File(mainDir, "CMakeLists.txt").writeText(
                    """
                    |idf_component_register(SRCS "main.c"
                    |                       INCLUDE_DIRS ".")
                    """.trimMargin()
                )
                File(mainDir, "main.c").writeText(
                    """
                    |#include <stdio.h>
                    |#include "freertos/FreeRTOS.h"
                    |#include "freertos/task.h"
                    |#include "esp_chip_info.h"
                    |
                    |void app_main(void) {
                    |    esp_chip_info_t info;
                    |    esp_chip_info(&info);
                    |    printf("ESP-IDF running on %d cores\n", info.cores);
                    |    while (1) {
                    |        vTaskDelay(pdMS_TO_TICKS(1000));
                    |    }
                    |}
                    """.trimMargin()
                )
                File(projectRoot, "sdkconfig.defaults").writeText(
                    """
                    |CONFIG_IDF_TARGET="esp32"
                    |CONFIG_ESP_MAIN_TASK_STACK_SIZE=4096
                    """.trimMargin()
                )
                "main/main.c"
            }
            ProjectBuildSystem.PICO_SDK_CMAKE -> {
                val mcuTarget = if (family == PlatformFamily.RP_PICO2) "rp2350" else "rp2040"
                val boardFlag = if (family == PlatformFamily.RP_PICO2) "pico2" else "pico"
                File(projectRoot, "CMakeLists.txt").writeText(
                    """
                    |cmake_minimum_required(VERSION 3.13)
                    |set(PICO_BOARD $boardFlag)
                    |set(PICO_PLATFORM $mcuTarget)
                    |include(pico_sdk_import.cmake)
                    |project($sanitized C CXX ASM)
                    |set(CMAKE_C_STANDARD 11)
                    |set(CMAKE_CXX_STANDARD 17)
                    |pico_sdk_init()
                    |
                    |add_executable($sanitized main.c)
                    |target_link_libraries($sanitized pico_stdlib)
                    |pico_enable_stdio_usb($sanitized 1)
                    |pico_enable_stdio_uart($sanitized 0)
                    |pico_add_extra_outputs($sanitized)
                    """.trimMargin()
                )
                File(projectRoot, "main.c").writeText(
                    """
                    |#include <stdio.h>
                    |#include "pico/stdlib.h"
                    |
                    |int main(void) {
                    |    stdio_init_all();
                    |#ifdef PICO_DEFAULT_LED_PIN
                    |    gpio_init(PICO_DEFAULT_LED_PIN);
                    |    gpio_set_dir(PICO_DEFAULT_LED_PIN, GPIO_OUT);
                    |#endif
                    |    while (true) {
                    |#ifdef PICO_DEFAULT_LED_PIN
                    |        gpio_put(PICO_DEFAULT_LED_PIN, 1);
                    |        sleep_ms(250);
                    |        gpio_put(PICO_DEFAULT_LED_PIN, 0);
                    |#endif
                    |        printf("Pico heartbeat\n");
                    |        sleep_ms(750);
                    |    }
                    |    return 0;
                    |}
                    """.trimMargin()
                )
                "main.c"
            }
        }

        val entity = ProjectEntity(
            id = id,
            name = sanitized,
            rootPath = projectRoot.absolutePath,
            platformFamily = family.name,
            buildSystem = buildSystem.name,
            targetBoardId = boardId,
            activeFileRelativePath = activeFile,
        )
        projectDao.upsert(entity)
        entity
    }

    suspend fun getProject(id: String): ProjectEntity? = projectDao.getById(id)

    suspend fun renameProject(project: ProjectEntity, newName: String): ProjectEntity =
        withContext(Dispatchers.IO) {
            val clean = newName.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_").ifEmpty { project.name }
            val updated = project.copy(name = clean, updatedAt = System.currentTimeMillis())
            projectDao.upsert(updated)
            updated
        }

    suspend fun duplicateProject(project: ProjectEntity): ProjectEntity =
        withContext(Dispatchers.IO) {
            val newName = "${project.name}_copy"
            val newId = "${newName}_${UUID.randomUUID().toString().take(6)}"
            val srcDir = File(project.rootPath)
            val dstDir = File(storage.projectsDir, newId)
            if (srcDir.exists()) {
                srcDir.copyRecursively(dstDir, overwrite = true)
            } else {
                dstDir.mkdirs()
            }
            val copy = project.copy(
                id = newId,
                name = newName,
                rootPath = dstDir.absolutePath,
                createdAt = System.currentTimeMillis(),
                updatedAt = System.currentTimeMillis(),
            )
            projectDao.upsert(copy)
            copy
        }

    suspend fun deleteProject(project: ProjectEntity) = withContext(Dispatchers.IO) {
        File(project.rootPath).deleteRecursively()
        projectDao.deleteById(project.id)
    }

    suspend fun updateTargetBoard(project: ProjectEntity, boardId: String, family: PlatformFamily): ProjectEntity =
        withContext(Dispatchers.IO) {
            val updated = project.copy(
                targetBoardId = boardId,
                platformFamily = family.name,
                updatedAt = System.currentTimeMillis(),
            )
            projectDao.upsert(updated)
            updated
        }

    suspend fun updateCustomBuildFlags(project: ProjectEntity, flags: String): ProjectEntity =
        withContext(Dispatchers.IO) {
            val updated = project.copy(
                customBuildFlags = flags,
                updatedAt = System.currentTimeMillis(),
            )
            projectDao.upsert(updated)
            updated
        }

    suspend fun listProjectFiles(project: ProjectEntity): List<ProjectFileItem> =
        withContext(Dispatchers.IO) {
            val root = File(project.rootPath)
            if (!root.exists()) return@withContext emptyList()
            val base = root.canonicalPath
            root.walkTopDown()
                .filter { it != root && !it.name.startsWith(".") }
                .map { f ->
                    val rel = f.canonicalPath.removePrefix(base).trimStart(File.separatorChar)
                    ProjectFileItem(
                        relativePath = rel,
                        name = f.name,
                        isDirectory = f.isDirectory,
                        sizeBytes = if (f.isFile) f.length() else 0L,
                        lastModified = f.lastModified(),
                    )
                }
                .sortedWith(compareBy<ProjectFileItem> { !it.isDirectory }.thenBy { it.relativePath.lowercase() })
                .toList()
        }

    suspend fun readFile(project: ProjectEntity, relativePath: String): String =
        withContext(Dispatchers.IO) {
            val file = resolveSafeFile(project, relativePath)
            if (file.exists() && file.isFile) file.readText() else ""
        }

    suspend fun writeFile(project: ProjectEntity, relativePath: String, content: String) =
        withContext(Dispatchers.IO) {
            val file = resolveSafeFile(project, relativePath)
            file.parentFile?.mkdirs()
            file.writeText(content)
            projectDao.upsert(
                project.copy(
                    activeFileRelativePath = relativePath,
                    updatedAt = System.currentTimeMillis(),
                )
            )
        }

    suspend fun createFileOrFolder(
        project: ProjectEntity,
        relativePath: String,
        isDirectory: Boolean,
        initialContent: String = "",
    ): ProjectFileItem = withContext(Dispatchers.IO) {
        val target = resolveSafeFile(project, relativePath)
        if (isDirectory) {
            target.mkdirs()
        } else {
            target.parentFile?.mkdirs()
            if (!target.exists()) {
                target.writeText(initialContent)
            }
        }
        ProjectFileItem(
            relativePath = relativePath.trimStart('/'),
            name = target.name,
            isDirectory = isDirectory,
            sizeBytes = if (isDirectory) 0L else target.length(),
            lastModified = target.lastModified(),
        )
    }

    suspend fun deleteFile(project: ProjectEntity, relativePath: String): Boolean =
        withContext(Dispatchers.IO) {
            val target = resolveSafeFile(project, relativePath)
            if (target.exists()) target.deleteRecursively() else false
        }

    suspend fun exportProjectZip(project: ProjectEntity, outputStream: OutputStream) {
        storage.zipDirectoryToStream(File(project.rootPath), outputStream)
    }

    suspend fun importProjectZip(name: String, inputStream: InputStream): ProjectEntity =
        withContext(Dispatchers.IO) {
            val clean = name.trim().replace(Regex("[^A-Za-z0-9_\\-]"), "_").ifEmpty { "Imported" }
            val id = "${clean}_${UUID.randomUUID().toString().take(6)}"
            val destDir = File(storage.projectsDir, id)
            storage.unzipStreamToDirectory(inputStream, destDir)

            val allFiles = destDir.walkTopDown().filter { it.isFile }.toList()
            val hasPicoCmake = allFiles.any { it.name == "CMakeLists.txt" && it.readText().contains("pico_sdk_init") }
            val hasEspIdfCmake = allFiles.any { it.name == "CMakeLists.txt" && it.readText().contains("idf_component_register") }
            val firstSource = allFiles.firstOrNull {
                it.extension.lowercase() in setOf("ino", "cpp", "c", "h")
            }
            val relMain = firstSource?.canonicalPath
                ?.removePrefix(destDir.canonicalPath)
                ?.trimStart(File.separatorChar)
                ?: allFiles.firstOrNull()?.name ?: "main.ino"

            val (family, buildSystem, boardId) = when {
                hasPicoCmake -> Triple(PlatformFamily.RP_PICO, ProjectBuildSystem.PICO_SDK_CMAKE, "rp2040:rp2040:rpipico")
                hasEspIdfCmake -> Triple(PlatformFamily.ESP32, ProjectBuildSystem.ESP_IDF_CMAKE, "esp32:esp32:esp32")
                else -> Triple(PlatformFamily.ARDUINO_AVR, ProjectBuildSystem.ARDUINO_SKETCH, "arduino:avr:uno")
            }

            val entity = ProjectEntity(
                id = id,
                name = clean,
                rootPath = destDir.absolutePath,
                platformFamily = family.name,
                buildSystem = buildSystem.name,
                targetBoardId = boardId,
                activeFileRelativePath = relMain,
            )
            projectDao.upsert(entity)
            entity
        }

    private fun resolveSafeFile(project: ProjectEntity, relativePath: String): File {
        val root = File(project.rootPath)
        val candidate = File(root, relativePath.trimStart('/'))
        val rootCanon = root.canonicalPath
        val candCanon = candidate.canonicalPath
        if (candCanon != rootCanon && !candCanon.startsWith(rootCanon + File.separator)) {
            throw SecurityException("Path escapes project directory: $relativePath")
        }
        return candidate
    }
}
