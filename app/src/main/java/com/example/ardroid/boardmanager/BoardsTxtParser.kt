package com.example.ardroid.boardmanager

import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.PlatformFamily

object BoardsTxtParser {

    fun parseKeyValueFile(content: String): Map<String, String> {
        val result = linkedMapOf<String, String>()
        content.lineSequence().forEach { raw ->
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("#")) return@forEach
            val eq = line.indexOf('=')
            if (eq > 0) {
                val key = line.substring(0, eq).trim()
                val value = line.substring(eq + 1).trim()
                result[key] = value
            }
        }
        return result
    }

    fun parseBoardsFromTxt(
        boardsTxtContent: String,
        packageId: String,
        family: PlatformFamily,
        architecture: String,
        isDefinitionInstalled: Boolean,
    ): List<BoardSpec> {
        val kv = parseKeyValueFile(boardsTxtContent)
        val boardKeys = kv.keys
            .filter { it.endsWith(".name") && !it.contains(".menu.") }
            .map { it.removeSuffix(".name") }
            .distinct()

        return boardKeys.mapNotNull { key ->
            val name = kv["$key.name"] ?: return@mapNotNull null
            val mcu = kv["$key.build.mcu"] ?: inferMcu(key, family)
            val fCpuRaw = kv["$key.build.f_cpu"]?.removeSuffix("L")?.removeSuffix("UL") ?: "16000000"
            val freqMhz = ((fCpuRaw.toLongOrNull() ?: 16_000_000L) / 1_000_000L).toInt().coerceAtLeast(1)
            val maxFlash = (kv["$key.upload.maximum_size"]?.toLongOrNull() ?: 32256L) / 1024L
            val maxRam = (kv["$key.upload.maximum_data_size"]?.toLongOrNull() ?: 2048L) / 1024L
            val protocol = kv["$key.upload.protocol"] ?: defaultProtocol(family)
            val speed = kv["$key.upload.speed"]?.toIntOrNull() ?: defaultBaud(family)
            val buildBoard = kv["$key.build.board"] ?: key.uppercase()
            val buildCore = kv["$key.build.core"] ?: "arduino"
            val buildVariant = kv["$key.build.variant"] ?: key

            val vids = kv.entries
                .filter { (k, _) -> k.startsWith("$key.vid.") || k.startsWith("$key.upload_port.vid.") }
                .mapNotNull { (_, v) -> parseHexOrInt(v) }
                .distinct()

            val inferredFamily = when {
                mcu.contains("rp2350", ignoreCase = true) || key.contains("pico2", ignoreCase = true) -> PlatformFamily.RP_PICO2
                mcu.contains("rp2040", ignoreCase = true) || architecture.equals("rp2040", ignoreCase = true) -> PlatformFamily.RP_PICO
                architecture.equals("esp32", ignoreCase = true) -> PlatformFamily.ESP32
                else -> family
            }

            BoardSpec(
                id = "$packageId:$key",
                name = name,
                family = inferredFamily,
                packageId = packageId,
                architecture = architecture,
                mcu = mcu,
                cpuFreqMhz = freqMhz,
                cores = inferCores(mcu),
                flashKb = maxFlash.toInt().coerceAtLeast(1),
                ramKb = maxRam.toInt().coerceAtLeast(1),
                psramKb = inferPsramKb(key, name),
                usbSupport = inferUsbSupport(mcu, key, protocol),
                uploadProtocol = protocol,
                uploadSpeed = speed,
                buildBoard = buildBoard,
                buildCore = buildCore,
                buildVariant = buildVariant,
                supportedUploadMethods = inferUploadMethods(inferredFamily, protocol, mcu),
                vendorIds = vids,
                uf2FamilyId = inferUf2Family(inferredFamily, mcu),
                isDefinitionInstalled = isDefinitionInstalled,
            )
        }
    }

    private fun parseHexOrInt(raw: String): Int? {
        val s = raw.trim()
        return if (s.startsWith("0x", ignoreCase = true)) {
            s.substring(2).toIntOrNull(16)
        } else {
            s.toIntOrNull()
        }
    }

    private fun inferMcu(key: String, family: PlatformFamily): String = when {
        key.contains("esp32s3", true) -> "esp32s3"
        key.contains("esp32s2", true) -> "esp32s2"
        key.contains("esp32c3", true) -> "esp32c3"
        key.contains("esp32c6", true) -> "esp32c6"
        key.contains("pico2", true) -> "rp2350"
        family == PlatformFamily.RP_PICO -> "rp2040"
        family == PlatformFamily.RP_PICO2 -> "rp2350"
        family == PlatformFamily.ESP32 -> "esp32"
        else -> "atmega328p"
    }

    private fun inferCores(mcu: String): Int = when {
        mcu.contains("esp32s3", true) -> 2
        mcu.equals("esp32", true) -> 2
        mcu.contains("rp2040", true) -> 2
        mcu.contains("rp2350", true) -> 2
        else -> 1
    }

    private fun inferPsramKb(key: String, name: String): Int = when {
        name.contains("WROVER", true) -> 4096
        key.contains("cam", true) || name.contains("CAM", true) -> 8192
        else -> 0
    }

    private fun inferUsbSupport(mcu: String, key: String, protocol: String): String = when {
        mcu.contains("atmega32u4", true) || protocol == "avr109" -> "Native USB CDC (ATmega32U4)"
        mcu.contains("esp32s2", true) -> "USB-OTG Native"
        mcu.contains("esp32s3", true) -> "USB-OTG + USB Serial/JTAG"
        mcu.contains("esp32c3", true) || mcu.contains("esp32c6", true) -> "USB Serial/JTAG"
        mcu.contains("rp2040", true) || mcu.contains("rp2350", true) -> "Native USB 1.1 + UF2 BOOTSEL"
        key.contains("uno", true) || key.contains("mega", true) -> "USB-UART Bridge (ATmega16U2/CH340)"
        else -> "External USB-UART (CP210x / CH340 / FTDI)"
    }

    private fun inferUploadMethods(family: PlatformFamily, protocol: String, mcu: String): List<String> = when (family) {
        PlatformFamily.ARDUINO_AVR -> when (protocol) {
            "wiring" -> listOf("STK500v2 Serial (wiring)")
            "avr109" -> listOf("AVR109 Native USB CDC (1200bps touch)")
            else -> listOf("STK500v1 Serial (Optiboot / arduino)")
        }
        PlatformFamily.ESP32 -> buildList {
            add("ESP32 ROM Serial Bootloader (esptool SLIP)")
            if (mcu.contains("s2", true) || mcu.contains("s3", true) || mcu.contains("c3", true) || mcu.contains("c6", true)) {
                add("Native USB CDC / JTAG")
            }
            if (mcu.contains("s2", true) || mcu.contains("s3", true)) {
                add("UF2 / DFU (when TinyUF2/DFU enabled)")
            }
        }
        PlatformFamily.RP_PICO, PlatformFamily.RP_PICO2 -> listOf(
            "UF2 Mass Storage (RPI-RP2 / RP2350 BOOTSEL)",
            "1200bps CDC Reboot + UF2",
        )
    }

    private fun inferUf2Family(family: PlatformFamily, mcu: String): Long = when {
        family == PlatformFamily.RP_PICO -> 0xe48bff56L
        family == PlatformFamily.RP_PICO2 -> 0xe48bff59L
        mcu.contains("esp32s2", true) -> 0xbfdd4eeeL
        mcu.contains("esp32s3", true) -> 0xc47e5767L
        else -> 0L
    }

    private fun defaultProtocol(family: PlatformFamily): String = when (family) {
        PlatformFamily.ARDUINO_AVR -> "arduino"
        PlatformFamily.ESP32 -> "esptool"
        PlatformFamily.RP_PICO, PlatformFamily.RP_PICO2 -> "uf2conv"
    }

    private fun defaultBaud(family: PlatformFamily): Int = when (family) {
        PlatformFamily.ARDUINO_AVR -> 115200
        PlatformFamily.ESP32 -> 460800
        PlatformFamily.RP_PICO, PlatformFamily.RP_PICO2 -> 115200
    }
}
