package com.example.ardroid.compiler

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.security.MessageDigest

/**
 * Pure Kotlin / Android-native implementation of Espressif's `gen_esp32part.py` utility.
 * Converts an ESP-IDF / Arduino-ESP32 partition table CSV into the exact 3072-byte
 * binary partition table image (32-byte `0xAA50` entries + `0xEBEB` MD5 record + 0xFF padding).
 */
object Esp32PartitionBuilder {

    private const val PARTITION_MAGIC_0: Byte = 0xAA.toByte()
    private const val PARTITION_MAGIC_1: Byte = 0x50.toByte()
    private const val MAX_PARTITION_LENGTH = 0xC00 // 3072 bytes
    private const val PARTITION_TABLE_SIZE = 0x1000
    private const val DEFAULT_PARTITION_TABLE_OFFSET = 0x8000L

    private const val TYPE_APP = 0x00
    private const val TYPE_DATA = 0x01
    private const val TYPE_BOOTLOADER = 0x02
    private const val TYPE_PARTITION_TABLE = 0x03

    private val TYPE_MAP = mapOf(
        "app" to TYPE_APP,
        "data" to TYPE_DATA,
        "bootloader" to TYPE_BOOTLOADER,
        "partition_table" to TYPE_PARTITION_TABLE,
    )

    private val SUBTYPE_MAP: Map<Int, Map<String, Int>> = buildMap {
        put(
            TYPE_BOOTLOADER,
            mapOf("primary" to 0x00, "ota" to 0x01, "recovery" to 0x02),
        )
        put(
            TYPE_PARTITION_TABLE,
            mapOf("primary" to 0x00, "ota" to 0x01),
        )
        put(
            TYPE_APP,
            buildMap {
                put("factory", 0x00)
                put("test", 0x20)
                for (i in 0 until 16) put("ota_$i", 0x10 + i)
                for (i in 0 until 2) put("tee_$i", 0x30 + i)
            },
        )
        put(
            TYPE_DATA,
            mapOf(
                "ota" to 0x00,
                "phy" to 0x01,
                "nvs" to 0x02,
                "coredump" to 0x03,
                "nvs_keys" to 0x04,
                "efuse" to 0x05,
                "undefined" to 0x06,
                "esphttpd" to 0x80,
                "fat" to 0x81,
                "spiffs" to 0x82,
                "littlefs" to 0x83,
                "tee_ota" to 0x90,
            ),
        )
    }

    data class PartitionEntry(
        val name: String,
        val type: Int,
        val subtype: Int,
        val offset: Long,
        val size: Long,
        val flags: Int,
    )

    fun parseCsv(
        csvContent: String,
        partitionTableOffset: Long = DEFAULT_PARTITION_TABLE_OFFSET,
    ): List<PartitionEntry> {
        val rawEntries = mutableListOf<PartitionEntry?>()
        val parsed = mutableListOf<PartitionEntry>()

        var lastEnd = partitionTableOffset + PARTITION_TABLE_SIZE
        csvContent.lineSequence().forEachIndexed { idx, rawLine ->
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty() || trimmed.startsWith("#")) return@forEachIndexed
            val fields = trimmed.split(',').map { it.trim() }
            require(fields.size >= 5) { "Line ${idx + 1}: expected at least 5 CSV fields" }

            val name = fields[0].take(15)
            val type = parseType(fields[1])
            val subtype = parseSubtype(type, fields[2])
            var offset: Long? = if (fields[3].isBlank()) null else parseSizeOrOffset(fields[3])
            var size = parseSizeOrOffset(fields[4])
            val flagsRaw = fields.getOrNull(5).orEmpty()
            var flags = 0
            if (flagsRaw.isNotEmpty()) {
                for (flag in flagsRaw.split(':')) {
                    when (flag.trim().lowercase()) {
                        "" -> Unit
                        "encrypted" -> flags = flags or 0x1
                        "readonly" -> flags = flags or 0x2
                    }
                }
            }

            val isPrimarySpecial = (type == TYPE_BOOTLOADER && subtype == 0x00) ||
                (type == TYPE_PARTITION_TABLE && subtype == 0x00)

            if (!isPrimarySpecial) {
                if (offset == null) {
                    val align = if (type == TYPE_APP) 0x10000L else 0x1000L
                    if (lastEnd % align != 0L) {
                        lastEnd += align - (lastEnd % align)
                    }
                    offset = lastEnd
                }
                if (size < 0) {
                    size = -size - offset
                }
                lastEnd = offset + size
            }

            val entry = PartitionEntry(
                name = name,
                type = type,
                subtype = subtype,
                offset = offset ?: 0L,
                size = size,
                flags = flags,
            )
            parsed.add(entry)
            rawEntries.add(entry)
        }
        return parsed
    }

    fun buildBinaryFromCsv(
        csvContent: String,
        partitionTableOffset: Long = DEFAULT_PARTITION_TABLE_OFFSET,
        includeMd5: Boolean = true,
    ): ByteArray {
        val entries = parseCsv(csvContent, partitionTableOffset)
        val rawRecords = ByteArrayOutputStream()
        val buf = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN)

        for (entry in entries) {
            buf.clear()
            buf.put(PARTITION_MAGIC_0)
            buf.put(PARTITION_MAGIC_1)
            buf.put(entry.type.toByte())
            buf.put(entry.subtype.toByte())
            buf.putInt(entry.offset.toInt())
            buf.putInt(entry.size.toInt())
            val nameBytes = ByteArray(16)
            val encoded = entry.name.toByteArray(StandardCharsets.UTF_8)
            System.arraycopy(encoded, 0, nameBytes, 0, minOf(encoded.size, 15))
            buf.put(nameBytes)
            buf.putInt(entry.flags)
            rawRecords.write(buf.array())
        }

        val dataBeforeMd5 = rawRecords.toByteArray()
        val finalOut = ByteArrayOutputStream()
        finalOut.write(dataBeforeMd5)

        if (includeMd5) {
            finalOut.write(0xEB)
            finalOut.write(0xEB)
            repeat(14) { finalOut.write(0xFF) }
            val md5 = MessageDigest.getInstance("MD5").digest(dataBeforeMd5)
            finalOut.write(md5)
        }

        val currentLen = finalOut.size()
        require(currentLen < MAX_PARTITION_LENGTH) {
            "Binary partition table length ($currentLen) exceeds max ($MAX_PARTITION_LENGTH)"
        }
        repeat(MAX_PARTITION_LENGTH - currentLen) {
            finalOut.write(0xFF)
        }
        return finalOut.toByteArray()
    }

    private fun parseType(raw: String): Int {
        val lower = raw.lowercase()
        return TYPE_MAP[lower] ?: parseIntOrHex(lower)
    }

    private fun parseSubtype(type: Int, raw: String): Int {
        val lower = raw.lowercase()
        return SUBTYPE_MAP[type]?.get(lower) ?: parseIntOrHex(lower)
    }

    private fun parseSizeOrOffset(raw: String): Long {
        val s = raw.trim().lowercase()
        return when {
            s.endsWith("k") -> parseSizeOrOffset(s.dropLast(1)) * 1024L
            s.endsWith("m") -> parseSizeOrOffset(s.dropLast(1)) * 1024L * 1024L
            s.startsWith("-0x") -> -s.substring(3).toLong(16)
            s.startsWith("0x") -> s.substring(2).toLong(16)
            else -> s.toLong()
        }
    }

    private fun parseIntOrHex(raw: String): Int =
        if (raw.startsWith("0x")) raw.substring(2).toInt(16) else raw.toInt()
}
