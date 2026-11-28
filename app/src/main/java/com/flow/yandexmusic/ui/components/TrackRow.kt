package com.flow.yandexmusic.ui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Album
import androidx.compose.material.icons.filled.CheckBox
import androidx.compose.material.icons.filled.CheckBoxOutlineBlank
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.offline.OfflineDownloadManager
import com.flow.yandexmusic.data.repository.TrackAIMetadataStore
import com.flow.yandexmusic.domain.model.TrackOfflinePhase
import com.flow.yandexmusic.domain.model.YMAIGenerationStatus
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.delay

private val TrackRowShape = RoundedCornerShape(14.dp)
private val TrackRowCoverShape = RoundedCornerShape(9.dp)
private val TrackRowMenuShape = RoundedCornerShape(14.dp)
private val AIBadgeShape = RoundedCornerShape(5.dp)

/**
 * Generates stable, index-independent LazyColumn keys for a list of tracks,
 * disambiguating duplicate track IDs by occurrence count rather than list position.
 */
fun buildStableTrackKeys(tracks: List<YMTrack>): List<String> {
    if (tracks.isEmpty()) return emptyList()
    val counts = HashMap<String, Int>(tracks.size)
    return tracks.map { track ->
        val seen = (counts[track.id] ?: 0) + 1
        counts[track.id] = seen
        if (seen == 1) track.id else "${track.id}#$seen"
    }
}

