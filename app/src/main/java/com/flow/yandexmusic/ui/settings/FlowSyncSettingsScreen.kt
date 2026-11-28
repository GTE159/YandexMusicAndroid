package com.flow.yandexmusic.ui.settings

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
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
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.sync.A2dpControlStatus
import com.flow.yandexmusic.sync.AndroidBluetoothHandoffManager
import com.flow.yandexmusic.sync.DiscoveredFlowSyncPeer
import com.flow.yandexmusic.sync.FlowSyncCoordinator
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

@Composable
fun FlowSyncSettingsScreen(
    flowSyncCoordinator: FlowSyncCoordinator,
    bluetoothHandoffManager: AndroidBluetoothHandoffManager,
    settingsDataStore: SettingsDataStore,
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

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

    var pinTargetPeer by remember { mutableStateOf<DiscoveredFlowSyncPeer?>(null) }

    val btPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        bluetoothHandoffManager.refreshPermissionStatus()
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

                val statusText = when (val st = transportState) {
                    FlowSyncTransportState.Stopped -> "Не подключено"
                    FlowSyncTransportState.Connecting -> "Подключение к Mac…"
                    is FlowSyncTransportState.Pairing -> "Сопряжение с ${st.peerName}…"
                    is FlowSyncTransportState.Connected ->
                        "Подключено к ${st.peerName} · RTT ${rttMs.roundToInt()} мс"
                    is FlowSyncTransportState.Reconnecting ->
                        "Переподключение (попытка ${st.attempt})…"
                    is FlowSyncTransportState.Failed -> "Ошибка: ${st.reason}"
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text("Статус соединения", fontSize = 12.sp, color = palette.fg60)
                        Text(
                            text = statusText,
                            fontSize = 13.sp,
                            fontFamily = FontFamily.Monospace,
                            fontWeight = FontWeight.SemiBold,
                            color = if (connectedPeer != null) palette.accent else palette.fg
                        )
                    }
                    if (connectedPeer != null) {
                        OutlinedButton(
                            onClick = { flowSyncCoordinator.disconnectPeer() },
                            shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Filled.LinkOff, null, modifier = Modifier.size(14.dp), tint = FlowDesignTokens.HeartRed)
                            Spacer(modifier = Modifier.width(5.dp))
                            Text("Откл.", fontSize = 12.sp, color = FlowDesignTokens.HeartRed)
                        }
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
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = peer.displayName,
                        fontSize = 14.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = if (peer.accountMismatch) {
                            "Другой аккаунт Яндекса — синк запрещён"
                        } else {
                            "${peer.host}:${peer.port}" + if (isPaired) " · Сопряжён" else ""
                        },
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (peer.accountMismatch) FlowDesignTokens.HeartRed else palette.fg60
                    )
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
                            Text("Подкл.", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    } else {
                        OutlinedButton(
                            onClick = { pinTargetPeer = peer },
                            shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Text("PIN", fontSize = 12.sp, color = palette.accent, fontWeight = FontWeight.SemiBold)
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
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(record.peerName, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, color = palette.fg)
                                Text(
                                    text = record.peerMacAddress?.let { "MAC $it" } ?: "WoL MAC не указан",
                                    fontSize = 11.5.sp,
                                    fontFamily = FontFamily.Monospace,
                                    color = palette.fg60
                                )
                            }
                            if (!record.peerMacAddress.isNullOrBlank()) {
                                OutlinedButton(
                                    onClick = { flowSyncCoordinator.wakeMac(record.peerMacAddress) },
                                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 5.dp)
                                ) {
                                    Icon(Icons.Filled.PowerSettingsNew, null, modifier = Modifier.size(14.dp), tint = palette.accent)
                                    Spacer(modifier = Modifier.width(4.dp))
                                    Text("WoL", fontSize = 11.5.sp, color = palette.fg)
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
