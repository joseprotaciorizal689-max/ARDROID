package com.example.ardroid.usb

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.Build
import com.example.ardroid.core.model.UsbDeviceEntry
import com.example.ardroid.core.model.UsbDriverKind
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

enum class SerialReadStatus {
    DATA,
    TIMEOUT,
    ERROR_OR_CLOSED,
}

data class SerialReadResult(
    val status: SerialReadStatus,
    val bytesRead: Int,
)

interface SerialTransport {
    val deviceId: Int
    val deviceName: String
    val driverKind: UsbDriverKind
    fun configurePort(baudRate: Int, dataBits: Int = 8, stopBits: Int = 1, parity: Int = 0)
    fun setDtrRts(dtr: Boolean, rts: Boolean)
    fun write(data: ByteArray, timeoutMs: Int = 1000): Int
    fun read(buffer: ByteArray, timeoutMs: Int = 200): Int
    fun readWithStatus(buffer: ByteArray, timeoutMs: Int = 200): SerialReadResult
    fun purgeRx()
    fun isOpen(): Boolean
    fun close()
}

data class UsbPermissionEvent(
    val deviceId: Int,
    val deviceName: String,
    val granted: Boolean,
    val timestampMs: Long = System.currentTimeMillis(),
)

interface UsbSerialGateway {
    val permissionEventsFlow: SharedFlow<UsbPermissionEvent>
    val detachedDeviceIdsFlow: SharedFlow<Int>
    fun hasPermission(deviceId: Int): Boolean
    fun isDeviceAttached(deviceId: Int): Boolean
    fun requestPermission(deviceId: Int): Boolean
    fun openConnection(deviceId: Int, baudRate: Int): Result<SerialTransport>
}

class UsbPermissionRequiredException(
    val deviceId: Int,
    val deviceLabel: String,
    message: String,
) : IllegalStateException(message)

/**
 * Pure JVM-testable protocol helpers for USB chip classification, CH340 baud divisor/LCR math,
 * and CDC-ACM vs vendor-mode QinHeng (`0x1A86`) disambiguation (CH340 vs CH9102/CH343).
 */
object UsbProtocolSupport {

    private val qinhengCdcPids = setOf(0x55D2, 0x55D3, 0x55D4, 0x55D5, 0x55D6, 0x55D8)

    fun classifyDriver(
        vendorId: Int,
        productId: Int,
        interfaceClasses: List<Int>,
    ): UsbDriverKind {
        val hasCdcComm = interfaceClasses.any { it == UsbConstants.USB_CLASS_COMM }
        return when (vendorId) {
            0x10C4 -> UsbDriverKind.CP210X
            0x1A86 -> {
                // CH9102 / CH343 ("USB Single Serial") expose USB_CLASS_COMM CDC-ACM descriptors;
                // vendor-mode CH340/CH341 (0x7523 / 0x5523) do not.
                if (hasCdcComm || (productId in qinhengCdcPids && interfaceClasses.isEmpty())) {
                    UsbDriverKind.CDC_ACM
                } else {
                    UsbDriverKind.CH340
                }
            }
            0x0403 -> UsbDriverKind.FTDI
            0x067B -> UsbDriverKind.PL2303
            0x2E8A -> if (productId == 0x0003 || productId == 0x000F) UsbDriverKind.RP_BOOTSEL else UsbDriverKind.CDC_ACM
            0x2341, 0x2A03, 0x303A -> UsbDriverKind.CDC_ACM
            else -> if (hasCdcComm) UsbDriverKind.CDC_ACM else UsbDriverKind.UNKNOWN
        }
    }

