package com.flow.yandexmusic.ui.library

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
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.offline.OfflineDownloadManager
import com.flow.yandexmusic.data.repository.PlaylistsRepository
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.PlaylistEditorDialog
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch
import java.util.Locale

@Composable
fun PlaylistsScreen(
    playlistsRepository: PlaylistsRepository,
    offlineManager: OfflineDownloadManager,
    onOpenPlaylist: (uid: String, kind: Int) -> Unit,
    onOpenOfflineDownloads: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

    val playlists by playlistsRepository.playlists.collectAsStateWithLifecycle()
    val isLoading by playlistsRepository.isLoading.collectAsStateWithLifecycle()
    val offlineRecords by offlineManager.downloadedRecords.collectAsStateWithLifecycle()
    val offlineBytes by offlineManager.totalStorageBytes.collectAsStateWithLifecycle()

    var showCreateDialog by remember { mutableStateOf(false) }

    LaunchedEffect(Unit) {
        if (playlists.isEmpty()) {
            playlistsRepository.fetchUserPlaylists(forceRefresh = true)
        }
    }

    LazyColumn(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg),
        contentPadding = PaddingValues(bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        item {
            FlowScreenHeader(
                title = "Медиатека",
                subtitle = "${playlists.size} плейлистов"
            ) {
                Row(
                    modifier = Modifier
                        .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                        .background(palette.accent)
                        .clickable { showCreateDialog = true }
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Icon(Icons.Filled.Add, null, modifier = Modifier.size(16.dp), tint = palette.onAccent)
                    Text("Создать", color = palette.onAccent, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
                Spacer(modifier = Modifier.width(6.dp))
                FlowTonalIconButton(
                    icon = Icons.Filled.Refresh,
                    contentDescription = "Обновить",
                    onClick = { scope.launch { playlistsRepository.fetchUserPlaylists(true) } },
                    size = 38.dp
                )
            }
        }

        // Featured Offline Downloads Card
        item {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                palette.accent.copy(alpha = if (palette.isLight) 0.16f else 0.22f),
                                palette.surface
                            )
                        )
                    )
                    .border(0.75.dp, palette.accent.copy(alpha = 0.28f), RoundedCornerShape(16.dp))
                    .clickable(onClick = onOpenOfflineDownloads)
                    .padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                Box(
                    modifier = Modifier
                        .size(52.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(palette.accent.copy(alpha = 0.20f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Filled.DownloadDone, null, tint = palette.accent, modifier = Modifier.size(26.dp))
                }
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = "Офлайн-загрузки",
                        fontSize = 15.5.sp,
                        fontWeight = FontWeight.Bold,
                        color = palette.fg
                    )
                    val mb = offlineBytes / (1024.0 * 1024.0)
                    Text(
                        text = "${offlineRecords.size} треков · ${String.format(Locale.US, "%.1f", mb)} МБ (.ymo)",
                        fontSize = 12.5.sp,
                        color = palette.fg60
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = palette.fg40
                )
            }
        }

        if (isLoading && playlists.isEmpty()) {
            item {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(36.dp),
                    contentAlignment = Alignment.Center
                ) {
                    CircularProgressIndicator(color = palette.accent)
                }
            }
        }

        items(playlists, key = { "${it.uid}_${it.kind}" }) { playlist ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable { onOpenPlaylist(playlist.uid, playlist.kind) }
                    .padding(horizontal = 8.dp, vertical = 7.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(14.dp)
            ) {
                CoverImage(
                    coverUri = playlist.coverUri ?: playlist.ogImage,
                    size = YMCoverSize.MEDIUM,
                    cornerRadius = 12.dp,
                    modifier = Modifier.size(60.dp)
                )
                Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = playlist.title,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        if (playlist.isPrivate) {
                            Icon(Icons.Filled.Lock, null, tint = palette.fg40, modifier = Modifier.size(14.dp))
                        }
                    }
                    Text(
                        text = "Плейлист · ${playlist.trackCount ?: playlist.resolvedTracks.size} треков",
                        fontSize = 12.5.sp,
                        color = palette.fg60
                    )
                }
                Icon(
                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                    contentDescription = null,
                    tint = palette.fg40
                )
            }
        }
    }

    if (showCreateDialog) {
        PlaylistEditorDialog(
            onDismiss = { showCreateDialog = false },
            onConfirm = { title, desc, visibility ->
                showCreateDialog = false
                scope.launch {
                    playlistsRepository.createPlaylist(title, desc, visibility)
                }
            }
        )
    }
}
