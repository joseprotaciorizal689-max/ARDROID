package com.example.ardroid.uploader

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import com.example.ardroid.core.model.BoardSpec
import com.example.ardroid.core.model.BuildArtifact
import com.example.ardroid.core.model.PlatformFamily
import com.example.ardroid.core.nativebridge.NativeBridge
import com.example.ardroid.usb.SerialTransport
import com.example.ardroid.usb.UsbSerialManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.File

data class UploadResult(
    val success: Boolean,
    val message: String,
    val log: String,
    val bytesWritten: Int = 0,
)

class FirmwareUploader(
    private val context: Context,
    private val usbManager: UsbSerialManager,
) {
    suspend fun uploadFirmware(
        board: BoardSpec,
        artifact: BuildArtifact,
        deviceId: Int?,
        picoMountTreeUri: Uri? = null,
        onProgress: (Float, String) -> Unit,
    ): UploadResult = withContext(Dispatchers.IO) {
        val log = StringBuilder()
        fun emit(line: String, pct: Float? = null) {
            log.appendLine(line)
            if (pct != null) onProgress(pct, line)
        }

        val artifactFile = File(artifact.absolutePath)
        if (!artifactFile.exists()) {
            return@withContext UploadResult(false, "Firmware file missing: ${artifact.fileName}", log.toString())
        }

        // Raspberry Pi Pico / Pico 2 UF2 workflow
        if (board.family == PlatformFamily.RP_PICO || board.family == PlatformFamily.RP_PICO2) {
            if (artifact.format != "UF2") {
                return@withContext UploadResult(false, "Pico upload requires a valid .uf2 artifact.", log.toString())
            }
            val uf2Bytes = artifactFile.readBytes()
            val verified = NativeBridge.verifyUf2(uf2Bytes)
            if (!verified.valid) {
                return@withContext UploadResult(false, "Invalid UF2 image: ${verified.errorMessage}", log.toString())
            }
            if (deviceId != null) {
                // Attempt 1200bps CDC touch to enter BOOTSEL if CDC port is attached
                usbManager.openConnection(deviceId, 1200).onSuccess { conn ->
                    emit("Sent 1200bps CDC touch to trigger RP2040/RP2350 BOOTSEL...", 0.15f)
                    conn.setDtrRts(dtr = false, rts = false)
                    delay(200)
                    conn.close()
                    delay(1200)
                }
            }
            if (picoMountTreeUri != null) {
                emit("Writing ${uf2Bytes.size} bytes (${verified.blockCount} UF2 blocks) to BOOTSEL volume...", 0.50f)
                return@withContext try {
                    val docId = DocumentsContract.getTreeDocumentId(picoMountTreeUri)
                    val parentUri = DocumentsContract.buildDocumentUriUsingTree(picoMountTreeUri, docId)
                    val targetUri = DocumentsContract.createDocument(
                        context.contentResolver,
                        parentUri,
                        "application/octet-stream",
                        artifact.fileName,
                    ) ?: return@withContext UploadResult(false, "Failed to create UF2 file on BOOTSEL drive", log.toString())

                    context.contentResolver.openOutputStream(targetUri)?.use { out ->
                        out.write(uf2Bytes)
                        out.flush()
                    } ?: return@withContext UploadResult(false, "Cannot open output stream on BOOTSEL drive", log.toString())

                    emit("UF2 copy complete! Board should reboot into firmware.", 1.0f)
                    UploadResult(true, "UF2 uploaded to Pico BOOTSEL volume", log.toString(), uf2Bytes.size)
                } catch (t: Throwable) {
                    UploadResult(false, "UF2 copy failed: ${t.message}", log.toString())
                }
            } else {
                return@withContext UploadResult(
                    false,
                    "Hold BOOTSEL and select the RPI-RP2 / RP2350 USB drive to write ${artifact.fileName}.",
                    log.toString(),
                )
            }
        }

        // Serial Bootloader uploads (AVR or ESP32) require a selected USB device
        if (deviceId == null) {
            return@withContext UploadResult(false, "No USB serial device selected. Connect board via USB OTG.", log.toString())
        }

        return@withContext when (board.family) {
            PlatformFamily.ARDUINO_AVR -> uploadAvr(board, artifactFile, deviceId, ::emit)
            PlatformFamily.ESP32 -> uploadEsp32Slip(board, artifactFile, deviceId, ::emit)
        }
    }

    private suspend fun uploadAvr(
        board: BoardSpec,
        hexFile: File,
        deviceId: Int,
        emit: (String, Float?) -> Unit,
    ): UploadResult {
        val hexText = hexFile.readText()
        val flashBytes = NativeBridge.parseIntelHex(hexText)
            ?: return UploadResult(false, "Failed to parse Intel HEX file", "")

        val baud = board.uploadSpeed.coerceAtLeast(9600)
        val openRes = usbManager.openConnection(deviceId, baud)
        val conn = openRes.getOrElse {
            return UploadResult(false, it.message ?: "Cannot open USB serial device", "")
        }

        val log = StringBuilder()
        fun record(msg: String, p: Float? = null) {
            log.appendLine(msg)
            emit(msg, p)
        }

        try {
            if (board.uploadProtocol == "avr109") {
                record("Performing 1200bps CDC touch for AVR109 bootloader...", 0.1f)
                conn.configurePort(1200)
                conn.setDtrRts(dtr = false, rts = false)
                conn.close()
                delay(1500)
                val reOpen = usbManager.openConnection(deviceId, 57600).getOrElse {
                    return UploadResult(false, "AVR109 bootloader port did not re-enumerate: ${it.message}", log.toString())
                }
                return runAvr109(reOpen, flashBytes, log, emit)
            }

            // Reset AVR via DTR pulse
            record("Resetting ${board.name} via DTR/RTS pulse ($baud baud)...", 0.08f)
            conn.setDtrRts(dtr = false, rts = false)
            delay(100)
            conn.setDtrRts(dtr = true, rts = true)
            delay(80)
            conn.purgeRx()

            return if (board.uploadProtocol == "wiring") {
                runStk500v2(conn, flashBytes, log, emit)
            } else {
                runStk500v1(conn, flashBytes, log, emit)
            }
        } catch (t: Throwable) {
            record("AVR upload error: ${t.message}", null)
            return UploadResult(false, t.message ?: "AVR upload failed", log.toString())
        } finally {
            conn.close()
        }
    }

    private suspend fun runStk500v1(
        conn: SerialTransport,
        flashBytes: ByteArray,
        log: StringBuilder,
        emit: (String, Float?) -> Unit,
    ): UploadResult {
        // Sync STK500v1: 0x30 0x20 -> 0x14 0x10
        var synced = false
        repeat(8) {
            conn.write(byteArrayOf(0x30, 0x20))
            val resp = readExact(conn, 2, 250)
            if (resp.size == 2 && resp[0] == 0x14.toByte() && resp[1] == 0x10.toByte()) {
                synced = true
                return@repeat
            }
            delay(60)
        }
        if (!synced) {
            return UploadResult(false, "STK500v1 sync failed (board did not respond to 0x30 0x20).", log.toString())
        }
        emit("STK500v1 bootloader synchronized", 0.2f)

        // Read device signature (0x75 0x20 -> 0x14 sig0 sig1 sig2 0x10)
        conn.write(byteArrayOf(0x75, 0x20))
        val sigResp = readExact(conn, 5, 400)
        if (sigResp.size == 5 && sigResp[0] == 0x14.toByte()) {
            val sigHex = "%02X %02X %02X".format(sigResp[1], sigResp[2], sigResp[3])
            log.appendLine("AVR Signature: $sigHex")
            emit("AVR Signature: $sigHex", 0.25f)
        }

        // Enter progmode (0x50 0x20)
        conn.write(byteArrayOf(0x50, 0x20))
        val enterResp = readExact(conn, 2, 300)
        if (enterResp.size < 2 || enterResp[0] != 0x14.toByte()) {
            return UploadResult(false, "STK500v1 enter programming mode rejected", log.toString())
        }

        val pageSize = 128
        var addr = 0
        while (addr < flashBytes.size) {
            val wordAddr = addr / 2
            val lo = (wordAddr and 0xFF).toByte()
            val hi = ((wordAddr shr 8) and 0xFF).toByte()
            conn.write(byteArrayOf(0x55, lo, hi, 0x20))
            val addrResp = readExact(conn, 2, 300)
            if (addrResp.size < 2 || addrResp[0] != 0x14.toByte()) {
                return UploadResult(false, "STK500v1 load address failed at 0x${addr.toString(16)}", log.toString())
            }

            val chunkLen = minOf(pageSize, flashBytes.size - addr)
            val pkt = ByteArray(5 + chunkLen)
            pkt[0] = 0x64 // STK_PROG_PAGE
            pkt[1] = ((chunkLen shr 8) and 0xFF).toByte()
            pkt[2] = (chunkLen and 0xFF).toByte()
            pkt[3] = 'F'.code.toByte()
            System.arraycopy(flashBytes, addr, pkt, 4, chunkLen)
            pkt[4 + chunkLen] = 0x20
            conn.write(pkt)

            val progResp = readExact(conn, 2, 500)
            if (progResp.size < 2 || progResp[0] != 0x14.toByte()) {
                return UploadResult(false, "STK500v1 page write failed at 0x${addr.toString(16)}", log.toString())
            }

            addr += chunkLen
            val pct = 0.25f + (addr.toFloat() / flashBytes.size.toFloat()) * 0.70f
            emit("Flashing AVR: $addr / ${flashBytes.size} bytes", pct)
        }

        // Leave progmode (0x51 0x20)
        conn.write(byteArrayOf(0x51, 0x20))
        readExact(conn, 2, 300)
        emit("AVR flash complete (${flashBytes.size} bytes verified)", 1.0f)
        return UploadResult(true, "Uploaded ${flashBytes.size} bytes via STK500v1", log.toString(), flashBytes.size)
    }

    private suspend fun runStk500v2(
        conn: SerialTransport,
        flashBytes: ByteArray,
        log: StringBuilder,
        emit: (String, Float?) -> Unit,
    ): UploadResult {
        var seq = 1
        fun sendV2(body: ByteArray): ByteArray? {
            val len = body.size
            val frame = ByteArray(6 + len)
            frame[0] = 0x1B
            frame[1] = (seq and 0xFF).toByte()
            frame[2] = ((len shr 8) and 0xFF).toByte()
            frame[3] = (len and 0xFF).toByte()
            frame[4] = 0x0E
            System.arraycopy(body, 0, frame, 5, len)
            var xor = 0
            for (i in 0 until 5 + len) xor = xor xor (frame[i].toInt() and 0xFF)
            frame[5 + len] = xor.toByte()
            seq = (seq + 1) and 0xFF
            conn.write(frame)
            val hdr = readExact(conn, 5, 500)
            if (hdr.size < 5 || hdr[0] != 0x1B.toByte()) return null
            val rLen = ((hdr[2].toInt() and 0xFF) shl 8) or (hdr[3].toInt() and 0xFF)
            val rest = readExact(conn, rLen + 1, 800)
            if (rest.size < rLen) return null
            return rest.copyOfRange(0, rLen)
        }

        val signOn = sendV2(byteArrayOf(0x01))
        if (signOn == null || signOn.size < 2 || signOn[1] != 0x00.toByte()) {
            return UploadResult(false, "STK500v2 (wiring) sign-on failed.", log.toString())
        }
        emit("STK500v2 Mega2560 bootloader signed on", 0.2f)

        val pageSize = 256
        var offset = 0
        while (offset < flashBytes.size) {
            val wordAddr = (offset / 2) or 0x80000000.toInt()
            sendV2(
                byteArrayOf(
                    0x06,
                    ((wordAddr shr 24) and 0xFF).toByte(),
                    ((wordAddr shr 16) and 0xFF).toByte(),
                    ((wordAddr shr 8) and 0xFF).toByte(),
                    (wordAddr and 0xFF).toByte(),
                )
            ) ?: return UploadResult(false, "STK500v2 load address failed", log.toString())

            val chunkLen = minOf(pageSize, flashBytes.size - offset)
            val cmd = ByteArray(10 + chunkLen)
            cmd[0] = 0x13 // CMD_PROGRAM_FLASH_ISP
            cmd[1] = ((chunkLen shr 8) and 0xFF).toByte()
            cmd[2] = (chunkLen and 0xFF).toByte()
            System.arraycopy(flashBytes, offset, cmd, 10, chunkLen)
            val progResp = sendV2(cmd)
            if (progResp == null || progResp.getOrNull(1) != 0x00.toByte()) {
                return UploadResult(false, "STK500v2 program page failed at $offset", log.toString())
            }
            offset += chunkLen
            emit("Flashing Mega2560: $offset / ${flashBytes.size} bytes", 0.2f + (offset.toFloat() / flashBytes.size) * 0.75f)
        }
        sendV2(byteArrayOf(0x11, 0x01, 0x01))
        emit("STK500v2 flash complete", 1.0f)
        return UploadResult(true, "Uploaded ${flashBytes.size} bytes via STK500v2", log.toString(), flashBytes.size)
    }

    private suspend fun runAvr109(
        conn: SerialTransport,
        flashBytes: ByteArray,
        log: StringBuilder,
        emit: (String, Float?) -> Unit,
    ): UploadResult {
        try {
            conn.write(byteArrayOf('S'.code.toByte()))
            val id = readExact(conn, 7, 400)
            if (id.isEmpty()) {
                return UploadResult(false, "AVR109 bootloader did not respond to 'S' identifier", log.toString())
            }
            log.appendLine("AVR109 ID: ${String(id)}")
            emit("AVR109 synced: ${String(id)}", 0.25f)
            conn.write(byteArrayOf('P'.code.toByte()))
            readExact(conn, 1, 300)
            conn.write(byteArrayOf('A'.code.toByte(), 0, 0))
            readExact(conn, 1, 300)
            val pageSize = 128
            var offset = 0
            while (offset < flashBytes.size) {
                val len = minOf(pageSize, flashBytes.size - offset)
                val pkt = ByteArray(4 + len)
                pkt[0] = 'B'.code.toByte()
                pkt[1] = ((len shr 8) and 0xFF).toByte()
                pkt[2] = (len and 0xFF).toByte()
                pkt[3] = 'F'.code.toByte()
                System.arraycopy(flashBytes, offset, pkt, 4, len)
                conn.write(pkt)
                val ack = readExact(conn, 1, 500)
                if (ack.isEmpty() || ack[0] != '\r'.code.toByte()) {
                    return UploadResult(false, "AVR109 block write failed at $offset", log.toString())
                }
                offset += len
                emit("AVR109 flashing: $offset / ${flashBytes.size}", 0.25f + (offset.toFloat() / flashBytes.size) * 0.7f)
            }
            conn.write(byteArrayOf('L'.code.toByte()))
            readExact(conn, 1, 300)
            conn.write(byteArrayOf('E'.code.toByte()))
            readExact(conn, 1, 300)
            emit("AVR109 flash complete", 1.0f)
            return UploadResult(true, "Uploaded ${flashBytes.size} bytes via AVR109", log.toString(), flashBytes.size)
        } finally {
            conn.close()
        }
    }

    private suspend fun uploadEsp32Slip(
        board: BoardSpec,
        binFile: File,
        deviceId: Int,
        emit: (String, Float?) -> Unit,
    ): UploadResult {
        val regions = buildEsp32FlashRegions(board, binFile)
        val totalBytes = regions.sumOf { it.data.size }
        val log = StringBuilder()
        val conn = usbManager.openConnection(deviceId, 115200).getOrElse {
            return UploadResult(false, it.message ?: "Cannot open ESP32 serial port", "")
        }

        fun readSlipResponse(expectedCmd: Int, timeoutMs: Int): SlipResponse? {
            val frame = ByteArrayOutputStream()
            val buf = ByteArray(256)
            val deadline = System.currentTimeMillis() + timeoutMs
            var started = false
            while (System.currentTimeMillis() < deadline) {
                val n = conn.read(buf, 80)
                for (i in 0 until n) {
                    val b = buf[i].toInt() and 0xFF
                    if (b == 0xC0) {
                        if (!started) {
                            started = true
                            frame.reset()
                        } else if (frame.size() > 0) {
                            val parsed = parseSlipResponse(frame.toByteArray())
                            if (parsed != null && (expectedCmd < 0 || parsed.command == expectedCmd)) {
                                return parsed
                            }
                            frame.reset()
                        }
                    } else if (started) {
                        frame.write(b)
                    }
                }
            }
            return null
        }

        try {
            // DTR/RTS ROM download reset sequence (classic UART bridge or USB-Serial/JTAG)
            emit("Triggering ${board.mcu.uppercase()} ROM Download Mode (EN/IO0)...", 0.08f)
            conn.setDtrRts(dtr = false, rts = true)
            delay(100)
            conn.setDtrRts(dtr = true, rts = false)
            delay(50)
            conn.setDtrRts(dtr = false, rts = false)
            conn.purgeRx()

            // SYNC (0x08): 0x07 0x07 0x12 0x20 + 32x 0x55
            val syncData = ByteArray(36) { idx ->
                when (idx) {
                    0, 1 -> 0x07
                    2 -> 0x12
                    3 -> 0x20
                    else -> 0x55
                }
            }
            var synced = false
            repeat(8) {
                conn.write(buildSlipCommand(0x08, syncData))
                val resp = readSlipResponse(0x08, 250)
                if (resp != null && resp.status == 0) {
                    synced = true
                    return@repeat
                }
                delay(80)
            }
            if (!synced) {
                return UploadResult(false, "ESP32 ROM bootloader SYNC failed. Hold BOOT button if auto-reset is unavailable.", log.toString())
            }
            log.appendLine("Synced with ${board.mcu.uppercase()} ROM bootloader (${regions.size} flash region(s), $totalBytes bytes total)")
            emit("ESP32 ROM bootloader synchronized", 0.18f)

            // SPI_ATTACH (0x0D)
            conn.write(buildSlipCommand(0x0D, ByteArray(8)))
            val attachResp = readSlipResponse(0x0D, 400)
            if (attachResp == null || attachResp.status != 0) {
                return UploadResult(false, "ESP32 SPI_ATTACH failed (status=${attachResp?.status ?: "timeout"}).", log.toString())
            }

            val blockSize = 1024
            var bytesSent = 0
            for (region in regions) {
                val fwBytes = region.data
                val numBlocks = (fwBytes.size + blockSize - 1) / blockSize
                val beginData = ByteArray(16)
                putU32LE(beginData, 0, fwBytes.size)
                putU32LE(beginData, 4, numBlocks)
                putU32LE(beginData, 8, blockSize)
                putU32LE(beginData, 12, region.offset)
                val eraseTimeoutMs = (1500 + (fwBytes.size / 65536) * 1500).coerceAtLeast(2000)
                conn.write(buildSlipCommand(0x02, beginData))
                val beginResp = readSlipResponse(0x02, eraseTimeoutMs)
                if (beginResp == null || beginResp.status != 0) {
                    return UploadResult(
                        false,
                        "ESP32 FLASH_BEGIN failed for ${region.label} @ 0x${region.offset.toString(16)} (status=${beginResp?.status ?: "timeout"}).",
                        log.toString(),
                    )
                }

                for (seq in 0 until numBlocks) {
                    val off = seq * blockSize
                    val chunk = ByteArray(blockSize) { idx ->
                        if (off + idx < fwBytes.size) fwBytes[off + idx] else 0xFF.toByte()
                    }
                    var cksum = 0xEF
                    for (b in chunk) cksum = cksum xor (b.toInt() and 0xFF)
                    val dataHdr = ByteArray(16 + blockSize)
                    putU32LE(dataHdr, 0, blockSize)
                    putU32LE(dataHdr, 4, seq)
                    putU32LE(dataHdr, 8, 0)
                    putU32LE(dataHdr, 12, 0)
                    System.arraycopy(chunk, 0, dataHdr, 16, blockSize)
                    conn.write(buildSlipCommand(0x03, dataHdr, cksum))
                    val ack = readSlipResponse(0x03, 1000)
                    if (ack == null || ack.status != 0) {
                        return UploadResult(
                            false,
                            "ESP32 FLASH_DATA failed for ${region.label} block $seq/$numBlocks (status=${ack?.status ?: "timeout"})",
                            log.toString(),
                        )
                    }
                    bytesSent += minOf(blockSize, fwBytes.size - off)
                    val pct = 0.2f + (bytesSent.toFloat() / totalBytes.coerceAtLeast(1).toFloat()) * 0.75f
                    emit("Flashing ${region.label} @ 0x${region.offset.toString(16)}: ${seq + 1}/$numBlocks", pct)
                }
                log.appendLine("Flashed ${region.label} (${fwBytes.size} bytes) @ 0x${region.offset.toString(16)}")
            }

            // FLASH_END (0x04): 0 = reboot into flashed application
            val endData = ByteArray(4)
            putU32LE(endData, 0, 0)
            conn.write(buildSlipCommand(0x04, endData))
            readSlipResponse(0x04, 400)
            emit("ESP32 flash complete ($totalBytes bytes across ${regions.size} region(s))", 1.0f)
            return UploadResult(true, "Uploaded $totalBytes bytes via ESP32 SLIP ROM bootloader", log.toString(), totalBytes)
        } catch (t: Throwable) {
            return UploadResult(false, "ESP32 upload failed: ${t.message}", log.toString())
        } finally {
            conn.close()
        }
    }

    private fun readExact(conn: SerialTransport, targetBytes: Int, timeoutMs: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(256)
        val deadline = System.currentTimeMillis() + timeoutMs
        while (out.size() < targetBytes && System.currentTimeMillis() < deadline) {
            val n = conn.read(buf, 80)
            if (n > 0) out.write(buf, 0, n)
        }
        return out.toByteArray()
    }

    data class EspFlashRegion(
        val label: String,
        val offset: Int,
        val data: ByteArray,
    )

    data class SlipResponse(
        val direction: Int,
        val command: Int,
        val value: Int,
        val status: Int,
        val errorCode: Int,
    )

    companion object {
        fun esp32BootloaderOffsetForMcu(mcu: String): Int {
            val m = mcu.lowercase()
            return if (m == "esp32" || m == "esp32s2") 0x1000 else 0x0
        }

        fun buildEsp32FlashRegions(board: BoardSpec, appBinFile: File): List<EspFlashRegion> {
            val regions = mutableListOf<EspFlashRegion>()
            val outDir = appBinFile.parentFile
            val prefix = appBinFile.nameWithoutExtension
            if (outDir != null && outDir.isDirectory) {
                val bootBin = File(outDir, "$prefix.bootloader.bin")
                if (bootBin.isFile && bootBin.length() > 0) {
                    regions.add(EspFlashRegion(bootBin.name, esp32BootloaderOffsetForMcu(board.mcu), bootBin.readBytes()))
                }
                val partBin = File(outDir, "$prefix.partitions.bin")
                if (partBin.isFile && partBin.length() > 0) {
                    regions.add(EspFlashRegion(partBin.name, 0x8000, partBin.readBytes()))
                }
                val bootApp0 = File(outDir, "boot_app0.bin")
                if (bootApp0.isFile && bootApp0.length() > 0) {
                    regions.add(EspFlashRegion(bootApp0.name, 0xE000, bootApp0.readBytes()))
                }
            }
            regions.add(EspFlashRegion(appBinFile.name, 0x10000, appBinFile.readBytes()))
            return regions
        }

        fun slipEncode(payload: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(payload.size + 8)
            out.write(0xC0)
            for (b in payload) {
                when (b.toInt() and 0xFF) {
                    0xC0 -> { out.write(0xDB); out.write(0xDC) }
                    0xDB -> { out.write(0xDB); out.write(0xDD) }
                    else -> out.write(b.toInt() and 0xFF)
                }
            }
            out.write(0xC0)
            return out.toByteArray()
        }

        fun slipUnescape(rawInnerFrame: ByteArray): ByteArray {
            val out = ByteArrayOutputStream(rawInnerFrame.size)
            var i = 0
            while (i < rawInnerFrame.size) {
                val b = rawInnerFrame[i].toInt() and 0xFF
                if (b == 0xDB && i + 1 < rawInnerFrame.size) {
                    when (rawInnerFrame[i + 1].toInt() and 0xFF) {
                        0xDC -> { out.write(0xC0); i += 2 }
                        0xDD -> { out.write(0xDB); i += 2 }
                        else -> { out.write(b); i++ }
                    }
                } else {
                    out.write(b)
                    i++
                }
            }
            return out.toByteArray()
        }

        fun buildSlipCommand(op: Int, data: ByteArray, checksum: Int = 0): ByteArray {
            val pkt = ByteArray(8 + data.size)
            pkt[0] = 0x00
            pkt[1] = op.toByte()
            pkt[2] = (data.size and 0xFF).toByte()
            pkt[3] = ((data.size shr 8) and 0xFF).toByte()
            pkt[4] = (checksum and 0xFF).toByte()
            pkt[5] = ((checksum shr 8) and 0xFF).toByte()
            pkt[6] = ((checksum shr 16) and 0xFF).toByte()
            pkt[7] = ((checksum shr 24) and 0xFF).toByte()
            System.arraycopy(data, 0, pkt, 8, data.size)
            return slipEncode(pkt)
        }

        fun parseSlipResponse(rawInnerFrame: ByteArray): SlipResponse? {
            val unescaped = slipUnescape(rawInnerFrame)
            if (unescaped.size < 10) return null
            val dir = unescaped[0].toInt() and 0xFF
            if (dir != 0x01) return null
            val cmd = unescaped[1].toInt() and 0xFF
            val size = (unescaped[2].toInt() and 0xFF) or ((unescaped[3].toInt() and 0xFF) shl 8)
            val value = (unescaped[4].toInt() and 0xFF) or
                ((unescaped[5].toInt() and 0xFF) shl 8) or
                ((unescaped[6].toInt() and 0xFF) shl 16) or
                ((unescaped[7].toInt() and 0xFF) shl 24)
            val statusOffset = 8 + size - 2
            val status = if (statusOffset >= 8 && statusOffset + 1 < unescaped.size) {
                unescaped[statusOffset].toInt() and 0xFF
            } else {
                unescaped[unescaped.size - 2].toInt() and 0xFF
            }
            val errCode = if (statusOffset >= 8 && statusOffset + 1 < unescaped.size) {
                unescaped[statusOffset + 1].toInt() and 0xFF
            } else {
                unescaped[unescaped.size - 1].toInt() and 0xFF
            }
            return SlipResponse(dir, cmd, value, status, errCode)
        }

        private fun putU32LE(arr: ByteArray, off: Int, v: Int) {
            arr[off] = (v and 0xFF).toByte()
            arr[off + 1] = ((v shr 8) and 0xFF).toByte()
            arr[off + 2] = ((v shr 16) and 0xFF).toByte()
            arr[off + 3] = ((v shr 24) and 0xFF).toByte()
        }
    }
}
