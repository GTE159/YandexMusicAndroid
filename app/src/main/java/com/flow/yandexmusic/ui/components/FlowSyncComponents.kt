package com.flow.yandexmusic.ui.components

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.content.Intent
import android.os.Build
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
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.VolumeUp
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothAudio
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Smartphone
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.SyncAlt
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.audio.output.AndroidAudioDeviceManager
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.sync.AudioTransportKindDTO
import com.flow.yandexmusic.sync.FlowSyncChannelKind
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.sync.FlowSyncHandoffState
import com.flow.yandexmusic.sync.HeadphoneMode
import com.flow.yandexmusic.sync.SharedAudioDeviceDTO
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/**
 * Compact techno-minimalist output pill (`Этот телефон` / `Mac` / `Передача…`).
 */
@Composable
fun FlowSyncOutputBadgePill(
    flowSyncCoordinator: FlowSyncCoordinator,
    playbackController: PlaybackController,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    showBorder: Boolean = true
) {
    val palette = FlowTheme.palette
    val isRemote by playbackController.isRemoteControlledFlow.collectAsStateWithLifecycle()
    val connectedPeer by flowSyncCoordinator.connectedPeer.collectAsStateWithLifecycle()
    val handoffState by flowSyncCoordinator.handoffState.collectAsStateWithLifecycle()
    val remoteOutput by playbackController.remoteOutputInfo.collectAsStateWithLifecycle()

    val isTransferring = handoffState.isInProgress
    val activeHighlight = isRemote || isTransferring

    val icon: ImageVector = when {
        isRemote && remoteOutput?.transport == AudioTransportKindDTO.BLUETOOTH -> Icons.Filled.Headphones
        isRemote -> Icons.Filled.LaptopMac
        connectedPeer != null -> Icons.Filled.Smartphone
        else -> Icons.Filled.SyncAlt
    }

    val label = when {
        handoffState is FlowSyncHandoffState.WakingMac -> "Будим Mac…"
        isTransferring -> "Передача…"
        isRemote -> {
            val peerName = connectedPeer?.peerName ?: "Mac"
            val out = remoteOutput?.deviceName
            if (!compact && !out.isNullOrBlank()) "$peerName · $out" else peerName
        }
        compact -> if (connectedPeer != null) "Телефон" else "FlowSync"
        connectedPeer != null -> "Этот телефон"
        else -> "Устройство"
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
            .background(
                if (activeHighlight) palette.accent.copy(alpha = 0.16f) else palette.surfaceComponent
            )
            .then(
                if (showBorder) {
                    Modifier.border(
                        width = 0.75.dp,
                        color = if (activeHighlight) palette.accent.copy(alpha = 0.55f) else palette.border,
                        shape = RoundedCornerShape(FlowDesignTokens.PillRadius)
                    )
                } else {
                    Modifier
                }
            )
            .clickable(onClick = onClick)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        if (isTransferring) {
            CircularProgressIndicator(
                modifier = Modifier.size(13.dp),
                strokeWidth = 1.75.dp,
                color = palette.accent
            )
        } else {
            Icon(
                imageVector = icon,
                contentDescription = label,
                tint = if (activeHighlight) palette.accent else palette.fg80,
                modifier = Modifier.size(15.dp)
            )
        }
        Text(
            text = label,
            fontSize = if (compact) 11.sp else 11.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (activeHighlight) palette.accent else palette.fg80,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun FlowSyncStatusBanner(
    flowSyncCoordinator: FlowSyncCoordinator,
    modifier: Modifier = Modifier
) {
    val palette = FlowTheme.palette
    val banner by flowSyncCoordinator.nonFatalBannerMessage.collectAsStateWithLifecycle()
    val handoffState by flowSyncCoordinator.handoffState.collectAsStateWithLifecycle()
    val showReturnAfterCall by flowSyncCoordinator.showReturnMusicToMacPrompt.collectAsStateWithLifecycle()

    val effectiveMessage = when {
        handoffState is FlowSyncHandoffState.WakingMac ->
            "Пробуждаем ${(handoffState as FlowSyncHandoffState.WakingMac).peerName} (Wake-on-LAN)…"
        handoffState.isInProgress -> "Выполняется передача воспроизведения…"
        !banner.isNullOrBlank() -> banner
        handoffState is FlowSyncHandoffState.Failed -> (handoffState as FlowSyncHandoffState.Failed).message
        else -> null
    } ?: return

    val isError = handoffState is FlowSyncHandoffState.Failed

    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(
                if (isError) FlowDesignTokens.HeartRed.copy(alpha = 0.14f)
                else palette.accent.copy(alpha = 0.14f)
            )
            .border(
                0.75.dp,
                if (isError) FlowDesignTokens.HeartRed.copy(alpha = 0.45f)
                else palette.accent.copy(alpha = 0.45f),
                RoundedCornerShape(14.dp)
            )
            .padding(horizontal = 12.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        if (handoffState.isInProgress) {
            CircularProgressIndicator(
                modifier = Modifier.size(15.dp),
                strokeWidth = 2.dp,
                color = palette.accent
            )
        }
        Text(
            text = effectiveMessage,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            color = palette.fg,
            modifier = Modifier.weight(1f),
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
        if (showReturnAfterCall) {
            Button(
                onClick = { flowSyncCoordinator.returnMusicToMacAfterCall() },
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                )
            ) {
                Text("На Mac", fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
            }
        }
        if (!handoffState.isInProgress) {
            IconButton(
                onClick = {
                    flowSyncCoordinator.dismissBanner()
                    flowSyncCoordinator.clearError()
                },
                modifier = Modifier.size(24.dp)
            ) {
                Icon(Icons.Filled.Close, contentDescription = "Закрыть", tint = palette.fg60, modifier = Modifier.size(15.dp))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun FlowSyncDeviceSwitcherSheet(
    flowSyncCoordinator: FlowSyncCoordinator,
    playbackController: PlaybackController,
    audioDeviceManager: AndroidAudioDeviceManager,
    settingsDataStore: SettingsDataStore,
    onOpenFlowSyncSettings: () -> Unit,
    onDismiss: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)

    val isRemote by playbackController.isRemoteControlledFlow.collectAsStateWithLifecycle()
    val connectedPeer by flowSyncCoordinator.connectedPeer.collectAsStateWithLifecycle()
    val pairedPeers by flowSyncCoordinator.pairedPeers.collectAsStateWithLifecycle()
    val handoffState by flowSyncCoordinator.handoffState.collectAsStateWithLifecycle()
    val rttMs by flowSyncCoordinator.rttMs.collectAsStateWithLifecycle()
    val connectionDetails by flowSyncCoordinator.connectionDetails.collectAsStateWithLifecycle()
    val remoteOutput by playbackController.remoteOutputInfo.collectAsStateWithLifecycle()
    val remoteVolume by playbackController.remoteVolume.collectAsStateWithLifecycle()
    val isRemoteVolumeFixed by playbackController.isRemoteVolumeFixed.collectAsStateWithLifecycle()
    val settings by settingsDataStore.settingsFlow.collectAsStateWithLifecycle(initialValue = FlowUserSettings())
    val localDevices by audioDeviceManager.availableDevices.collectAsStateWithLifecycle()
    val sharedPool by flowSyncCoordinator.sharedAudioPool.collectAsStateWithLifecycle()
    val a2dpStatus by flowSyncCoordinator.a2dpStatus.collectAsStateWithLifecycle()

    val btPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        flowSyncCoordinator.onBluetoothPermissionsUpdated()
    }
    val btEnableLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) {
        flowSyncCoordinator.onBluetoothPermissionsUpdated()
    }

    val localOutputSummary = remember(localDevices, settings.preferredAudioDeviceId) {
        val target = settings.preferredAudioDeviceId?.let { id -> localDevices.firstOrNull { it.id == id } }
            ?: localDevices.firstOrNull { it.isUsb }
            ?: localDevices.firstOrNull()
        target?.name ?: "Динамик телефона"
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = palette.surface,
        contentColor = palette.fg
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
                .padding(bottom = 26.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = "Устройство воспроизведения",
                        fontSize = 18.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.fg
                    )
                    if (connectedPeer != null) {
                        val isBle = connectionDetails.activeChannel == FlowSyncChannelKind.BLE
                        val badgeColor = if (isBle) Color(0xFF4C8DFF) else Color(0xFF2EC47A)
                        val rttSuffix = if (rttMs > 0.0) " · ${rttMs.roundToInt()} мс" else ""
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Text(
                                text = connectedPeer!!.peerName,
                                fontSize = 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.accent,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (connectionDetails.activeChannel != FlowSyncChannelKind.NONE) {
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                        .background(badgeColor.copy(alpha = 0.14f))
                                        .padding(horizontal = 6.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(3.dp)
                                ) {
                                    Icon(
                                        imageVector = if (isBle) Icons.Filled.Bluetooth else Icons.Filled.Wifi,
                                        contentDescription = null,
                                        tint = badgeColor,
                                        modifier = Modifier.size(10.dp)
                                    )
                                    Text(
                                        text = (if (isBle) "Bluetooth LE" else "Wi-Fi LAN") + rttSuffix,
                                        fontSize = 10.sp,
                                        fontFamily = FontFamily.Monospace,
                                        fontWeight = FontWeight.Bold,
                                        color = badgeColor
                                    )
                                }
                            }
                        }
                        val detailText = when (connectionDetails.activeChannel) {
                            FlowSyncChannelKind.LAN -> connectionDetails.lanEndpointDisplay
                            FlowSyncChannelKind.BLE -> "BLE · Direct GATT"
                            FlowSyncChannelKind.NONE -> null
                        }
                        if (detailText != null) {
                            Text(
                                text = detailText,
                                fontSize = 11.sp,
                                fontFamily = FontFamily.Monospace,
                                color = palette.fg60
                            )
                        }
                    } else {
                        Text(
                            text = if (pairedPeers.isNotEmpty()) {
                                "Сопряжённый Mac: ${pairedPeers.first().peerName}"
                            } else {
                                "Нет сопряжённого Mac"
                            },
                            fontSize = 12.sp,
                            fontFamily = FontFamily.Monospace,
                            color = palette.fg60
                        )
                    }
                }
                FlowTonalIconButton(
                    icon = Icons.Filled.Settings,
                    contentDescription = "Настройки FlowSync",
                    onClick = {
                        onDismiss()
                        onOpenFlowSyncSettings()
                    },
                    size = 38.dp
                )
            }

            FlowSyncStatusBanner(flowSyncCoordinator = flowSyncCoordinator)

            if (a2dpStatus == com.flow.yandexmusic.sync.A2dpControlStatus.PERMISSION_REQUIRED &&
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
            ) {
                OutlinedButton(
                    onClick = { btPermLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT) },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.BluetoothAudio, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Разрешить доступ к Bluetooth для перехвата наушников", color = palette.fg, fontSize = 12.sp)
                }
            } else if (!flowSyncCoordinator.isBluetoothEnabled()) {
                OutlinedButton(
                    onClick = { runCatching { btEnableLauncher.launch(Intent(BluetoothAdapter.ACTION_REQUEST_ENABLE)) } },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.BluetoothAudio, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Включить Bluetooth на телефоне", color = palette.fg, fontSize = 12.sp)
                }
            }

            // Target 1: This Phone
            val phoneActive = !isRemote
            OutputTargetCard(
                title = "Этот телефон",
                subtitle = localOutputSummary,
                icon = Icons.Filled.Smartphone,
                active = phoneActive,
                enabled = !handoffState.isInProgress,
                badge = if (phoneActive) "Играет здесь" else "Перенести сюда",
                onClick = {
                    if (!phoneActive) {
                        flowSyncCoordinator.initiateHandoffToLocal()
                    }
                    onDismiss()
                }
            )

            // Target 2: Mac (Connected or Wake-on-LAN)
            val macName = connectedPeer?.peerName
                ?: pairedPeers.firstOrNull()?.peerName
                ?: settings.flowSyncPreferredMacName
            if (macName != null) {
                val macSubtitle = when {
                    isRemote && remoteOutput != null -> buildString {
                        append(remoteOutput!!.deviceName)
                        remoteOutput!!.codecDisplay?.let { append(" · $it") }
                        if (remoteOutput!!.isBitPerfect) append(" · Bit-Perfect")
                    }
                    connectedPeer != null -> {
                        val channelTag = when (connectionDetails.activeChannel) {
                            FlowSyncChannelKind.BLE -> "BLE · Direct GATT"
                            FlowSyncChannelKind.LAN -> connectionDetails.lanEndpointDisplay ?: "Wi-Fi LAN"
                            FlowSyncChannelKind.NONE -> "Подключён"
                        }
                        "Готов к приёму потока · $channelTag"
                    }
                    else -> "Не подключён — нажмите для подключения или WoL"
                }

                OutputTargetCard(
                    title = macName,
                    subtitle = macSubtitle,
                    icon = Icons.Filled.LaptopMac,
                    active = isRemote,
                    enabled = !handoffState.isInProgress,
                    badge = when {
                        isRemote -> "Активен"
                        connectedPeer != null -> "Передать на Mac"
                        else -> "Разбудить и передать"
                    },
                    onClick = {
                        if (!isRemote) {
                            flowSyncCoordinator.initiateHandoffToMac()
                        }
                        onDismiss()
                    }
                )
            } else {
                OutlinedButton(
                    onClick = {
                        onDismiss()
                        onOpenFlowSyncSettings()
                    },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.Computer, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text("Подключить Mac по PIN", color = palette.fg)
                }
            }

            // Remote Mac volume slider (when Mac is active owner)
            if (isRemote && connectedPeer != null) {
                HorizontalDivider(color = palette.border)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            Icon(Icons.AutoMirrored.Filled.VolumeUp, null, tint = palette.fg60, modifier = Modifier.size(16.dp))
                            Text("Громкость Mac", fontSize = 13.sp, fontWeight = FontWeight.Medium, color = palette.fg)
                        }
                        Text(
                            text = if (isRemoteVolumeFixed) "Bit-Perfect Fixed" else "${(remoteVolume * 100).roundToInt()}%",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = palette.accent
                        )
                    }
                    if (!isRemoteVolumeFixed) {
                        var isDraggingVol by remember { mutableStateOf(false) }
                        var sliderPos by remember(remoteVolume) { mutableFloatStateOf(remoteVolume) }
                        val displaySlider = if (isDraggingVol) sliderPos else remoteVolume
                        Slider(
                            value = displaySlider.coerceIn(0f, 1f),
                            onValueChange = {
                                isDraggingVol = true
                                sliderPos = it
                                playbackController.setVolumeNormalized(it)
                            },
                            onValueChangeFinished = {
                                isDraggingVol = false
                                playbackController.setVolumeNormalized(sliderPos)
                            },
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = palette.accent,
                                activeTrackColor = palette.accent,
                                inactiveTrackColor = palette.surfaceComponent
                            )
                        )
                    }
                }
            }

            // Headphone transfer mode quick chips
            HorizontalDivider(color = palette.border)
            if (sharedPool.isNotEmpty()) {
                Text(
                    text = "Общий пул аудиоустройств",
                    fontSize = 12.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.fg60
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    sharedPool.forEach { dev ->
                        val platformBadge = when {
                            dev.transport == AudioTransportKindDTO.BLUETOOTH && dev.isConnectedOnMac -> " (Mac)"
                            dev.transport == AudioTransportKindDTO.BLUETOOTH && dev.isConnectedOnAndroid -> " (Тел.)"
                            dev.hostPlatform == "macos" -> " · Mac"
                            dev.hostPlatform == "android" -> " · Тел."
                            else -> ""
                        }
                        FlowPillChip(
                            label = "${dev.name}$platformBadge",
                            selected = dev.isSelected,
                            onClick = {
                                flowSyncCoordinator.selectSharedAudioDevice(dev)
                            },
                            leadingIcon = when (dev.transport) {
                                AudioTransportKindDTO.BLUETOOTH -> Icons.Filled.BluetoothAudio
                                AudioTransportKindDTO.USB -> Icons.Filled.Headphones
                                AudioTransportKindDTO.BUILT_IN, AudioTransportKindDTO.OTHER -> Icons.Filled.Speaker
                            }
                        )
                    }
                }
            }
            Text(
                text = "Режим наушников при переключении",
                fontSize = 12.sp,
                fontWeight = FontWeight.Medium,
                color = palette.fg60
            )
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                HeadphoneMode.entries.forEach { mode ->
                    val shortTitle = when (mode) {
                        HeadphoneMode.SINGLE_POINT_AUTO -> "Авто-BT"
                        HeadphoneMode.MULTIPOINT -> "Multipoint"
                        HeadphoneMode.SPEAKERS_ONLY -> "Только колонки"
                    }
                    FlowPillChip(
                        label = shortTitle,
                        selected = settings.flowSyncHeadphoneMode == mode,
                        onClick = { scope.launch { settingsDataStore.setFlowSyncHeadphoneMode(mode) } },
                        leadingIcon = when (mode) {
                            HeadphoneMode.SINGLE_POINT_AUTO -> Icons.Filled.BluetoothAudio
                            HeadphoneMode.MULTIPOINT -> Icons.Filled.Headphones
                            HeadphoneMode.SPEAKERS_ONLY -> Icons.Filled.Speaker
                        }
                    )
                }
            }

            if (connectedPeer == null && pairedPeers.isNotEmpty()) {
                val peer = pairedPeers.first()
                if (!peer.peerMacAddress.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = { flowSyncCoordinator.wakeMac(peer.peerMacAddress) },
                        shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                        modifier = Modifier.fillMaxWidth()
                    ) {
                        Icon(Icons.Filled.PowerSettingsNew, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Разбудить ${peer.peerName} (WoL)", color = palette.fg)
                    }
                }
            }
        }
    }
}

