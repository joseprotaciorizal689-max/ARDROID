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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.IOException

class UsbSerialConnection(
    val device: UsbDevice,
    val driverKind: UsbDriverKind,
    private val connection: UsbDeviceConnection,
    private val controlInterface: UsbInterface,
    private val dataInterface: UsbInterface,
    private val readEndpoint: UsbEndpoint,
    private val writeEndpoint: UsbEndpoint,
) {
    private var currentDtr = false
    private var currentRts = false

    fun configurePort(baudRate: Int, dataBits: Int = 8, stopBits: Int = 1, parity: Int = 0) {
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
                val factorOffset = when (baudRate) {
                    9600 -> 0xB282 to 0x00
                    57600 -> 0x9803 to 0x00
                    115200 -> 0xCC03 to 0x00
                    460800 -> 0xF303 to 0x00
                    else -> 0xCC03 to 0x00
                }
                connection.controlTransfer(0x40, 0x9A, 0x1312, factorOffset.first, null, 0, 1000)
                connection.controlTransfer(0x40, 0x9A, 0x0F2C, factorOffset.second, null, 0, 1000)
            }
            else -> Unit
        }
    }

    fun setDtrRts(dtr: Boolean, rts: Boolean) {
        currentDtr = dtr
        currentRts = rts
        when (driverKind) {
            UsbDriverKind.CDC_ACM -> {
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
                val bits = (if (!dtr) 0x20 else 0) or (if (!rts) 0x40 else 0)
                connection.controlTransfer(0x40, 0xA4, bits.inv() and 0xFF, 0, null, 0, 500)
            }
            else -> Unit
        }
    }

    fun write(data: ByteArray, timeoutMs: Int = 1000): Int {
        var offset = 0
        while (offset < data.size) {
            val chunkLen = minOf(writeEndpoint.maxPacketSize.coerceAtLeast(64), data.size - offset)
            val chunk = data.copyOfRange(offset, offset + chunkLen)
            val sent = connection.bulkTransfer(writeEndpoint, chunk, chunk.size, timeoutMs)
            if (sent < 0) {
                throw IOException("USB bulk write failed ($sent)")
            }
            offset += sent
        }
        return offset
    }

    fun read(buffer: ByteArray, timeoutMs: Int = 200): Int {
        val raw = connection.bulkTransfer(readEndpoint, buffer, buffer.size, timeoutMs)
        if (raw <= 0) return raw
        if (driverKind == UsbDriverKind.FTDI) {
            if (raw <= 2) return 0
            System.arraycopy(buffer, 2, buffer, 0, raw - 2)
            return raw - 2
        }
        return raw
    }

    fun purgeRx() {
        val scratch = ByteArray(512)
        while (read(scratch, 25) > 0) {
            // drain
        }
    }

    fun close() {
        runCatching { connection.releaseInterface(dataInterface) }
        if (controlInterface.id != dataInterface.id) {
            runCatching { connection.releaseInterface(controlInterface) }
        }
        runCatching { connection.close() }
    }
}

class UsbSerialManager(private val context: Context) {

    companion object {
        const val ACTION_USB_PERMISSION = "com.example.ardroid.USB_PERMISSION"
    }

    private val usbManager: UsbManager? = context.getSystemService(Context.USB_SERVICE) as? UsbManager

    private val _devices = MutableStateFlow<List<UsbDeviceEntry>>(emptyList())
    val devicesFlow: StateFlow<List<UsbDeviceEntry>> = _devices.asStateFlow()

    private val _selectedDeviceId = MutableStateFlow<Int?>(null)
    val selectedDeviceIdFlow: StateFlow<Int?> = _selectedDeviceId.asStateFlow()

    private var receiverRegistered = false

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(ctx: Context?, intent: Intent?) {
            when (intent?.action) {
                ACTION_USB_PERMISSION,
                UsbManager.ACTION_USB_DEVICE_ATTACHED,
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    refreshDevices()
                }
            }
        }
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

    fun requestPermission(deviceId: Int): Boolean {
        val mgr = usbManager ?: return false
        val dev = mgr.deviceList.values.firstOrNull { it.deviceId == deviceId } ?: return false
        if (mgr.hasPermission(dev)) {
            refreshDevices()
            return true
        }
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

    fun openConnection(deviceId: Int, baudRate: Int): Result<UsbSerialConnection> {
        val mgr = usbManager ?: return Result.failure(IllegalStateException("UsbManager unavailable on this device"))
        val dev = mgr.deviceList.values.firstOrNull { it.deviceId == deviceId }
            ?: return Result.failure(IllegalStateException("Selected USB device disconnected"))
        if (!mgr.hasPermission(dev)) {
            requestPermission(deviceId)
            return Result.failure(IllegalStateException("USB permission required for ${dev.productName ?: dev.deviceName}. Accept the Android USB prompt and retry."))
        }

        val kind = classifyDriver(dev)
        if (kind == UsbDriverKind.RP_BOOTSEL) {
            return Result.failure(
                IllegalStateException("Device is in RP2040/RP2350 BOOTSEL Mass Storage mode. Use UF2 Storage Export to copy the .uf2 file directly to the RPI-RP2 / RP2350 drive.")
            )
        }

        val conn = mgr.openDevice(dev)
            ?: return Result.failure(IllegalStateException("Failed to open UsbDeviceConnection"))

        var ctrlIf: UsbInterface? = null
        var dataIf: UsbInterface? = null
        var inEp: UsbEndpoint? = null
        var outEp: UsbEndpoint? = null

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
                    if (ep.direction == UsbConstants.USB_DIR_IN) foundIn = ep
                    else if (ep.direction == UsbConstants.USB_DIR_OUT) foundOut = ep
                }
            }
            if (foundIn != null && foundOut != null) {
                dataIf = iface
                inEp = foundIn
                outEp = foundOut
                break
            }
        }

        if (dataIf == null || inEp == null || outEp == null) {
            conn.close()
            return Result.failure(IllegalStateException("No compatible USB bulk serial endpoints found on ${dev.deviceName}"))
        }

        val effectiveCtrl = ctrlIf ?: dataIf
        if (effectiveCtrl.id != dataIf.id) {
            conn.claimInterface(effectiveCtrl, true)
        }
        if (!conn.claimInterface(dataIf, true)) {
            conn.close()
            return Result.failure(IllegalStateException("Failed to claim USB serial interface"))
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
        serialConn.configurePort(baudRate)
        serialConn.setDtrRts(dtr = true, rts = true)
        return Result.success(serialConn)
    }

    private fun classifyDriver(dev: UsbDevice): UsbDriverKind = when (dev.vendorId) {
        0x10C4 -> UsbDriverKind.CP210X
        0x1A86 -> UsbDriverKind.CH340
        0x0403 -> UsbDriverKind.FTDI
        0x067B -> UsbDriverKind.PL2303
        0x2E8A -> if (dev.productId == 0x0003 || dev.productId == 0x000F) UsbDriverKind.RP_BOOTSEL else UsbDriverKind.CDC_ACM
        0x2341, 0x2A03, 0x303A -> UsbDriverKind.CDC_ACM
        else -> {
            val hasCdc = (0 until dev.interfaceCount).any { dev.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_COMM }
            if (hasCdc) UsbDriverKind.CDC_ACM else UsbDriverKind.UNKNOWN
        }
    }
}