    /**
     * Computes the CH340/CH341 `(divisor_and_prescaler, offset_reg)` register pair
     * matching Linux `ch341.c` / `usb-serial-for-android`.
     * Clock base is 48 MHz divided down by prescaler factor:
     * factor=7 (48 MHz), factor=3 (6 MHz), factor=2 (750 kHz), factor=1 (93.75 kHz), factor=0 (11.718 kHz).
     */
    fun computeCh340BaudParams(baudRate: Int): Pair<Int, Int> {
        val safeBaud = baudRate.coerceIn(300, 2_000_000)
        var factor: Int
        var divisor: Long

        when {
            safeBaud >= 921600 -> {
                factor = 7
                divisor = (48_000_000L / safeBaud).coerceIn(1, 255)
            }
            safeBaud >= 38400 -> {
                factor = 3
                divisor = (6_000_000L / safeBaud).coerceIn(1, 255)
            }
            safeBaud >= 4800 -> {
                factor = 2
                divisor = (750_000L / safeBaud).coerceIn(1, 255)
            }
            safeBaud >= 600 -> {
                factor = 1
                divisor = (93_750L / safeBaud).coerceIn(1, 255)
            }
            else -> {
                factor = 0
                divisor = (11_718L / safeBaud).coerceIn(1, 255)
            }
        }

        val a = ((256L - divisor) and 0xFFL).toInt()
        // Set bit 7 in prescaler byte for immediate clock update on CH340/CH341
        val b = factor or 0x80
        val val1312 = (a shl 8) or b
        val val0f2c = if (factor == 7) 0x0007 else 0x0008
        return val1312 to val0f2c
    }

    fun computeCh340Lcr(dataBits: Int, stopBits: Int, parity: Int): Int {
        var lcr = 0xC0 // Enable RX and TX
        lcr = lcr or when (dataBits) {
            5 -> 0x00
            6 -> 0x01
            7 -> 0x02
            else -> 0x03
        }
        if (stopBits == 2) {
            lcr = lcr or 0x04
        }
        lcr = lcr or when (parity) {
            1 -> 0x08 // ODD
            2 -> 0x18 // EVEN
            3 -> 0x28 // MARK
            4 -> 0x38 // SPACE
            else -> 0x00 // NONE
        }
        return lcr
    }

    fun computeCh340ModemControl(dtr: Boolean, rts: Boolean): Int {
        val bits = (if (!dtr) 0x20 else 0) or (if (!rts) 0x40 else 0)
        return bits.inv() and 0xFF
    }
}

