package com.flow.yandexmusic.ui.offline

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
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteForever
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.offline.OfflineDownloadManager
import com.flow.yandexmusic.data.offline.OfflineStorageStore
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowDetailActionToolbar
import com.flow.yandexmusic.ui.components.FlowHeroGradientBackdrop
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import java.util.Locale

@Composable
fun OfflineDownloadsScreen(
    offlineManager: OfflineDownloadManager,
    offlineStorageStore: OfflineStorageStore,
    settingsDataStore: SettingsDataStore,
    coordinator: TrackRowCoordinator,
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette
    val records by offlineManager.downloadedRecords.collectAsStateWithLifecycle()
    val totalBytes by offlineManager.totalStorageBytes.collectAsStateWithLifecycle()
    val quotaWarning by offlineManager.quotaWarning.collectAsStateWithLifecycle()
    val settings by settingsDataStore.settingsFlow.collectAsStateWithLifecycle(initialValue = FlowUserSettings())
    val currentTrack by coordinator.playbackController.currentTrack.collectAsStateWithLifecycle()

    var showClearConfirm by remember { mutableStateOf(false) }

    val limitBytes = remember(settings, totalBytes) {
        settings.effectiveOfflineStorageLimitBytes(offlineStorageStore.availableDiskBytes())
    }
    val usageFraction = if (limitBytes > 0L) (totalBytes.toFloat() / limitBytes.toFloat()).coerceIn(0f, 1f) else 0f
    val tracks = remember(records) { records.map { it.track } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        FlowHeroGradientBackdrop(
            dominantColor = palette.accent,
            modifier = Modifier
                .fillMaxWidth()
                .height(280.dp)
        )

        Column(modifier = Modifier.fillMaxSize()) {
            FlowScreenHeader(
                title = "Офлайн-загрузки",
                subtitle = "${records.size} треков · ${formatMbOrGb(totalBytes)}",
                onBack = onBack
            ) {
                if (records.isNotEmpty()) {
                    FlowTonalIconButton(
                        icon = Icons.Filled.DeleteForever,
                        contentDescription = "Удалить все",
                        onClick = { showClearConfirm = true },
                        size = 38.dp,
                        tint = FlowDesignTokens.HeartRed
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(palette.surface)
                        .border(0.75.dp, palette.border, RoundedCornerShape(16.dp))
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                            Icon(Icons.Filled.Lock, null, tint = palette.accent, modifier = Modifier.size(16.dp))
                            Text("AES-256-GCM (.ymo)", fontSize = 13.5.sp, fontWeight = FontWeight.Bold, color = palette.fg)
                        }
                        Text(
                            text = "${formatMbOrGb(totalBytes)} / ${settings.formattedOfflineLimitLabel()}",
                            fontSize = 11.5.sp,
                            fontFamily = FontFamily.Monospace,
                            color = palette.fg60
                        )
                    }
                    LinearProgressIndicator(
                        progress = { usageFraction },
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(6.dp)
                            .clip(RoundedCornerShape(3.dp)),
                        color = palette.accent,
                        trackColor = palette.surfaceComponent
                    )
                    Text(
                        text = "Качество: ${settings.offlineQualityPreset.title}",
                        fontSize = 12.sp,
                        color = palette.fg60
                    )
                }

                if (!quotaWarning.isNullOrBlank()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(palette.accent.copy(alpha = 0.14f))
                            .border(0.75.dp, palette.accent.copy(alpha = 0.35f), RoundedCornerShape(12.dp))
                            .padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(quotaWarning.orEmpty(), fontSize = 12.sp, color = palette.fg, modifier = Modifier.weight(1f))
                        TextButton(onClick = { offlineManager.clearQuotaWarning() }) {
                            Text("ОК", color = palette.accent, fontSize = 12.sp)
                        }
                    }
                }

                FlowDetailActionToolbar(
                    onPlay = {
                        if (tracks.isNotEmpty()) coordinator.playbackController.playQueue(tracks, 0, enableShuffle = false)
                    },
                    onShuffle = {
                        if (tracks.isNotEmpty()) coordinator.playbackController.playQueue(tracks, 0, enableShuffle = true)
                    },
                    playEnabled = tracks.isNotEmpty()
                ) {
                    Text(
                        text = "Локальное хранилище",
                        fontSize = 12.5.sp,
                        color = palette.fg60
                    )
                }
            }

            if (records.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(Icons.Filled.DownloadDone, null, tint = palette.fg40, modifier = Modifier.size(38.dp))
                        Text("Нет загруженных треков", color = palette.fg60, fontSize = 14.sp)
                    }
                }
            } else {
                LazyColumn(
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(horizontal = 10.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    itemsIndexed(records, key = { _, rec -> rec.id }) { idx, record ->
                        val isCur = currentTrack?.cleanTrackId == record.id
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (isCur) palette.surfaceHigh else Color.Transparent)
                                .clickable {
                                    coordinator.playbackController.playQueue(tracks, startIndex = idx, enableShuffle = false)
                                }
                                .padding(horizontal = 10.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            CoverImage(
                                coverUri = record.track.effectiveCoverUri,
                                size = YMCoverSize.SMALL,
                                offlineTrackId = record.id,
                                cornerRadius = 9.dp,
                                modifier = Modifier.size(48.dp)
                            )
                            Spacer(modifier = Modifier.width(12.dp))
                            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = record.track.displayTitle,
                                    fontSize = 14.5.sp,
                                    fontWeight = if (isCur) FontWeight.Bold else FontWeight.SemiBold,
                                    color = if (isCur) palette.accent else palette.fg,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${record.track.artistsString} · ${record.codec.uppercase()} ${record.bitrateInKbps}k · ${formatMbOrGb(record.fileSizeBytes)}",
                                    fontSize = 11.5.sp,
                                    color = palette.fg60,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            IconButton(onClick = { offlineManager.deleteTrack(record.id) }) {
                                Icon(Icons.Filled.DeleteOutline, "Удалить", tint = palette.fg40)
                            }
                        }
                    }
                }
            }
        }
    }

    if (showClearConfirm) {
        AlertDialog(
            onDismissRequest = { showClearConfirm = false },
            containerColor = palette.surface,
            title = { Text("Удалить все загрузки?", color = palette.fg, fontWeight = FontWeight.Bold) },
            text = { Text("Все зашифрованные аудиофайлы (.ymo) и кэшированные тексты этого аккаунта будут удалены.", color = palette.fg80) },
            confirmButton = {
                Button(
                    onClick = {
                        showClearConfirm = false
                        offlineManager.deleteAllDownloads()
                    },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    colors = ButtonDefaults.buttonColors(containerColor = FlowDesignTokens.HeartRed, contentColor = Color.White)
                ) {
                    Text("Удалить всё")
                }
            },
            dismissButton = {
                TextButton(onClick = { showClearConfirm = false }) {
                    Text("Отмена", color = palette.fg60)
                }
            }
        )
    }
}

private fun formatMbOrGb(bytes: Long): String {
    val mb = bytes / (1024.0 * 1024.0)
    return if (mb >= 1024.0) {
        String.format(Locale.US, "%.2f ГБ", mb / 1024.0)
    } else {
        String.format(Locale.US, "%.1f МБ", mb)
    }
}
