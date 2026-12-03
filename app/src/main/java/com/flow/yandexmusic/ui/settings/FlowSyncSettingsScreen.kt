package com.flow.yandexmusic.ui.settings

import android.Manifest
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.LinkOff
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WarningAmber
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.sync.A2dpControlStatus
import com.flow.yandexmusic.sync.AndroidBluetoothHandoffManager
import com.flow.yandexmusic.sync.DiscoveredFlowSyncPeer
import com.flow.yandexmusic.sync.FlowSyncChannelKind
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.sync.FlowSyncTransportMode
import com.flow.yandexmusic.sync.FlowSyncTransportState
import com.flow.yandexmusic.sync.HeadphoneMode
import com.flow.yandexmusic.ui.components.FlowPillChip
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowSyncPinPairingDialog
import com.flow.yandexmusic.ui.components.FlowSyncStatusBanner
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun FlowSyncSettingsScreen(
    flowSyncCoordinator: FlowSyncCoordinator,
    bluetoothHandoffManager: AndroidBluetoothHandoffManager,
    settingsDataStore: SettingsDataStore,
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var isIgnoringBatteryOpt by remember {
        mutableStateOf(
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                ?.isIgnoringBatteryOptimizations(context.packageName) == true
        )
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                isIgnoringBatteryOpt = (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)
                    ?.isIgnoringBatteryOptimizations(context.packageName) == true
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val settings by settingsDataStore.settingsFlow.collectAsStateWithLifecycle(initialValue = FlowUserSettings())
    val transportState by flowSyncCoordinator.transportState.collectAsStateWithLifecycle()
    val connectedPeer by flowSyncCoordinator.connectedPeer.collectAsStateWithLifecycle()
    val discoveredPeers by flowSyncCoordinator.discoveredPeers.collectAsStateWithLifecycle()
    val isDiscovering by flowSyncCoordinator.isDiscovering.collectAsStateWithLifecycle()
    val discoveryError by flowSyncCoordinator.discoveryError.collectAsStateWithLifecycle()
    val pairedPeers by flowSyncCoordinator.pairedPeers.collectAsStateWithLifecycle()
    val rttMs by flowSyncCoordinator.rttMs.collectAsStateWithLifecycle()
    val lastError by flowSyncCoordinator.lastErrorMessage.collectAsStateWithLifecycle()
    val a2dpStatus by flowSyncCoordinator.a2dpStatus.collectAsStateWithLifecycle()
    val activeChannel by flowSyncCoordinator.activeChannel.collectAsStateWithLifecycle()
    val connectionDetails by flowSyncCoordinator.connectionDetails.collectAsStateWithLifecycle()
    val hasBlePermissions by flowSyncCoordinator.hasBlePermissions.collectAsStateWithLifecycle()

    var pinTargetPeer by remember { mutableStateOf<DiscoveredFlowSyncPeer?>(null) }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        bluetoothHandoffManager.refreshPermissionStatus()
        flowSyncCoordinator.refreshBlePermissionStatus()
    }

    val blePermissionsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        bluetoothHandoffManager.refreshPermissionStatus()
        flowSyncCoordinator.refreshBlePermissionStatus()
        if (settings.flowSyncEnabled) {
            flowSyncCoordinator.startDiscovery()
        }
    }

    val phonePermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { /* CallStateMonitor uses AudioManager fallback automatically if denied */ }

    DisposableEffect(settings.flowSyncEnabled) {
        if (settings.flowSyncEnabled) {
            flowSyncCoordinator.startDiscovery()
        }
        onDispose {
            flowSyncCoordinator.stopDiscovery()
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg),
        contentPadding = PaddingValues(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            FlowScreenHeader(
                title = "FlowSync",
                subtitle = "Бесшовный handoff и пульт Mac ↔ Android",
                onBack = onBack,
                actions = {
                    IconButton(
                        onClick = { flowSyncCoordinator.startDiscovery() },
                        enabled = settings.flowSyncEnabled
                    ) {
                        if (isDiscovering) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = palette.accent
                            )
                        } else {
                            Icon(Icons.Filled.Refresh, contentDescription = "Обновить поиск", tint = palette.fg80)
                        }
                    }
                }
            )
        }

        item {
            Box(modifier = Modifier.padding(horizontal = 16.dp)) {
                FlowSyncStatusBanner(flowSyncCoordinator = flowSyncCoordinator)
            }
        }

        // Master status card
        item {
            SyncCard {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Включить FlowSync", fontSize = 15.sp, fontWeight = FontWeight.SemiBold, color = palette.fg)
                        Text(
                            "Обнаружение Mac по локальному Wi-Fi (mDNS) и быстрая передача воспроизведения",
                            fontSize = 12.sp,
                            color = palette.fg60
                        )
                    }
                    Switch(
                        checked = settings.flowSyncEnabled,
                        onCheckedChange = { enabled ->
                            scope.launch { settingsDataStore.setFlowSyncEnabled(enabled) }
                        },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = palette.accent,
                            checkedThumbColor = palette.onAccent
                        )
                    )
                }

                HorizontalDivider(color = palette.border)

                val bleConnecting = connectionDetails.bleState is FlowSyncTransportState.Connecting
                val bleReconnecting = connectionDetails.bleState is FlowSyncTransportState.Reconnecting
                val lanConnecting = connectionDetails.lanState is FlowSyncTransportState.Connecting
                val statusText = when {
                    connectedPeer != null -> connectedPeer!!.peerName
                    transportState is FlowSyncTransportState.Pairing ->
                        "Сопряжение с ${(transportState as FlowSyncTransportState.Pairing).peerName}…"
                    bleConnecting && !lanConnecting -> "Подключение к Mac по Bluetooth LE…"
                    bleReconnecting && !lanConnecting -> "Поиск Mac по Bluetooth LE…"
                    lanConnecting -> "Подключение по Wi-Fi…"
                    transportState is FlowSyncTransportState.Reconnecting ->
                        "Переподключение (попытка ${(transportState as FlowSyncTransportState.Reconnecting).attempt})…"
                    transportState is FlowSyncTransportState.Failed ->
                        "Ошибка: ${(transportState as FlowSyncTransportState.Failed).reason}"
                    else -> "Не подключено"
                }

                val channelDetailSubtitle = when {
                    connectedPeer != null && activeChannel == FlowSyncChannelKind.LAN ->
                        connectionDetails.lanEndpointDisplay ?: "Wi-Fi LAN"
                    connectedPeer != null && activeChannel == FlowSyncChannelKind.BLE ->
                        connectionDetails.bleAddressDisplay?.let { "BLE · Direct GATT ($it)" } ?: "BLE · Direct GATT"
                    else -> null
                }

                Column(
                    modifier = Modifier.fillMaxWidth(),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        Text("Активное подключение", fontSize = 12.sp, color = palette.fg60)
                        FlowRow(
                            verticalArrangement = Arrangement.spacedBy(6.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(
                                text = statusText,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (connectedPeer != null) palette.accent else palette.fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (connectedPeer != null && activeChannel != FlowSyncChannelKind.NONE) {
                                val isBle = activeChannel == FlowSyncChannelKind.BLE
                                val badgeColor = if (isBle) Color(0xFF4C8DFF) else Color(0xFF2EC47A)
                                val rttSuffix = if (rttMs > 0.0) " · ${rttMs.roundToInt()} мс" else ""
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                        .background(badgeColor.copy(alpha = 0.14f))
                                        .padding(horizontal = 8.dp, vertical = 3.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isBle) Icons.Filled.Bluetooth else Icons.Filled.Wifi,
                                        contentDescription = null,
                                        tint = badgeColor,
                                        modifier = Modifier.size(11.dp)
                                    )
                                    Text(
                                        text = (if (isBle) "Bluetooth LE" else "Wi-Fi LAN") + rttSuffix,
                                        fontSize = 10.5.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = badgeColor,
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                        }
                        if (channelDetailSubtitle != null) {
                            Text(
                                text = channelDetailSubtitle,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = palette.fg60,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }

                    val showReconnect = settings.flowSyncTransportMode == FlowSyncTransportMode.AUTO &&
                        settings.flowSyncEnabled &&
                        (connectedPeer != null || pairedPeers.isNotEmpty())
                    if (showReconnect || connectedPeer != null) {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            if (showReconnect) {
                                OutlinedButton(
                                    onClick = { flowSyncCoordinator.reconnectOrProbe() },
                                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Filled.Refresh, null, modifier = Modifier.size(14.dp), tint = palette.accent)
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text("Переподключить", fontSize = 11.5.sp, color = palette.fg, maxLines = 1, softWrap = false)
                                }
                            }
                            if (connectedPeer != null) {
                                OutlinedButton(
                                    onClick = { flowSyncCoordinator.disconnectPeer() },
                                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                                ) {
                                    Icon(Icons.Filled.LinkOff, null, modifier = Modifier.size(14.dp), tint = FlowDesignTokens.HeartRed)
                                    Spacer(modifier = Modifier.width(5.dp))
                                    Text("Откл.", fontSize = 12.sp, color = FlowDesignTokens.HeartRed, maxLines = 1, softWrap = false)
                                }
                            }
                        }
                    }
                }

                if (settings.flowSyncTransportMode != FlowSyncTransportMode.LAN_ONLY && !hasBlePermissions) {
                    HorizontalDivider(color = palette.border)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Icon(Icons.Filled.Bluetooth, null, tint = palette.accent, modifier = Modifier.size(18.dp))
                        Text(
                            text = "Для работы FlowSync по Bluetooth LE без Wi-Fi требуется разрешение Bluetooth",
                            fontSize = 12.sp,
                            color = palette.fg60,
                            modifier = Modifier.weight(1f)
                        )
                        OutlinedButton(
                            onClick = {
                                val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                    arrayOf(
                                        Manifest.permission.BLUETOOTH_SCAN,
                                        Manifest.permission.BLUETOOTH_CONNECT
                                    )
                                } else {
                                    arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
                                }
                                blePermissionsLauncher.launch(perms)
                            },
                            shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text("Разрешить Bluetooth", fontSize = 11.5.sp, color = palette.accent)
                        }
                    }
                }

                HorizontalDivider(color = palette.border)

                Text("Режим транспорта", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.fg)
                FlowSyncTransportMode.entries.forEach { mode ->
                    val active = settings.flowSyncTransportMode == mode
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) palette.surfaceHigh else palette.surfaceComponent)
                            .border(
                                width = if (active) 1.dp else 0.5.dp,
                                color = if (active) palette.accent else palette.border,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable {
                                scope.launch { settingsDataStore.setFlowSyncTransportMode(mode) }
                            }
                            .padding(horizontal = 12.dp, vertical = 9.dp),
                        verticalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(mode.title, fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.fg)
                            if (active) {
                                Icon(Icons.Filled.Check, null, tint = palette.accent, modifier = Modifier.size(16.dp))
                            }
                        }
                        Text(mode.subtitle, fontSize = 11.5.sp, color = palette.fg60)
                    }
                }

                if (!lastError.isNullOrBlank()) {
                    Text(
                        text = lastError.orEmpty(),
                        fontSize = 12.sp,
                        color = FlowDesignTokens.HeartRed
                    )
                }
            }
        }

        // Discovered Macs in LAN
        item {
            SyncCard(title = "Найденные Mac в сети") {
                if (!settings.flowSyncEnabled) {
                    Text("Включите FlowSync для поиска устройств", fontSize = 12.5.sp, color = palette.fg60)
                } else if (discoveredPeers.isEmpty()) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        if (isDiscovering) {
                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = palette.accent)
                        }
                        Text(
                            text = discoveryError ?: if (isDiscovering) {
                                "Ищем flow~ на Mac в локальной Wi-Fi сети…"
                            } else {
                                "Устройства не найдены. Убедитесь, что Mac и телефон в одном Wi-Fi."
                            },
                            fontSize = 12.5.sp,
                            color = palette.fg60
                        )
                    }
                }
            }
        }

        items(discoveredPeers, key = { it.serviceName }) { peer ->
            val isPaired = pairedPeers.any { it.peerDeviceId == peer.deviceId }
            val isConnected = connectedPeer?.peerId == peer.deviceId
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surface)
                    .border(
                        width = if (isConnected) 1.25.dp else 0.75.dp,
                        color = if (isConnected) palette.accent else palette.border,
                        shape = RoundedCornerShape(16.dp)
                    )
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(40.dp)
                        .clip(CircleShape)
                        .background(palette.surfaceComponent),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (peer.accountMismatch) Icons.Filled.WarningAmber else Icons.Filled.LaptopMac,
                        contentDescription = peer.displayName,
                        tint = when {
                            peer.accountMismatch -> FlowDesignTokens.HeartRed
                            isConnected -> palette.accent
                            else -> palette.fg80
                        },
                        modifier = Modifier.size(20.dp)
                    )
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Text(
                        text = peer.displayName,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    if (peer.accountMismatch) {
                        Text(
                            text = "Другой аккаунт Яндекса — синк запрещён",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = FlowDesignTokens.HeartRed
                        )
                    } else {
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                            itemVerticalAlignment = Alignment.CenterVertically
                        ) {
                            if (peer.availableViaLan) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                        .background(Color(0xFF2EC47A).copy(alpha = 0.14f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(Icons.Filled.Wifi, null, tint = Color(0xFF2EC47A), modifier = Modifier.size(10.dp))
                                    Text(
                                        text = if (peer.host.isNotBlank()) "Wi-Fi (${peer.host})" else "Wi-Fi",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF2EC47A),
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            if (peer.availableViaBle) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                        .background(Color(0xFF4C8DFF).copy(alpha = 0.14f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(Icons.Filled.Bluetooth, null, tint = Color(0xFF4C8DFF), modifier = Modifier.size(10.dp))
                                    Text(
                                        text = "BLE",
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.SemiBold,
                                        color = Color(0xFF4C8DFF),
                                        maxLines = 1,
                                        softWrap = false
                                    )
                                }
                            }
                            if (isPaired) {
                                Text(
                                    text = "Сопряжён",
                                    fontSize = 10.5.sp,
                                    color = palette.fg60,
                                    maxLines = 1,
                                    softWrap = false
                                )
                            }
                        }
                    }
                }
                if (!peer.accountMismatch) {
                    if (isConnected) {
                        FlowPillChip(
                            label = "Подключён",
                            selected = true,
                            onClick = {}
                        )
                    } else if (isPaired) {
                        Button(
                            onClick = { flowSyncCoordinator.connectToPeer(peer) },
                            shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            colors = ButtonDefaults.buttonColors(
                                containerColor = palette.accent,
                                contentColor = palette.onAccent
                            )
                        ) {
                            Text("Подкл.", fontSize = 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { pinTargetPeer = peer },
                            shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("PIN", fontSize = 12.sp, color = palette.accent, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                        }
                    }
                }
            }
        }

        // Paired Peers (Wake-on-LAN & Unpair)
        if (pairedPeers.isNotEmpty()) {
            item {
                SyncCard(title = "Сопряжённые Mac") {
                    pairedPeers.forEachIndexed { idx, record ->
                        if (idx > 0) HorizontalDivider(color = palette.border)
                        val isPeerConnected = connectedPeer?.peerId == record.peerDeviceId
                        val discoveredMatch = discoveredPeers.firstOrNull { it.deviceId == record.peerDeviceId }
                        val peerStatusText = when {
                            isPeerConnected && activeChannel == FlowSyncChannelKind.BLE -> "Подключено · BLE"
                            isPeerConnected && activeChannel == FlowSyncChannelKind.LAN -> "Подключено · Wi-Fi"
                            isPeerConnected -> "Подключено"
                            discoveredMatch?.availableViaBle == true -> "Доступно по BLE"
                            discoveredMatch?.availableViaLan == true -> "Доступно по Wi-Fi"
                            else -> "Не в сети"
                        }
                        val peerStatusColor = when {
                            isPeerConnected && activeChannel == FlowSyncChannelKind.BLE -> Color(0xFF4C8DFF)
                            isPeerConnected -> Color(0xFF2EC47A)
                            discoveredMatch != null -> palette.accent
                            else -> palette.fg60
                        }
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = record.peerName,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.fg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = peerStatusText,
                                    fontSize = 11.5.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = peerStatusColor,
                                    maxLines = 1,
                                    softWrap = false
                                )
                                Text(
                                    text = record.peerMacAddress?.let { "MAC $it" } ?: "WoL MAC не указан",
                                    fontSize = 11.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.fg60,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            FlowRow(
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                                verticalArrangement = Arrangement.spacedBy(6.dp),
                                itemVerticalAlignment = Alignment.CenterVertically
                            ) {
                                if (isPeerConnected) {
                                    OutlinedButton(
                                        onClick = { flowSyncCoordinator.disconnectPeer() },
                                        shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp)
                                    ) {
                                        Text("Откл.", fontSize = 11.5.sp, color = FlowDesignTokens.HeartRed, maxLines = 1, softWrap = false)
                                    }
                                } else {
                                    Button(
                                        onClick = { flowSyncCoordinator.connectToPairedPeer(record) },
                                        shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 5.dp),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = palette.accent,
                                            contentColor = palette.onAccent
                                        )
                                    ) {
                                        Text("Подключиться", fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, softWrap = false)
                                    }
                                }
                                if (!record.peerMacAddress.isNullOrBlank()) {
                                    OutlinedButton(
                                        onClick = { flowSyncCoordinator.wakeMac(record.peerMacAddress) },
                                        shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                        contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                                    ) {
                                        Icon(Icons.Filled.PowerSettingsNew, null, modifier = Modifier.size(14.dp), tint = palette.accent)
                                        Spacer(modifier = Modifier.width(4.dp))
                                        Text("WoL", fontSize = 11.5.sp, color = palette.fg, maxLines = 1, softWrap = false)
                                    }
                                }
                                IconButton(
                                    onClick = { flowSyncCoordinator.unpairPeer(record.peerDeviceId) },
                                    modifier = Modifier.size(34.dp)
                                ) {
                                    Icon(Icons.Filled.DeleteOutline, contentDescription = "Удалить", tint = FlowDesignTokens.HeartRed, modifier = Modifier.size(18.dp))
                                }
                            }
                        }
                    }
                }
            }
        }

        // Headphone & Bluetooth Policy Card
        item {
            SyncCard(title = "Bluetooth-наушники и звонки") {
                HeadphoneMode.entries.forEach { mode ->
                    val active = settings.flowSyncHeadphoneMode == mode
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(if (active) palette.surfaceHigh else palette.surfaceComponent)
                            .border(
                                width = if (active) 1.dp else 0.5.dp,
                                color = if (active) palette.accent else palette.border,
                                shape = RoundedCornerShape(12.dp)
                            )
                            .clickable {
                                scope.launch { settingsDataStore.setFlowSyncHeadphoneMode(mode) }
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Text(mode.title, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold, color = palette.fg)
                            if (active) {
                                Icon(Icons.Filled.Check, null, tint = palette.accent, modifier = Modifier.size(16.dp))
                            }
                        }
                        Text(mode.subtitle, fontSize = 11.5.sp, color = palette.fg60)
                    }
                }

                HorizontalDivider(color = palette.border)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(Icons.Filled.Bluetooth, null, tint = palette.accent, modifier = Modifier.size(18.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Статус A2DP-управления", fontSize = 12.sp, color = palette.fg60)
                        Text(a2dpStatus.label, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, color = palette.fg)
                    }
                    if (a2dpStatus == A2dpControlStatus.PERMISSION_REQUIRED &&
                        Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
                    ) {
                        OutlinedButton(
                            onClick = { btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                            shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                            contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                        ) {
                            Text("Разрешить", fontSize = 11.5.sp, color = palette.accent)
                        }
                    }
                }

                HorizontalDivider(color = palette.border)

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                        Text("Пауза Mac при звонке", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.fg)
                        Text(
                            "Ставит Mac на паузу при входящем звонке и предлагает вернуть музыку после завершения",
                            fontSize = 11.5.sp,
                            color = palette.fg40
                        )
                    }
                    Switch(
                        checked = settings.flowSyncPauseMacOnCall,
                        onCheckedChange = { enabled ->
                            scope.launch { settingsDataStore.setFlowSyncPauseMacOnCall(enabled) }
                            if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                                phonePermissionLauncher.launch(Manifest.permission.READ_PHONE_STATE)
                            }
                        },
                        colors = SwitchDefaults.colors(
                            checkedTrackColor = palette.accent,
                            checkedThumbColor = palette.onAccent
                        )
                    )
                }
            }
        }

        // Background Battery Optimization Card (for Vivo / Xiaomi / Samsung)
        item {
            SyncCard(title = "Фоновая работа и энергосбережение") {
                Text(
                    text = if (isIgnoringBatteryOpt) {
                        "Оптимизация батареи отключена — фоновая связь с Mac и переключение треков при выключенном экране работают без ограничений."
                    } else {
                        "Прошивки Android (Vivo, Xiaomi, Samsung и др.) могут разрывать связь с Mac и тормозить смену треков при выключенном экране. Разрешите работу без ограничений."
                    },
                    fontSize = 12.sp,
                    color = palette.fg60
                )
                if (isIgnoringBatteryOpt) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Check,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(16.dp)
                        )
                        Text(
                            text = "Работа в фоне без ограничений разрешена",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.accent
                        )
                    }
                } else {
                    OutlinedButton(
                        onClick = {
                            runCatching {
                                context.startActivity(
                                    Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                                )
                            }.onFailure {
                                runCatching {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.fromParts("package", context.packageName, null)
                                        )
                                    )
                                }
                            }
                        },
                        shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.PowerSettingsNew,
                            contentDescription = null,
                            modifier = Modifier.size(15.dp),
                            tint = palette.accent
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            text = "Разрешить работу в фоне без ограничений",
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.fg
                        )
                    }
                }
            }
        }
    }

    pinTargetPeer?.let { target ->
        FlowSyncPinPairingDialog(
            peerName = target.displayName,
            onDismiss = { pinTargetPeer = null },
            onConfirmPin = { pin ->
                pinTargetPeer = null
                flowSyncCoordinator.pairWithPeer(target, pin)
            }
        )
    }
}

@Composable
private fun SyncCard(
    title: String? = null,
    content: @Composable () -> Unit
) {
    val palette = FlowTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp)
            .clip(RoundedCornerShape(18.dp))
            .background(palette.surface)
            .border(0.75.dp, palette.border, RoundedCornerShape(18.dp))
            .padding(16.dp),
        verticalArrangement = Arrangement.spacedBy(11.dp)
    ) {
        if (!title.isNullOrBlank()) {
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Bold,
                color = palette.fg
            )
        }
        content()
    }
}