class UsbSerialConnection(
    val device: UsbDevice,
    override val driverKind: UsbDriverKind,
    private val connection: UsbDeviceConnection,
    private val controlInterface: UsbInterface,
    private val dataInterface: UsbInterface,
    private val readEndpoint: UsbEndpoint,
    private val writeEndpoint: UsbEndpoint,
) : SerialTransport {
    override val deviceId: Int get() = device.deviceId
    override val deviceName: String get() = device.productName ?: device.deviceName

    private val closed = AtomicBoolean(false)
    private var currentDtr = false
    private var currentRts = false

    override fun isOpen(): Boolean = !closed.get()

    override fun configurePort(baudRate: Int, dataBits: Int, stopBits: Int, parity: Int) {
        if (closed.get()) throw IOException("USB serial connection is closed")
        when (driverKind) {
            UsbDriverKind.CDC_ACM -> {
                val stopByte = when (stopBits) {
                    2 -> 2
                    else -> 0
                }
                val lineCoding = byteArrayOf(
                    (baudRate and 0xFF).toByte(),
                    ((baudRate shr 8) and 0xFF).toByte(),
                    ((baudRate shr 16) and 0xFF).toByte(),
                    ((baudRate shr 24) and 0xFF).toByte(),
                    stopByte.toByte(),
                    parity.toByte(),
                    dataBits.toByte(),
                )
                connection.controlTransfer(0x21, 0x20, 0, controlInterface.id, lineCoding, lineCoding.size, 1000)
            }
            UsbDriverKind.CP210X -> {
                connection.controlTransfer(0x41, 0x00, 0x0001, controlInterface.id, null, 0, 1000)
                val baudBytes = byteArrayOf(
                    (baudRate and 0xFF).toByte(),
                    ((baudRate shr 8) and 0xFF).toByte(),
                    ((baudRate shr 16) and 0xFF).toByte(),
                    ((baudRate shr 24) and 0xFF).toByte(),
                )
                connection.controlTransfer(0x41, 0x1E, 0, controlInterface.id, baudBytes, 4, 1000)
                val lineCtl = ((dataBits and 0x0F) shl 8) or ((parity and 0x0F) shl 4) or (if (stopBits == 2) 2 else 0)
                connection.controlTransfer(0x41, 0x03, lineCtl, controlInterface.id, null, 0, 1000)
            }
            UsbDriverKind.FTDI -> {
                connection.controlTransfer(0x40, 0x00, 0x0000, 0, null, 0, 1000) // Reset
                val divisor = 3_000_000 / baudRate.coerceAtLeast(300)
                connection.controlTransfer(0x40, 0x03, divisor and 0xFFFF, 0, null, 0, 1000)
                connection.controlTransfer(0x40, 0x04, dataBits, 0, null, 0, 1000)
            }
            UsbDriverKind.CH340 -> {
                connection.controlTransfer(0x40, 0xA1, 0, 0, null, 0, 1000)
                connection.controlTransfer(0x40, 0x9A, 0x2518, 0x0050, null, 0, 1000)
                val (baudReg1312, baudReg0f2c) = UsbProtocolSupport.computeCh340BaudParams(baudRate)
                connection.controlTransfer(0x40, 0x9A, 0x1312, baudReg1312, null, 0, 1000)
                connection.controlTransfer(0x40, 0x9A, 0x0F2C, baudReg0f2c, null, 0, 1000)
                val lcr = UsbProtocolSupport.computeCh340Lcr(dataBits, stopBits, parity)
                connection.controlTransfer(0x40, 0x9A, 0x2518, lcr, null, 0, 1000)
                connection.controlTransfer(0x40, 0x9A, 0x2727, 0x0000, null, 0, 1000)
            }
            UsbDriverKind.PL2303 -> {
                val stopByte = if (stopBits == 2) 2 else 0
                val lineCoding = byteArrayOf(
                    (baudRate and 0xFF).toByte(),
                    ((baudRate shr 8) and 0xFF).toByte(),
                    ((baudRate shr 16) and 0xFF).toByte(),
                    ((baudRate shr 24) and 0xFF).toByte(),
                    stopByte.toByte(),
                    parity.toByte(),
                    dataBits.toByte(),
                )
                connection.controlTransfer(0x21, 0x20, 0, controlInterface.id, lineCoding, lineCoding.size, 1000)
                connection.controlTransfer(0x40, 0x01, 0x0000, 0x0000, null, 0, 1000)
            }
            else -> Unit
        }
    }

    override fun setDtrRts(dtr: Boolean, rts: Boolean) {
        if (closed.get()) return
        currentDtr = dtr
        currentRts = rts
        when (driverKind) {
            UsbDriverKind.CDC_ACM, UsbDriverKind.PL2303 -> {
                val valBits = (if (dtr) 0x01 else 0) or (if (rts) 0x02 else 0)
                connection.controlTransfer(0x21, 0x22, valBits, controlInterface.id, null, 0, 500)
            }
            UsbDriverKind.CP210X -> {
                val mask = 0x0300 or (if (dtr) 0x0001 else 0) or (if (rts) 0x0002 else 0)
                connection.controlTransfer(0x41, 0x07, mask, controlInterface.id, null, 0, 500)
            }
            UsbDriverKind.FTDI -> {
                val dtrVal = 0x0100 or (if (dtr) 0x0001 else 0)
                val rtsVal = 0x0200 or (if (rts) 0x0002 else 0)
                connection.controlTransfer(0x40, 0x01, dtrVal, 0, null, 0, 500)
                connection.controlTransfer(0x40, 0x01, rtsVal, 0, null, 0, 500)
            }
            UsbDriverKind.CH340 -> {
                val ctrlVal = UsbProtocolSupport.computeCh340ModemControl(dtr, rts)
                connection.controlTransfer(0x40, 0xA4, ctrlVal, 0, null, 0, 500)
            }
            else -> Unit
        }
    }

    override fun write(data: ByteArray, timeoutMs: Int): Int {
        if (closed.get()) throw IOException("USB serial connection closed")
        var offset = 0
        while (offset < data.size) {
            val chunkLen = minOf(writeEndpoint.maxPacketSize.coerceAtLeast(64), data.size - offset)
            val chunk = data.copyOfRange(offset, offset + chunkLen)
            val sent = connection.bulkTransfer(writeEndpoint, chunk, chunk.size, timeoutMs)
            if (sent < 0) {
                throw IOException("USB bulk write failed ($sent)")
            }
            if (sent == 0) {
                throw IOException("USB bulk write timed out (0 bytes sent)")
            }
            offset += sent
        }
        return offset
    }

    override fun read(buffer: ByteArray, timeoutMs: Int): Int {
        if (closed.get()) return -1
        val raw = connection.bulkTransfer(readEndpoint, buffer, buffer.size, timeoutMs)
        if (raw <= 0) return raw
        if (driverKind == UsbDriverKind.FTDI) {
            if (raw <= 2) return 0
            System.arraycopy(buffer, 2, buffer, 0, raw - 2)
            return raw - 2
        }
        return raw
    }

    override fun readWithStatus(buffer: ByteArray, timeoutMs: Int): SerialReadResult {
        if (closed.get()) return SerialReadResult(SerialReadStatus.ERROR_OR_CLOSED, -1)
        val n = read(buffer, timeoutMs)
        return when {
            closed.get() -> SerialReadResult(SerialReadStatus.ERROR_OR_CLOSED, -1)
            n > 0 -> SerialReadResult(SerialReadStatus.DATA, n)
            n == 0 -> SerialReadResult(SerialReadStatus.TIMEOUT, 0)
            else -> SerialReadResult(SerialReadStatus.TIMEOUT, -1)
        }
    }

    override fun purgeRx() {
        if (closed.get()) return
        val scratch = ByteArray(512)
        repeat(16) {
            val n = read(scratch, 20)
            if (n <= 0) return
        }
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { connection.releaseInterface(dataInterface) }
        if (controlInterface.id != dataInterface.id) {
            runCatching { connection.releaseInterface(controlInterface) }
        }
        runCatching { connection.close() }
    }
}