@Composable
fun TrackRow(
    track: YMTrack,
    isCurrent: Boolean,
    isPlaying: Boolean,
    isLiked: Boolean,
    isWaveMode: Boolean,
    aiMetadataStore: TrackAIMetadataStore,
    offlineManager: OfflineDownloadManager,
    onClick: () -> Unit,
    onToggleLike: () -> Unit,
    onPlayNext: () -> Unit,
    onAddToQueue: () -> Unit,
    onStartWaveFromTrack: () -> Unit,
    onAddToActiveWave: (() -> Unit)? = null,
    onAddToPlaylist: () -> Unit,
    onNavigateArtist: ((String) -> Unit)? = null,
    onNavigateAlbum: ((String) -> Unit)? = null,
    onRemoveFromPlaylist: (() -> Unit)? = null,
    selectionMode: Boolean = false,
    isSelected: Boolean = false,
    onToggleSelect: (() -> Unit)? = null,
    leadingRank: Int? = null,
    showAIBadges: Boolean = true
) {
    val palette = FlowTheme.palette
    var menuExpanded by remember { mutableStateOf(false) }

    if (track.isSpacer) {
        Spacer(modifier = Modifier.size(8.dp))
        return
    }

    val bg = when {
        selectionMode && isSelected -> palette.accent.copy(alpha = 0.14f)
        isCurrent -> palette.surfaceHigh.copy(alpha = 0.85f)
        else -> Color.Transparent
    }

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(TrackRowShape)
            .drawBehind {
                if (bg != Color.Transparent) drawRect(bg)
            }
            .clickable {
                if (selectionMode) {
                    onToggleSelect?.invoke()
                } else {
                    onClick()
                }
            }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        if (selectionMode) {
            Icon(
                imageVector = if (isSelected) Icons.Filled.CheckBox else Icons.Filled.CheckBoxOutlineBlank,
                contentDescription = null,
                tint = if (isSelected) palette.accent else palette.fg40,
                modifier = Modifier
                    .padding(end = 10.dp)
                    .size(20.dp)
            )
        } else if (leadingRank != null) {
            Text(
                text = leadingRank.toString(),
                fontFamily = FontFamily.Monospace,
                fontSize = 13.sp,
                fontWeight = if (leadingRank <= 3) FontWeight.Bold else FontWeight.SemiBold,
                color = if (leadingRank <= 3) palette.accent else palette.fg40,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .width(28.dp)
                    .padding(end = 4.dp)
            )
        }

        Box(contentAlignment = Alignment.Center) {
            CoverImage(
                coverUri = track.effectiveCoverUri,
                size = YMCoverSize.SMALL,
                shape = TrackRowCoverShape,
                offlineTrackId = track.cleanTrackId,
                showBorder = false,
                enableCrossfade = false,
                modifier = Modifier.size(48.dp)
            )
            if (isCurrent) {
                Box(
                    modifier = Modifier
                        .size(48.dp)
                        .clip(TrackRowCoverShape)
                        .background(Color.Black.copy(alpha = 0.48f)),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.GraphicEq else Icons.Filled.Equalizer,
                        contentDescription = null,
                        tint = palette.accent,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.width(14.dp))

        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Text(
                    text = if (track.isPlaceholder) "Загрузка…" else track.displayTitle,
                    fontSize = 14.5.sp,
                    fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.SemiBold,
                    color = when {
                        track.available == false -> palette.fg40
                        isCurrent -> palette.accent
                        else -> palette.fg
                    },
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false)
                )

                if (showAIBadges && !track.isPlaceholder) {
                    TrackAIBadgeChip(
                        trackId = track.cleanTrackId,
                        store = aiMetadataStore
                    )
                }
            }

            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp)
            ) {
                TrackOfflineBadgeLeaf(
                    trackId = track.cleanTrackId,
                    offlineManager = offlineManager
                )
                Text(
                    text = if (track.isPlaceholder) {
                        "ID ${track.cleanTrackId}"
                    } else {
                        track.artistsString
                    },
                    fontSize = 12.5.sp,
                    color = palette.fg60,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.width(6.dp))

        Text(
            text = track.formattedDuration,
            fontSize = 11.5.sp,
            fontFamily = FontFamily.Monospace,
            color = palette.fg40,
            modifier = Modifier.padding(end = 2.dp)
        )

        if (!track.isPlaceholder && !selectionMode) {
            IconButton(
                onClick = onToggleLike,
                modifier = Modifier.size(34.dp)
            ) {
                Icon(
                    imageVector = if (isLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = "Нравится",
                    tint = if (isLiked) FlowDesignTokens.HeartRed else palette.fg40,
                    modifier = Modifier.size(18.dp)
                )
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Filled.MoreVert,
                        contentDescription = "Действия",
                        tint = palette.fg60,
                        modifier = Modifier.size(18.dp)
                    )
                }

                if (menuExpanded) {
                    val phaseFlow = remember(track.cleanTrackId) {
                        offlineManager.phaseFlow(track.cleanTrackId)
                    }
                    val offlinePhase by phaseFlow.collectAsStateWithLifecycle()

                    DropdownMenu(
                        expanded = true,
                        onDismissRequest = { menuExpanded = false },
                        containerColor = palette.surfaceHigh,
                        shape = TrackRowMenuShape
                    ) {
                        DropdownMenuItem(
                            text = { Text("Играть далее", color = palette.fg) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.QueueMusic, null, tint = palette.fg80) },
                            onClick = {
                                menuExpanded = false
                                onPlayNext()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Добавить в очередь", color = palette.fg) },
                            leadingIcon = { Icon(Icons.Filled.Add, null, tint = palette.fg80) },
                            onClick = {
                                menuExpanded = false
                                onAddToQueue()
                            }
                        )
                        DropdownMenuItem(
                            text = { Text("Волна по треку", color = palette.fg) },
                            leadingIcon = { Icon(Icons.Filled.Waves, null, tint = palette.accent) },
                            onClick = {
                                menuExpanded = false
                                onStartWaveFromTrack()
                            }
                        )
                        if (isWaveMode && onAddToActiveWave != null) {
                            DropdownMenuItem(
                                text = { Text("Добавить в активную волну", color = palette.accent) },
                                leadingIcon = { Icon(Icons.Filled.Waves, null, tint = palette.accent) },
                                onClick = {
                                    menuExpanded = false
                                    onAddToActiveWave()
                                }
                            )
                        }
                        DropdownMenuItem(
                            text = { Text("Добавить в плейлист", color = palette.fg) },
                            leadingIcon = { Icon(Icons.AutoMirrored.Filled.PlaylistAdd, null, tint = palette.fg80) },
                            onClick = {
                                menuExpanded = false
                                onAddToPlaylist()
                            }
                        )

                        if (offlinePhase.isDownloaded) {
                            DropdownMenuItem(
                                text = { Text("Удалить из офлайна", color = FlowDesignTokens.HeartRed) },
                                leadingIcon = { Icon(Icons.Filled.DeleteOutline, null, tint = FlowDesignTokens.HeartRed) },
                                onClick = {
                                    menuExpanded = false
                                    offlineManager.deleteTrack(track.cleanTrackId)
                                }
                            )
                        } else if (offlinePhase.isActive) {
                            DropdownMenuItem(
                                text = { Text("Отменить загрузку", color = palette.fg60) },
                                leadingIcon = { Icon(Icons.Filled.DeleteOutline, null, tint = palette.fg60) },
                                onClick = {
                                    menuExpanded = false
                                    offlineManager.cancelDownload(track.cleanTrackId)
                                }
                            )
                        } else {
                            DropdownMenuItem(
                                text = { Text("Скачать офлайн", color = palette.fg) },
                                leadingIcon = { Icon(Icons.Filled.DownloadForOffline, null, tint = palette.fg80) },
                                onClick = {
                                    menuExpanded = false
                                    offlineManager.enqueueTrack(track)
                                }
                            )
                        }

                        val firstArtist = track.artists.firstOrNull()
                        val firstAlbumId = track.primaryAlbumId
                        if ((firstArtist != null && onNavigateArtist != null) ||
                            (!firstAlbumId.isNullOrBlank() && onNavigateAlbum != null)
                        ) {
                            HorizontalDivider(color = palette.border)
                        }

                        if (firstArtist != null && onNavigateArtist != null) {
                            DropdownMenuItem(
                                text = { Text("Исполнитель: ${firstArtist.name}", color = palette.fg80, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                                leadingIcon = { Icon(Icons.Filled.Person, null, tint = palette.fg60) },
                                onClick = {
                                    menuExpanded = false
                                    onNavigateArtist(firstArtist.id)
                                }
                            )
                        }
                        if (!firstAlbumId.isNullOrBlank() && onNavigateAlbum != null) {
                            DropdownMenuItem(
                                text = { Text("Перейти к альбому", color = palette.fg80) },
                                leadingIcon = { Icon(Icons.Filled.Album, null, tint = palette.fg60) },
                                onClick = {
                                    menuExpanded = false
                                    onNavigateAlbum(firstAlbumId)
                                }
                            )
                        }
                        if (onRemoveFromPlaylist != null) {
                            HorizontalDivider(color = palette.border)
                            DropdownMenuItem(
                                text = { Text("Убрать из плейлиста", color = FlowDesignTokens.HeartRed) },
                                leadingIcon = { Icon(Icons.Filled.DeleteOutline, null, tint = FlowDesignTokens.HeartRed) },
                                onClick = {
                                    menuExpanded = false
                                    onRemoveFromPlaylist()
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * Isolated leaf composable for AI credits badge: only recomposes THIS badge when its own status updates.
 */
@Composable
fun TrackAIBadgeChip(
    trackId: String,
    store: TrackAIMetadataStore
) {
    val statusFlow = remember(trackId) { store.statusFlow(trackId) }
    val status by statusFlow.collectAsStateWithLifecycle()

    LaunchedEffect(trackId) {
        delay(180L)
        store.prefetch(trackId)
    }

    DisposableEffect(trackId) {
        onDispose {
            store.cancelPrefetch(trackId)
        }
    }

    if (!status.isAIGenerated) return
    val palette = FlowTheme.palette
    val pillColor = when (status) {
        is YMAIGenerationStatus.Full -> palette.accent.copy(alpha = 0.2f)
        else -> palette.surfaceComponent
    }
    Text(
        text = status.badgeText(compact = true),
        fontSize = 9.5.sp,
        fontFamily = FontFamily.Monospace,
        fontWeight = FontWeight.Bold,
        color = palette.accent,
        modifier = Modifier
            .clip(AIBadgeShape)
            .background(pillColor)
            .border(0.5.dp, palette.accent.copy(alpha = 0.45f), AIBadgeShape)
            .padding(horizontal = 5.dp, vertical = 1.dp)
    )
}

/**
 * Isolated leaf composable for per-track download state.
 */
@Composable
fun TrackOfflineBadgeLeaf(
    trackId: String,
    offlineManager: OfflineDownloadManager
) {
    val palette = FlowTheme.palette
    val phaseFlow = remember(trackId) { offlineManager.phaseFlow(trackId) }
    val phase by phaseFlow.collectAsStateWithLifecycle()

    when (phase) {
        TrackOfflinePhase.NotDownloaded -> Unit
        TrackOfflinePhase.Queued -> {
            CircularProgressIndicator(
                modifier = Modifier.size(11.dp),
                strokeWidth = 1.5.dp,
                color = palette.fg40
            )
        }
        is TrackOfflinePhase.Downloading, TrackOfflinePhase.Encrypting -> {
            CircularProgressIndicator(
                modifier = Modifier.size(11.dp),
                strokeWidth = 1.5.dp,
                color = palette.accent
            )
        }
        TrackOfflinePhase.Downloaded -> {
            Icon(
                imageVector = Icons.Filled.CheckCircle,
                contentDescription = "Офлайн",
                tint = palette.accent,
                modifier = Modifier.size(13.dp)
            )
        }
        is TrackOfflinePhase.Failed -> Unit
    }
}
