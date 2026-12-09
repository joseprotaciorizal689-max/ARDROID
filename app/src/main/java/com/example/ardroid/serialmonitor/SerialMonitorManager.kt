package com.example.ardroid.serialmonitor

import com.example.ardroid.core.model.SerialMessage
import com.example.ardroid.usb.SerialReadStatus
import com.example.ardroid.usb.SerialTransport
import com.example.ardroid.usb.UsbPermissionRequiredException
import com.example.ardroid.usb.UsbSerialGateway
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.atomic.AtomicLong

class SerialMonitorManager(
    private val usbGateway: UsbSerialGateway,
) {
    private val connectionLock = Any()
    private val generationCounter = AtomicLong(0L)

    private var activeGeneration: Long = 0L
    private var activeConnection: SerialTransport? = null
    private var activeDeviceId: Int? = null
    private var readerJob: Job? = null
    private var pendingConnectRequest: Pair<Int, Int>? = null
    private var watcherJob: Job? = null

    private val _connected = MutableStateFlow(false)
    val connectedFlow: StateFlow<Boolean> = _connected.asStateFlow()

    private val _paused = MutableStateFlow(false)
    val pausedFlow: StateFlow<Boolean> = _paused.asStateFlow()

    private val _messages = MutableStateFlow<List<SerialMessage>>(emptyList())
    val messagesFlow: StateFlow<List<SerialMessage>> = _messages.asStateFlow()

    private val _statusMessage = MutableStateFlow<String?>("Disconnected")
    val statusMessageFlow: StateFlow<String?> = _statusMessage.asStateFlow()

    fun attachLifecycleScope(scope: CoroutineScope) {
        synchronized(connectionLock) {
            if (watcherJob?.isActive == true) return
            watcherJob = scope.launch(Dispatchers.Default) {
                launch {
                    usbGateway.permissionEventsFlow.collect { ev ->
                        val pending = synchronized(connectionLock) { pendingConnectRequest }
                        if (ev.granted && pending != null && (ev.deviceId == pending.first || ev.deviceId < 0)) {
                            synchronized(connectionLock) { pendingConnectRequest = null }
                            appendMessage(
                                SerialMessage(
                                    System.currentTimeMillis(),
                                    "[USB] Permission granted for ${ev.deviceName}. Connecting...",
                                    isSystemNotice = true,
                                )
                            )
                            connect(pending.first, pending.second, scope)
                        } else if (!ev.granted && pending != null && (ev.deviceId == pending.first || ev.deviceId < 0)) {
                            synchronized(connectionLock) { pendingConnectRequest = null }
                            _statusMessage.value = "USB permission denied for ${ev.deviceName}"
                            appendMessage(
                                SerialMessage(
                                    System.currentTimeMillis(),
                                    "[USB PERMISSION DENIED] ${ev.deviceName}. Tap the USB chip to grant access.",
                                    isSystemNotice = true,
                                )
                            )
                        }
                    }
                }
                launch {
                    usbGateway.detachedDeviceIdsFlow.collect { detachedId ->
                        val shouldDisconnect = synchronized(connectionLock) {
                            if (pendingConnectRequest?.first == detachedId) {
                                pendingConnectRequest = null
                            }
                            activeDeviceId == detachedId && _connected.value
                        }
                        if (shouldDisconnect) {
                            disconnect(reason = "USB device detached")
                        }
                    }
                }
            }
        }
    }

    fun connect(deviceId: Int, baudRate: Int, scope: CoroutineScope) {
        attachLifecycleScope(scope)

        val previousReader: Job?
        val previousConn: SerialTransport?
        val newGen = generationCounter.incrementAndGet()

        synchronized(connectionLock) {
            previousReader = readerJob
            previousConn = activeConnection
            readerJob = null
            activeConnection = null
            activeDeviceId = null
            activeGeneration = newGen
            _connected.value = false
        }

        previousReader?.cancel()
        runCatching { previousConn?.close() }

        val res = usbGateway.openConnection(deviceId, baudRate)
        val conn = res.getOrElse { err ->
            if (err is UsbPermissionRequiredException) {
                synchronized(connectionLock) {
                    if (activeGeneration == newGen) {
                        pendingConnectRequest = deviceId to baudRate
                    }
                }
                _statusMessage.value = "Awaiting USB permission for ${err.deviceLabel}..."
                appendMessage(
                    SerialMessage(
                        System.currentTimeMillis(),
                        "[USB] Requesting Android USB permission for ${err.deviceLabel}...",
                        isSystemNotice = true,
                    )
                )
            } else {
                _statusMessage.value = err.message ?: "Connection failed"
                appendMessage(
                    SerialMessage(
                        System.currentTimeMillis(),
                        "[ERROR] ${err.message}",
                        isSystemNotice = true,
                    )
                )
            }
            return
        }

        synchronized(connectionLock) {
            if (activeGeneration != newGen) {
                // Another connect()/disconnect() superseded this attempt while opening
                runCatching { conn.close() }
                return
            }
            pendingConnectRequest = null
            activeConnection = conn
            activeDeviceId = deviceId
            _connected.value = true
            _statusMessage.value = "Connected @ $baudRate baud (${conn.driverKind.label})"
            appendMessage(
                SerialMessage(
                    System.currentTimeMillis(),
                    "[CONNECTED] ${conn.deviceName} @ $baudRate baud (${conn.driverKind.label})",
                    isSystemNotice = true,
                )
            )

            readerJob = scope.launch(Dispatchers.IO) {
                val buf = ByteArray(1024)
                val lineBuffer = StringBuilder()
                var disconnectReason = "Disconnected"
                var rapidTimeoutStreak = 0
                try {
                    while (isActive && conn.isOpen() && synchronized(connectionLock) { activeGeneration == newGen && _connected.value }) {
                        val t0 = System.currentTimeMillis()
                        val readRes = conn.readWithStatus(buf, 150)
                        val elapsed = System.currentTimeMillis() - t0

                        when (readRes.status) {
                            SerialReadStatus.DATA -> {
                                rapidTimeoutStreak = 0
                                val n = readRes.bytesRead
                                if (n > 0 && !_paused.value) {
                                    val chunk = String(buf, 0, n, Charsets.UTF_8)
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
                            }
                            SerialReadStatus.TIMEOUT -> {
                                // On Android UsbDeviceConnection.bulkTransfer, -1 with an attached
                                // device simply means idle timeout (no serial bytes within 150ms).
                                if (!conn.isOpen() || !usbGateway.isDeviceAttached(deviceId)) {
                                    disconnectReason = "USB device detached"
                                    break
                                }
                                if (readRes.bytesRead < 0 && elapsed < 10L) {
                                    rapidTimeoutStreak++
                                    if (rapidTimeoutStreak >= 15) {
                                        disconnectReason = "USB link lost (repeated fast I/O failures)"
                                        break
                                    }
                                    delay(10)
                                } else {
                                    rapidTimeoutStreak = 0
                                }
                            }
                            SerialReadStatus.ERROR_OR_CLOSED -> {
                                disconnectReason = if (!usbGateway.isDeviceAttached(deviceId)) {
                                    "USB device detached"
                                } else {
                                    "USB I/O closed"
                                }
                                break
                            }
                        }
                    }
                } catch (ce: CancellationException) {
                    throw ce
                } catch (t: Throwable) {
                    disconnectReason = "USB I/O error: ${t.message}"
                    appendMessage(SerialMessage(System.currentTimeMillis(), "[USB I/O ERROR] ${t.message}", isSystemNotice = true))
                } finally {
                    if (lineBuffer.isNotEmpty()) {
                        appendMessage(SerialMessage(System.currentTimeMillis(), lineBuffer.toString()))
                    }
                    disconnectInternal(expectedGeneration = newGen, reason = disconnectReason)
                }
            }
        }
    }

    fun sendText(text: String, appendNewline: Boolean, scope: CoroutineScope? = null) {
        val conn = synchronized(connectionLock) { activeConnection } ?: return
        val gen = synchronized(connectionLock) { activeGeneration }
        val payload = if (appendNewline) "$text\r\n" else text
        val runner: () -> Unit = {
            runCatching {
                conn.write(payload.toByteArray(Charsets.UTF_8))
                appendMessage(SerialMessage(System.currentTimeMillis(), "> $text", isOutgoing = true))
            }.onFailure { err ->
                appendMessage(SerialMessage(System.currentTimeMillis(), "[TX ERROR] ${err.message}", isSystemNotice = true))
                disconnectInternal(expectedGeneration = gen, reason = "USB write failed")
            }
        }
        if (scope != null) {
            scope.launch(Dispatchers.IO) { runner() }
        } else {
            runner()
        }
    }

    fun setBaudRate(baudRate: Int, scope: CoroutineScope? = null) {
        val conn = synchronized(connectionLock) { activeConnection } ?: return
        val applyBaud: () -> Unit = {
            runCatching {
                conn.configurePort(baudRate)
                _statusMessage.value = "Connected @ $baudRate baud (${conn.driverKind.label})"
                appendMessage(SerialMessage(System.currentTimeMillis(), "[BAUD] Switched to $baudRate", isSystemNotice = true))
            }.onFailure { err ->
                appendMessage(SerialMessage(System.currentTimeMillis(), "[BAUD ERROR] ${err.message}", isSystemNotice = true))
            }
        }
        if (scope != null) {
            scope.launch(Dispatchers.IO) { applyBaud() }
        } else {
            applyBaud()
        }
    }

    fun togglePause() {
        _paused.value = !_paused.value
    }

    fun clearOutput() {
        _messages.value = emptyList()
    }

    fun disconnect(reason: String = "Disconnected") {
        val targetGen = synchronized(connectionLock) {
            pendingConnectRequest = null
            activeGeneration
        }
        disconnectInternal(expectedGeneration = targetGen, reason = reason)
    }

    private fun disconnectInternal(expectedGeneration: Long, reason: String) {
        val jobToCancel: Job?
        val connToClose: SerialTransport?
        val wasConnected: Boolean
        synchronized(connectionLock) {
            if (activeGeneration != expectedGeneration) return
            generationCounter.incrementAndGet()
            activeGeneration = generationCounter.get()
            wasConnected = _connected.value
            _connected.value = false
            jobToCancel = readerJob
            readerJob = null
            connToClose = activeConnection
            activeConnection = null
            activeDeviceId = null
            _statusMessage.value = reason
        }
        jobToCancel?.cancel()
        runCatching { connToClose?.close() }
        if (wasConnected) {
            appendMessage(SerialMessage(System.currentTimeMillis(), "[$reason]", isSystemNotice = true))
        }
    }

    private fun appendMessage(msg: SerialMessage) {
        synchronized(_messages) {
            val current = _messages.value
            val trimmed = if (current.size >= 800) current.drop(current.size - 799) else current
            _messages.value = trimmed + msg
        }
    }
}