class UsbSerialManager(private val context: Context) : UsbSerialGateway {

    companion object {
        const val ACTION_USB_PERMISSION = "com.example.ardroid.USB_PERMISSION"
    }

    private val usbManager: UsbManager? = context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _devices = MutableStateFlow<List<UsbDeviceEntry>>(emptyList())
    val devicesFlow: StateFlow<List<UsbDeviceEntry>> = _devices.asStateFlow()

    private val _selectedDeviceId = MutableStateFlow<Int?>(null)
    val selectedDeviceIdFlow: StateFlow<Int?> = _selectedDeviceId.asStateFlow()

    private val _permissionEvents = MutableSharedFlow<UsbPermissionEvent>(extraBufferCapacity = 16)
    override val permissionEventsFlow: SharedFlow<UsbPermissionEvent> = _permissionEvents.asSharedFlow()

    private val _detachedDeviceIds = MutableSharedFlow<Int>(extraBufferCapacity = 16)
    override val detachedDeviceIdsFlow: SharedFlow<Int> = _detachedDeviceIds.asSharedFlow()

    private var receiverRegistered = false
    private var lastPermissionPromptDeviceId: Int? = null
    private var lastPermissionPromptAtMs: Long = 0L

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            val dev = intent?.let { extractUsbDevice(it) }
            when (intent?.action) {
                ACTION_USB_PERMISSION -> {
                    val granted = intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)
                    lastPermissionPromptDeviceId = null
                    refreshDevices()
                    val devId = dev?.deviceId ?: _selectedDeviceId.value ?: -1
                    val devName = dev?.let { it.productName ?: it.deviceName } ?: "USB Device"
                    _permissionEvents.tryEmit(UsbPermissionEvent(devId, devName, granted))
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> {
                    refreshDevices()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    if (dev != null) {
                        _detachedDeviceIds.tryEmit(dev.deviceId)
                    }
                    refreshDevices()
                }
            }
        }
    }

    @Suppress("DEPRECATION")
    private fun extractUsbDevice(intent: Intent): UsbDevice? =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
        } else {
            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
        }

    fun register() {
        if (receiverRegistered) return
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            context.registerReceiver(usbReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            context.registerReceiver(usbReceiver, filter)
        }
        receiverRegistered = true
        refreshDevices()
    }

    fun unregister() {
        if (!receiverRegistered) return
        runCatching { context.unregisterReceiver(usbReceiver) }
        receiverRegistered = false
    }

    fun refreshDevices() {
        val mgr = usbManager ?: return
        val list = mgr.deviceList.values.map { dev ->
            UsbDeviceEntry(
                deviceId = dev.deviceId,
                deviceName = dev.deviceName,
                vendorId = dev.vendorId,
                productId = dev.productId,
                productName = dev.productName ?: "USB Device (${"%04X:%04X".format(dev.vendorId, dev.productId)})",
                manufacturerName = dev.manufacturerName ?: "Unknown Vendor",
                serialNumber = if (mgr.hasPermission(dev)) dev.serialNumber else null,
                driverKind = classifyDriver(dev),
                hasPermission = mgr.hasPermission(dev),
                interfaceCount = dev.interfaceCount,
            )
        }.sortedBy { it.deviceName }
        _devices.value = list
        if (_selectedDeviceId.value == null || list.none { it.deviceId == _selectedDeviceId.value }) {
            _selectedDeviceId.value = list.firstOrNull()?.deviceId
        }
    }

    fun selectDevice(deviceId: Int) {
        _selectedDeviceId.value = deviceId
    }

    override fun hasPermission(deviceId: Int): Boolean {
        val mgr = usbManager ?: return false
        val dev = mgr.deviceList.values.firstOrNull { it.deviceId == deviceId } ?: return false
        return mgr.hasPermission(dev)
    }

    override fun isDeviceAttached(deviceId: Int): Boolean {
        val mgr = usbManager ?: return false
        return mgr.deviceList.values.any { it.deviceId == deviceId }
    }

    override fun requestPermission(deviceId: Int): Boolean {
        val mgr = usbManager ?: return false
        val dev = mgr.deviceList.values.firstOrNull { it.deviceId == deviceId } ?: return false
        if (mgr.hasPermission(dev)) {
            refreshDevices()
            return true
        }
        val now = System.currentTimeMillis()
        if (lastPermissionPromptDeviceId == deviceId && (now - lastPermissionPromptAtMs) < 1500L) {
            return false
        }
        lastPermissionPromptDeviceId = deviceId
        lastPermissionPromptAtMs = now

        val intent = Intent(ACTION_USB_PERMISSION).setPackage(context.packageName)
        val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        } else {
            PendingIntent.FLAG_UPDATE_CURRENT
        }
        val pi = PendingIntent.getBroadcast(context, deviceId, intent, flags)
        mgr.requestPermission(dev, pi)
        return false
    }

    override fun openConnection(deviceId: Int, baudRate: Int): Result<SerialTransport> {
        val mgr = usbManager ?: return Result.failure(IllegalStateException("UsbManager unavailable on this device"))
        val dev = mgr.deviceList.values.firstOrNull { it.deviceId == deviceId }
            ?: return Result.failure(IllegalStateException("Selected USB device disconnected"))
        val label = dev.productName ?: dev.deviceName
        if (!mgr.hasPermission(dev)) {
            requestPermission(deviceId)
            return Result.failure(
                UsbPermissionRequiredException(
                    deviceId = deviceId,
                    deviceLabel = label,
                    message = "USB permission required for $label. Accept the Android USB permission dialog.",
                )
            )
        }

        val kind = classifyDriver(dev)
        if (kind == UsbDriverKind.RP_BOOTSEL) {
            return Result.failure(
                IllegalStateException("Device is in RP2040/RP2350 BOOTSEL Mass Storage mode. Use UF2 Storage Export to copy the .uf2 file directly to the RPI-RP2 / RP2350 drive.")
            )
        }

        val conn = mgr.openDevice(dev)
            ?: return Result.failure(IllegalStateException("Failed to open UsbDeviceConnection for $label"))

        var ctrlIf: UsbInterface? = null
        var dataIf: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null

        var fallbackDataIf: UsbInterface? = null
        var fallbackIn: UsbEndpoint? = null
        var fallbackOut: UsbEndpoint? = null

        for (i in 0 until dev.interfaceCount) {
            val iface = dev.getInterface(i)
            if (iface.interfaceClass == UsbConstants.USB_CLASS_COMM && ctrlIf == null) {
                ctrlIf = iface
            }
            var foundIn: UsbEndpoint? = null
            var foundOut: UsbEndpoint? = null
            for (e in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(e)
                if (ep.type == UsbConstants.USB_ENDPOINT_XFER_BULK) {
                    if (ep.direction == UsbConstants.USB_DIR_IN && foundIn == null) foundIn = ep
                    else if (ep.direction == UsbConstants.USB_DIR_OUT && foundOut == null) foundOut = ep
                }
            }
            if (foundIn != null && foundOut != null) {
                if (iface.interfaceClass == UsbConstants.USB_CLASS_CDC_DATA) {
                    dataIf = iface
                    inEp = foundIn
                    outEp = foundOut
                    break
                }
                if (fallbackDataIf == null) {
                    fallbackDataIf = iface
                    fallbackIn = foundIn
                    fallbackOut = foundOut
                }
            }
        }

        if (dataIf == null) {
            dataIf = fallbackDataIf
            inEp = fallbackIn
            outEp = fallbackOut
        }

        if (dataIf == null || inEp == null || outEp == null) {
            conn.close()
            return Result.failure(IllegalStateException("No compatible USB bulk serial endpoints found on $label"))
        }

        val effectiveCtrl = ctrlIf ?: dataIf
        if (effectiveCtrl.id != dataIf.id) {
            conn.claimInterface(effectiveCtrl, true)
        }
        if (!conn.claimInterface(dataIf, true)) {
            if (effectiveCtrl.id != dataIf.id) {
                runCatching { conn.releaseInterface(effectiveCtrl) }
            }
            conn.close()
            return Result.failure(IllegalStateException("Failed to claim USB serial interface on $label"))
        }

        val serialConn = UsbSerialConnection(
            device = dev,
            driverKind = kind,
            connection = conn,
            controlInterface = effectiveCtrl,
            dataInterface = dataIf,
            readEndpoint = inEp,
            writeEndpoint = outEp,
        )
        return try {
            serialConn.configurePort(baudRate)
            serialConn.setDtrRts(dtr = true, rts = true)
            Result.success(serialConn)
        } catch (t: Throwable) {
            serialConn.close()
            Result.failure(t)
        }
    }

    private fun classifyDriver(dev: UsbDevice): UsbDriverKind {
        val classes = (0 until dev.interfaceCount).map { dev.getInterface(it).interfaceClass }
        return UsbProtocolSupport.classifyDriver(dev.vendorId, dev.productId, classes)
    }
}
