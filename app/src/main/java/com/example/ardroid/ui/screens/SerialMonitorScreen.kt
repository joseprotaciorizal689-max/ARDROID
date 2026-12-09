package com.example.ardroid.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.ClearAll
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.ardroid.core.model.SerialMessage
import com.example.ardroid.core.model.UsbDeviceEntry
import com.example.ardroid.storage.IdeSettings
import com.example.ui.theme.MonoFontFamily
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun SerialMonitorScreen(
    usbDevices: List<UsbDeviceEntry>,
    selectedDeviceId: Int?,
    isConnected: Boolean,
    isPaused: Boolean,
    statusMessage: String?,
    messages: List<SerialMessage>,
    settings: IdeSettings,
    onRefreshDevices: () -> Unit,
    onSelectDevice: (Int) -> Unit,
    onRequestPermission: (Int) -> Unit,
    onConnect: (Int) -> Unit,
    onDisconnect: () -> Unit,
    onTogglePause: () -> Unit,
    onClear: () -> Unit,
    onSendText: (String) -> Unit,
    onSetBaudRate: (Int) -> Unit,
    onToggleTimestamps: (Boolean) -> Unit,
    onToggleAutoScroll: (Boolean) -> Unit,
    onToggleNewline: (Boolean) -> Unit,
) {
    val baudRates = listOf(9600, 19200, 38400, 57600, 115200, 230400, 460800, 921600)
    var showBaudMenu by remember { mutableStateOf(false) }
    var txInput by remember { mutableStateOf("") }
    val listState = rememberLazyListState()
    val timeFormatter = remember { SimpleDateFormat("HH:mm:ss.SSS", Locale.US) }

    LaunchedEffect(messages.size, settings.serialAutoScroll) {
        if (settings.serialAutoScroll && messages.isNotEmpty()) {
            listState.animateScrollToItem(messages.lastIndex)
        }
    }

    val selectedDevice = usbDevices.firstOrNull { it.deviceId == selectedDeviceId } ?: usbDevices.firstOrNull()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp),
    ) {
        Spacer(Modifier.height(12.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Serial Monitor", style = MaterialTheme.typography.headlineMedium)
                Text(
                    statusMessage ?: "Disconnected",
                    style = MaterialTheme.typography.bodySmall,
                    color = if (isConnected) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                IconButton(onClick = onRefreshDevices, modifier = Modifier.testTag("serial_refresh_button")) {
                    Icon(Icons.Default.Refresh, contentDescription = "Scan USB devices")
                }
                if (isConnected) {
                    OutlinedButton(onClick = onDisconnect, modifier = Modifier.testTag("serial_disconnect_button")) {
                        Text("Disconnect")
                    }
                } else {
                    val needsPermission = selectedDevice != null && !selectedDevice.hasPermission
                    Button(
                        onClick = { onConnect(settings.serialBaudRate) },
                        enabled = usbDevices.isNotEmpty(),
                        modifier = Modifier.testTag("serial_connect_button"),
                    ) {
                        Text(if (needsPermission) "Grant & Connect" else "Connect")
                    }
                }
            }
        }

        Spacer(Modifier.height(8.dp))

        // USB Device Selector Row
        if (usbDevices.isEmpty()) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Icon(Icons.Default.Usb, contentDescription = null, tint = MaterialTheme.colorScheme.primary)
                    Text(
                        "No USB OTG serial devices detected. Connect an Arduino, ESP32, or Pico via USB OTG adapter and tap Refresh.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                }
            }
        } else {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                usbDevices.forEach { dev ->
                    val selected = dev.deviceId == (selectedDevice?.deviceId)
                    val vidHex = dev.vendorId.toString(16).padStart(4, '0').uppercase()
                    val pidHex = dev.productId.toString(16).padStart(4, '0').uppercase()
                    FilterChip(
                        selected = selected,
                        onClick = {
                            onSelectDevice(dev.deviceId)
                            if (!dev.hasPermission) onRequestPermission(dev.deviceId)
                        },
                        label = {
                            Text(
                                "${dev.productName} (${dev.driverKind.label} $vidHex:$pidHex)" +
                                    if (!dev.hasPermission) " [Tap to Grant]" else "",
                            )
                        },
                    )
                }
            }
        }

        Spacer(Modifier.height(6.dp))

        // Controls Strip: Baud, Pause, AutoScroll, Timestamps, Clear
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            androidx.compose.foundation.layout.Box {
                OutlinedButton(onClick = { showBaudMenu = true }) {
                    Text("${settings.serialBaudRate} baud")
                }
                DropdownMenu(expanded = showBaudMenu, onDismissRequest = { showBaudMenu = false }) {
                    baudRates.forEach { b ->
                        DropdownMenuItem(
                            text = { Text("$b baud") },
                            onClick = {
                                onSetBaudRate(b)
                                showBaudMenu = false
                            },
                        )
                    }
                }
            }
            FilterChip(
                selected = isPaused,
                onClick = onTogglePause,
                label = { Text(if (isPaused) "Paused" else "Pause") },
                leadingIcon = {
                    Icon(if (isPaused) Icons.Default.PlayArrow else Icons.Default.Pause, contentDescription = null, modifier = Modifier.size(16.dp))
                },
            )
            FilterChip(
                selected = settings.serialAutoScroll,
                onClick = { onToggleAutoScroll(!settings.serialAutoScroll) },
                label = { Text("Auto-scroll") },
            )
            FilterChip(
                selected = settings.serialShowTimestamps,
                onClick = { onToggleTimestamps(!settings.serialShowTimestamps) },
                label = { Text("Timestamps") },
            )
            IconButton(onClick = onClear) {
                Icon(Icons.Default.ClearAll, contentDescription = "Clear serial output")
            }
        }

        Spacer(Modifier.height(6.dp))

        // Serial Output Terminal
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f), MaterialTheme.shapes.medium)
                .padding(10.dp)
                .testTag("serial_output_list"),
        ) {
            items(messages) { msg ->
                val prefix = if (settings.serialShowTimestamps) {
                    "[${timeFormatter.format(Date(msg.timestampMs))}] "
                } else ""
                val textColor = when {
                    msg.isSystemNotice -> MaterialTheme.colorScheme.tertiary
                    msg.isOutgoing -> MaterialTheme.colorScheme.primary
                    else -> MaterialTheme.colorScheme.onSurface
                }
                Text(
                    text = "$prefix${msg.text}",
                    fontFamily = MonoFontFamily,
                    fontSize = settings.serialFontSizeSp.sp,
                    color = textColor,
                )
            }
        }

        Spacer(Modifier.height(8.dp))

        // TX Send Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedTextField(
                value = txInput,
                onValueChange = { txInput = it },
                placeholder = { Text("Send command to board...") },
                singleLine = true,
                modifier = Modifier.weight(1f).testTag("serial_tx_input"),
            )
            FilterChip(
                selected = settings.serialSendNewline,
                onClick = { onToggleNewline(!settings.serialSendNewline) },
                label = { Text("\\n") },
            )
            Button(
                onClick = {
                    if (txInput.isNotEmpty()) {
                        onSendText(txInput)
                        txInput = ""
                    }
                },
                enabled = isConnected && txInput.isNotEmpty(),
                modifier = Modifier.testTag("serial_send_button"),
            ) {
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = "Send Serial")
            }
        }
    }
}
