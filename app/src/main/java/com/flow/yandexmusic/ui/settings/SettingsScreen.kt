package com.flow.yandexmusic.ui.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.isSystemInDarkTheme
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ExitToApp
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.CleaningServices
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.audio.output.AndroidAudioDeviceManager
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.repository.LikesRepository
import com.flow.yandexmusic.data.rotor.RotorDiagnosticsStore
import com.flow.yandexmusic.domain.model.YMAudioCodecPreference
import com.flow.yandexmusic.domain.model.YMAudioQualityPreset
import com.flow.yandexmusic.domain.model.YMRotorAPIMode
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.ui.components.FlowImagePipeline
import com.flow.yandexmusic.ui.components.FlowPillChip
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowPalette
import com.flow.yandexmusic.ui.theme.FlowTheme
import com.flow.yandexmusic.ui.theme.YMAppTheme
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SettingsScreen(
    authService: AuthService,
    settingsDataStore: SettingsDataStore,
    audioDeviceManager: AndroidAudioDeviceManager,
    diagnosticsStore: RotorDiagnosticsStore,
    networkClient: YMNetworkClient,
    imagePipeline: FlowImagePipeline,
    likesRepository: LikesRepository,
    flowSyncCoordinator: FlowSyncCoordinator,
    onOpenEqualizer: () -> Unit,
    onOpenOfflineDownloads: () -> Unit,
    onOpenFlowSyncSettings: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()
    val systemDark = isSystemInDarkTheme()

    val settings by settingsDataStore.settingsFlow.collectAsStateWithLifecycle(initialValue = FlowUserSettings())
    val user by authService.currentUser.collectAsStateWithLifecycle()
    val entitlement by authService.cachedEntitlement.collectAsStateWithLifecycle()
    val devices by audioDeviceManager.availableDevices.collectAsStateWithLifecycle()
    val bpStatus by audioDeviceManager.bitPerfectStatus.collectAsStateWithLifecycle()
    val rotorDiag by diagnosticsStore.diagnostics.collectAsStateWithLifecycle()
    val connectedPeer by flowSyncCoordinator.connectedPeer.collectAsStateWithLifecycle()
    val pairedPeers by flowSyncCoordinator.pairedPeers.collectAsStateWithLifecycle()
    val rttMs by flowSyncCoordinator.rttMs.collectAsStateWithLifecycle()

    var showCustomLimitDialog by remember { mutableStateOf(false) }
    var customLimitInput by remember(settings.offlineCustomCacheLimitGB) {
        mutableStateOf(FlowUserSettings.formatGb(settings.offlineCustomCacheLimitGB))
    }
    var cacheClearedBanner by remember { mutableStateOf(false) }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        item {
            FlowScreenHeader(title = "Настройки")
        }

        // Account Profile Card
        item {
            val name = user?.displayName ?: entitlement?.displayName ?: "Пользователь"
            val uid = user?.userId ?: entitlement?.userId ?: "—"
            val hasPlus = authService.hasOfflinePlusEntitlement

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                palette.accent.copy(alpha = if (palette.isLight) 0.14f else 0.18f),
                                palette.surface
                            )
                        )
                    )
                    .border(0.75.dp, palette.border, RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(CircleShape)
                        .background(palette.surfaceComponentHover),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.Person, null, tint = palette.accent, modifier = Modifier.size(24.dp))
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Text(
                        text = name,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.fg,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        text = "UID $uid · ${if (hasPlus) "Яндекс Плюс активен" else "Подписка не найдена"}",
                        fontSize = 12.sp,
                        color = if (hasPlus) palette.accent else FlowDesignTokens.HeartRed,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
                OutlinedButton(
                    onClick = { authService.signOut() },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.ExitToApp,
                        null,
                        modifier = Modifier.size(15.dp),
                        tint = FlowDesignTokens.HeartRed
                    )
                    Spacer(modifier = Modifier.width(5.dp))
                    Text("Выйти", color = FlowDesignTokens.HeartRed, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        // FlowSync Mac <-> Android Summary Card
        item {
            SettingsSectionCard(title = "FlowSync · Mac ↔ Android") {
                val summary = when {
                    connectedPeer != null -> "Подключено к ${connectedPeer!!.peerName} · RTT ${rttMs.roundToInt()} мс"
                    pairedPeers.isNotEmpty() -> "Сопряжено: ${pairedPeers.first().peerName} (ожидание в Wi-Fi)"
                    else -> "Бесшовный handoff, Wake-on-LAN и пульт для flow~ macOS"
                }
                Text(
                    text = summary,
                    fontSize = 12.5.sp,
                    color = if (connectedPeer != null) palette.accent else palette.fg60
                )
                OutlinedButton(
                    onClick = onOpenFlowSyncSettings,
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.LaptopMac, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Настроить FlowSync и устройства", color = palette.fg)
                }
            }
        }

        // Visual Theme Selector Cards
        item {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(palette.surface)
                    .border(0.75.dp, palette.border, RoundedCornerShape(18.dp))
                    .padding(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Оформление", fontSize = 16.sp, fontWeight = FontWeight.Bold, color = palette.fg)
                LazyRow(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    items(YMAppTheme.entries) { appTheme ->
                        val active = settings.theme == appTheme
                        val previewPalette = FlowPalette.resolve(appTheme, systemDark)
                        Column(
                            modifier = Modifier
                                .width(106.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (active) palette.surfaceHigh else palette.surfaceComponent)
                                .border(
                                    width = if (active) 1.5.dp else 0.75.dp,
                                    color = if (active) palette.accent else palette.border,
                                    shape = RoundedCornerShape(14.dp)
                                )
                                .clickable { scope.launch { settingsDataStore.setTheme(appTheme) } }
                                .padding(10.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            // Miniature UI preview box
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(56.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(previewPalette.bg)
                                    .border(0.5.dp, previewPalette.border, RoundedCornerShape(10.dp))
                                    .padding(7.dp)
                            ) {
                                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(0.72f)
                                            .height(6.dp)
                                            .clip(RoundedCornerShape(3.dp))
                                            .background(previewPalette.fg80)
                                    )
                                    Box(
                                        modifier = Modifier
                                            .fillMaxWidth(0.45f)
                                            .height(4.dp)
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(previewPalette.fg40)
                                    )
                                }
                                Box(
                                    modifier = Modifier
                                        .align(Alignment.BottomEnd)
                                        .size(16.dp)
                                        .clip(CircleShape)
                                        .background(previewPalette.accent)
                                )
                            }

                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp)
                            ) {
                                if (active) {
                                    Icon(
                                        Icons.Filled.Check,
                                        null,
                                        tint = palette.accent,
                                        modifier = Modifier.size(13.dp)
                                    )
                                }
                                Text(
                                    text = appTheme.title,
                                    fontSize = 12.sp,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    color = if (active) palette.accent else palette.fg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                        }
                    }
                }
                Text(
                    text = settings.theme.subtitle,
                    fontSize = 12.sp,
                    color = palette.fg60
                )
            }
        }

        // Audio & EQ Section
        item {
            SettingsSectionCard(title = "Звук и потоковое качество") {
                Text("Качество стриминга", fontSize = 12.5.sp, color = palette.fg60)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    YMAudioQualityPreset.entries.forEach { preset ->
                        FlowPillChip(
                            label = preset.shortBadge,
                            selected = settings.audioQualityPreset == preset,
                            onClick = { scope.launch { settingsDataStore.setAudioQuality(preset) } }
                        )
                    }
                }
                Text(settings.audioQualityPreset.subtitle, fontSize = 11.5.sp, color = palette.fg40)

                HorizontalDivider(color = palette.border)

                Text("Предпочитаемый кодек", fontSize = 12.5.sp, color = palette.fg60)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    YMAudioCodecPreference.entries.forEach { codec ->
                        FlowPillChip(
                            label = codec.title,
                            selected = settings.audioCodecPreference == codec,
                            onClick = { scope.launch { settingsDataStore.setAudioCodec(codec) } }
                        )
                    }
                }

                HorizontalDivider(color = palette.border)

                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Кроссфейд", fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.fg)
                    Text(
                        text = if (settings.crossfadeDurationSec < 0.1) "Выкл" else "${String.format(Locale.US, "%.1f", settings.crossfadeDurationSec)} с",
                        fontSize = 12.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.accent
                    )
                }
                Slider(
                    value = settings.crossfadeDurationSec.toFloat(),
                    onValueChange = { v -> scope.launch { settingsDataStore.setCrossfadeSeconds(v.toDouble()) } },
                    valueRange = 0f..12f,
                    colors = SliderDefaults.colors(
                        thumbColor = palette.accent,
                        activeTrackColor = palette.accent,
                        inactiveTrackColor = palette.surfaceComponent
                    )
                )

                OutlinedButton(
                    onClick = onOpenEqualizer,
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.Equalizer, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Настроить 10-полосный эквалайзер", color = palette.fg)
                }
            }
        }

        // USB DAC / Audio Output Section
        item {
            SettingsSectionCard(title = "Аудиовыход и USB DAC (Hi-Res)") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Filled.Usb, null, tint = if (bpStatus.isBitPerfectActive) palette.accent else palette.fg60, modifier = Modifier.size(18.dp))
                    Text(bpStatus.statusMessage, fontSize = 12.5.sp, color = if (bpStatus.isBitPerfectActive) palette.accent else palette.fg80)
                }

                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowPillChip(
                        label = "Автовыбор",
                        selected = settings.preferredAudioDeviceId == null,
                        onClick = { scope.launch { settingsDataStore.setPreferredAudioDeviceId(null) } }
                    )
                    devices.forEach { dev ->
                        FlowPillChip(
                            label = dev.name,
                            selected = settings.preferredAudioDeviceId == dev.id,
                            onClick = { scope.launch { settingsDataStore.setPreferredAudioDeviceId(dev.id) } }
                        )
                    }
                }

                SettingsToggleRow(
                    title = "Bit-Perfect USB (Android 14+)",
                    subtitle = "Обходит системный ресемплинг и эквалайзер при совместимом ЦАП",
                    checked = settings.usbBitPerfectEnabled,
                    onCheckedChange = { scope.launch { settingsDataStore.setUsbBitPerfectEnabled(it) } }
                )
                SettingsToggleRow(
                    title = "Фиксированная громкость ЦАП",
                    subtitle = "Максимальный линейный сигнал на внешний усилитель",
                    checked = settings.usbFixedVolumeEnabled,
                    onCheckedChange = { scope.launch { settingsDataStore.setUsbFixedVolumeEnabled(it) } }
                )
            }
        }

        // Offline Cache Quota Section
        item {
            SettingsSectionCard(title = "Офлайн-загрузки (.ymo)") {
                Text("Качество сохраняемых треков", fontSize = 12.5.sp, color = palette.fg60)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    YMAudioQualityPreset.entries.filter { it != YMAudioQualityPreset.AUTO }.forEach { preset ->
                        FlowPillChip(
                            label = preset.shortBadge,
                            selected = settings.offlineQualityPreset == preset,
                            onClick = { scope.launch { settingsDataStore.setOfflineQuality(preset) } }
                        )
                    }
                }

                HorizontalDivider(color = palette.border)

                Text("Лимит дискового кэша: ${settings.formattedOfflineLimitLabel()}", fontSize = 12.5.sp, color = palette.fg60)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowUserSettings.OFFLINE_LIMIT_OPTIONS_GB.forEach { gb ->
                        val label = when (gb) {
                            0 -> "Авто (50%)"
                            -1 -> "Своё…"
                            else -> "$gb ГБ"
                        }
                        FlowPillChip(
                            label = label,
                            selected = settings.offlineCacheLimitGB == gb,
                            onClick = {
                                if (gb == -1) {
                                    showCustomLimitDialog = true
                                } else {
                                    scope.launch { settingsDataStore.setOfflineCacheLimitGB(gb) }
                                }
                            }
                        )
                    }
                }

                OutlinedButton(
                    onClick = onOpenOfflineDownloads,
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.DownloadDone, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Управление офлайн-треками", color = palette.fg)
                }
            }
        }

        // Performance & Memory Discipline Section
        item {
            SettingsSectionCard(title = "Память и кэш обложек") {
                Text("Кэш обложек в ОЗУ (по умолчанию 32 МБ)", fontSize = 12.5.sp, color = palette.fg60)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowUserSettings.IMAGE_CACHE_OPTIONS_MB.forEach { mb ->
                        FlowPillChip(
                            label = "$mb МБ",
                            selected = settings.imageMemoryCacheMB == mb,
                            onClick = { scope.launch { settingsDataStore.setImageMemoryCacheMB(mb) } }
                        )
                    }
                }

                SettingsToggleRow(
                    title = "Фоновая предзагрузка всего Избранного",
                    subtitle = "Отключено по умолчанию для экономии ОЗУ и трафика",
                    checked = settings.preloadAllFavoritesInBackground,
                    onCheckedChange = { enabled ->
                        scope.launch {
                            settingsDataStore.setPreloadAllFavoritesInBackground(enabled)
                            if (!enabled) likesRepository.compressMemory()
                        }
                    }
                )

                OutlinedButton(
                    onClick = {
                        scope.launch {
                            imagePipeline.clearAllImageCaches()
                            networkClient.clearCache()
                            likesRepository.compressMemory()
                            cacheClearedBanner = true
                        }
                    },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Icon(Icons.Filled.CleaningServices, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Очистить кэш обложек и сети", color = palette.fg)
                }
                if (cacheClearedBanner) {
                    Text("Кэш обложек и сетевые буферы очищены.", fontSize = 11.5.sp, color = palette.accent)
                }
            }
        }

        // Wave, AI Badges & Rotor Diagnostics Section
        item {
            SettingsSectionCard(title = "Моя волна и ИИ-разметка") {
                SettingsToggleRow(
                    title = "Показывать ИИ-бейджи у треков",
                    subtitle = "Определяется точечно через /tracks/{id}/credits",
                    checked = settings.showAiCreditsBadges,
                    onCheckedChange = { scope.launch { settingsDataStore.setShowAiCreditsBadges(it) } }
                )

                Text("Режим протокола Rotor API", fontSize = 12.5.sp, color = palette.fg60)
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    YMRotorAPIMode.entries.forEach { mode ->
                        val active = settings.rotorApiMode == mode
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (active) palette.surfaceHigh else palette.surfaceComponent)
                                .clickable { scope.launch { settingsDataStore.setRotorApiMode(mode) } }
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            Text(mode.title, fontSize = 13.sp, color = palette.fg)
                            if (active) Icon(Icons.Filled.Check, null, tint = palette.accent, modifier = Modifier.size(16.dp))
                        }
                    }
                }

                HorizontalDivider(color = palette.border)

                Text("Диагностика Rotor", fontSize = 13.sp, fontWeight = FontWeight.SemiBold, color = palette.fg80)
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.surfaceComponent)
                        .padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Протокол: ${rotorDiag.activeProtocol} (Уровень ${rotorDiag.activeLevel})",
                        fontSize = 11.5.sp,
                        fontFamily = FontFamily.Monospace,
                        color = if (rotorDiag.isFallbackActive) palette.accent else palette.fg
                    )
                    Text(
                        text = "Seeds: ${rotorDiag.activeSeeds.joinToString(", ").ifEmpty { "—" }}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.fg60
                    )
                    Text(
                        text = "Session: ${rotorDiag.sessionId ?: "—"} · Треков: ${rotorDiag.fetchedTracksCount} · Отфильтровано дубл.: ${rotorDiag.filteredDuplicatesCount}",
                        fontSize = 11.sp,
                        fontFamily = FontFamily.Monospace,
                        color = palette.fg60
                    )
                    rotorDiag.lastFallbackReason?.let { reason ->
                        Text(
                            text = "Причина fallback: $reason",
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = palette.fg40
                        )
                    }
                }
            }
        }
    }

    if (showCustomLimitDialog) {
        AlertDialog(
            onDismissRequest = { showCustomLimitDialog = false },
            containerColor = palette.surface,
            title = { Text("Лимит офлайн-кэша (ГБ)", color = palette.fg, fontWeight = FontWeight.Bold) },
            text = {
                OutlinedTextField(
                    value = customLimitInput,
                    onValueChange = { customLimitInput = it },
                    singleLine = true,
                    shape = RoundedCornerShape(12.dp),
                    label = { Text("От 0.5 до 500 ГБ") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = palette.accent,
                        unfocusedBorderColor = palette.border,
                        focusedTextColor = palette.fg,
                        unfocusedTextColor = palette.fg
                    )
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val parsed = customLimitInput.replace(',', '.').toDoubleOrNull()
                        if (parsed != null && parsed in 0.5..500.0) {
                            showCustomLimitDialog = false
                            scope.launch { settingsDataStore.setOfflineCustomCacheLimitGB(parsed) }
                        }
                    },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    colors = ButtonDefaults.buttonColors(containerColor = palette.accent, contentColor = palette.onAccent)
                ) {
                    Text("Применить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCustomLimitDialog = false }) {
                    Text("Отмена", color = palette.fg60)
                }
            }
        )
    }
}

@Composable
private fun SettingsSectionCard(
    title: String,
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
        Text(
            text = title,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = palette.fg
        )
        content()
    }
}

@Composable
private fun SettingsToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val palette = FlowTheme.palette
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = palette.fg)
            Text(subtitle, fontSize = 11.5.sp, color = palette.fg40)
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedTrackColor = palette.accent,
                checkedThumbColor = palette.onAccent
            )
        )
    }
}