@Composable
private fun OutputTargetCard(
    title: String,
    subtitle: String,
    icon: ImageVector,
    active: Boolean,
    enabled: Boolean,
    badge: String,
    onClick: () -> Unit
) {
    val palette = FlowTheme.palette
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(if (active) palette.accent.copy(alpha = 0.14f) else palette.surfaceComponent)
            .border(
                width = if (active) 1.25.dp else 0.75.dp,
                color = if (active) palette.accent else palette.border,
                shape = RoundedCornerShape(16.dp)
            )
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(40.dp)
                .clip(CircleShape)
                .background(if (active) palette.accent else palette.surfaceHigh),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = icon,
                contentDescription = title,
                tint = if (active) palette.onAccent else palette.fg80,
                modifier = Modifier.size(20.dp)
            )
        }
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(
                text = title,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.fg,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Text(
                text = subtitle,
                fontSize = 12.sp,
                color = palette.fg60,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
        Text(
            text = badge,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            color = if (active) palette.accent else palette.fg80
        )
    }
}

@Composable
fun FlowSyncPinPairingDialog(
    peerName: String,
    onDismiss: () -> Unit,
    onConfirmPin: (String) -> Unit
) {
    val palette = FlowTheme.palette
    var pinInput by remember { mutableStateOf("") }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = palette.surface,
        title = {
            Text(
                text = "Подключение к $peerName",
                color = palette.fg,
                fontWeight = FontWeight.Bold
            )
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "На Mac в настройках FlowSync нажмите «Подключить телефон» и введите 6-значный PIN:",
                    fontSize = 13.sp,
                    color = palette.fg60
                )
                OutlinedTextField(
                    value = pinInput,
                    onValueChange = { raw ->
                        val digits = raw.filter { it.isDigit() }.take(6)
                        pinInput = digits
                    },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("6-значный PIN") },
                    placeholder = { Text("123456") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = palette.accent,
                        unfocusedBorderColor = palette.border,
                        focusedTextColor = palette.fg,
                        unfocusedTextColor = palette.fg
                    )
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirmPin(pinInput) },
                enabled = pinInput.length == 6,
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                colors = ButtonDefaults.buttonColors(
                    containerColor = palette.accent,
                    contentColor = palette.onAccent
                )
            ) {
                Text("Подключить")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Отмена", color = palette.fg60)
            }
        }
    )
}
