package com.example.ardroid.serialmonitor

import com.example.ardroid.core.model.SerialMessage
import com.example.ardroid.usb.UsbSerialConnection
import com.example.ardroid.usb.UsbSerialManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class SerialMonitorManager(
    private val usbManager: UsbSerialManager,
) {
    private var activeConnection: UsbSerialConnection? = null
    private var readerJob: Job? = null

    private val _connected = MutableStateFlow(false)
    val connectedFlow: StateFlow<Boolean> = _connected.asStateFlow()

    private val _paused = MutableStateFlow(false)
    val pausedFlow: StateFlow<Boolean> = _paused.asStateFlow()

    private val _messages = MutableStateFlow<List<SerialMessage>>(emptyList())
    val messagesFlow: StateFlow<List<SerialMessage>> = _messages.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>("Disconnected")
    val statusMessageFlow: StateFlow<String?> = _statusMessage.asStateFlow()

    fun connect(deviceId: Int, baudRate: Int, scope: CoroutineScope) {
        disconnect()
        val res = usbManager.openConnection(deviceId, baudRate)
        val conn = res.getOrElse { err ->
            _statusMessage.value = err.message ?: "Connection failed"
            appendMessage(SerialMessage(System.currentTimeMillis(), "[ERROR] ${err.message}", isSystemNotice = true))
            return
        }
        activeConnection = conn
        _connected.value = true
        _statusMessage.value = "Connected @ $baudRate baud (${conn.driverKind.label})"
        appendMessage(SerialMessage(System.currentTimeMillis(), "[CONNECTED] ${conn.device.productName ?: conn.device.deviceName} @ $baudRate baud", isSystemNotice = true))

        readerJob = scope.launch(Dispatchers.IO) {
            val buf = ByteArray(1024)
            val lineBuffer = StringBuilder()
            try {
                while (isActive && _connected.value) {
                    val n = conn.read(buf, 150)
                    if (n > 0) {
                        val chunk = String(buf, 0, n, Charsets.UTF_8)
                        if (!_paused.value) {
                            lineBuffer.append(chunk)
                            var nlIdx = lineBuffer.indexOf("\n")
                            while (nlIdx >= 0) {
                                val line = lineBuffer.substring(0, nlIdx).trimEnd('\r')
                                lineBuffer.delete(0, nlIdx + 1)
                                appendMessage(SerialMessage(System.currentTimeMillis(), line))
                                nlIdx = lineBuffer.indexOf("\n")
                            }
                            if (lineBuffer.length > 512) {
                                appendMessage(SerialMessage(System.currentTimeMillis(), lineBuffer.toString()))
                                lineBuffer.clear()
                            }
                        }
                    } else if (n < 0) {
                        // Device disconnected or I/O error
                        break
                    }
                }
            } catch (t: Throwable) {
                appendMessage(SerialMessage(System.currentTimeMillis(), "[USB I/O ERROR] ${t.message}", isSystemNotice = true))
            } finally {
                if (lineBuffer.isNotEmpty()) {
                    appendMessage(SerialMessage(System.currentTimeMillis(), lineBuffer.toString()))
                }
                disconnect()
            }
        }
    }

    fun sendText(text: String, appendNewline: Boolean) {
        val conn = activeConnection ?: return
        val payload = if (appendNewline) "$text\r\n" else text
        runCatching {
            conn.write(payload.toByteArray(Charsets.UTF_8))
            appendMessage(SerialMessage(System.currentTimeMillis(), "> $text", isOutgoing = true))
        }.onFailure { err ->
            appendMessage(SerialMessage(System.currentTimeMillis(), "[TX ERROR] ${err.message}", isSystemNotice = true))
            disconnect()
        }
    }

    fun setBaudRate(baudRate: Int) {
        activeConnection?.let { conn ->
            runCatching {
                conn.configurePort(baudRate)
                _statusMessage.value = "Connected @ $baudRate baud (${conn.driverKind.label})"
                appendMessage(SerialMessage(System.currentTimeMillis(), "[BAUD] Switched to $baudRate", isSystemNotice = true))
            }
        }
    }

    fun togglePause() {
        _paused.value = !_paused.value
    }

    fun clearOutput() {
        _messages.value = emptyList()
    }

    fun disconnect() {
        val wasConnected = _connected.value
        _connected.value = false
        readerJob?.cancel()
        readerJob = null
        activeConnection?.close()
        activeConnection = null
        _statusMessage.value = "Disconnected"
        if (wasConnected) {
            appendMessage(SerialMessage(System.currentTimeMillis(), "[DISCONNECTED]", isSystemNotice = true))
        }
    }

    private fun appendMessage(msg: SerialMessage) {
        val current = _messages.value
        val trimmed = if (current.size >= 800) current.drop(current.size - 799) else current
        _messages.value = trimmed + msg
    }
}
