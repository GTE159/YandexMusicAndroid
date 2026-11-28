package com.flow.yandexmusic.ui.library

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.repository.PlaylistsRepository
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowDetailActionToolbar
import com.flow.yandexmusic.ui.components.FlowHeroGradientBackdrop
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.PlaylistEditorDialog
import com.flow.yandexmusic.ui.components.TrackRow
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.components.buildStableTrackKeys
import com.flow.yandexmusic.ui.components.rememberCoverAccentColor
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch

@Composable
fun PlaylistDetailScreen(
    uid: String,
    kind: Int,
    playlistsRepository: PlaylistsRepository,
    coordinator: TrackRowCoordinator,
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

    val detailsCache by playlistsRepository.playlistDetailsCache.collectAsStateWithLifecycle()
    val playlist = detailsCache[kind]

    var isLoading by remember { mutableStateOf(true) }
    var showEditDialog by remember { mutableStateOf(false) }
    var showDeleteConfirm by remember { mutableStateOf(false) }

    LaunchedEffect(uid, kind) {
        isLoading = true
        playlistsRepository.fetchPlaylistDetails(uid = uid, kind = kind, forceRefresh = true)
        isLoading = false
    }

    val coverColor by rememberCoverAccentColor(
        coverUri = playlist?.coverUri ?: playlist?.ogImage,
        fallback = palette.accent
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        FlowHeroGradientBackdrop(
            dominantColor = coverColor,
            modifier = Modifier
                .fillMaxWidth()
                .height(400.dp)
        )

        Column(modifier = Modifier.fillMaxSize()) {
            FlowScreenHeader(
                title = playlist?.title ?: "Плейлист",
                onBack = onBack
            ) {
                if (playlist != null) {
                    FlowTonalIconButton(
                        icon = Icons.Filled.Edit,
                        contentDescription = "Редактировать",
                        onClick = { showEditDialog = true },
                        size = 38.dp
                    )
                    Spacer(modifier = Modifier.size(6.dp))
                    FlowTonalIconButton(
                        icon = Icons.Filled.DeleteOutline,
                        contentDescription = "Удалить",
                        onClick = { showDeleteConfirm = true },
                        size = 38.dp,
                        tint = FlowDesignTokens.HeartRed
                    )
                }
            }

            if (isLoading && playlist == null) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
                return@Column
            }

            val resolvedPlaylist = playlist ?: return@Column
            val tracks = remember(resolvedPlaylist) { resolvedPlaylist.resolvedTracks }
            val trackKeys = remember(tracks) { buildStableTrackKeys(tracks) }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                item(key = "playlist_header", contentType = "header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(172.dp)
                                .shadow(
                                    elevation = 18.dp,
                                    shape = RoundedCornerShape(18.dp),
                                    ambientColor = coverColor.copy(alpha = 0.55f),
                                    spotColor = coverColor.copy(alpha = 0.55f)
                                )
                        ) {
                            CoverImage(
                                coverUri = resolvedPlaylist.coverUri ?: resolvedPlaylist.ogImage,
                                size = YMCoverSize.ARTWORK,
                                cornerRadius = 18.dp,
                                showBorder = false,
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = resolvedPlaylist.title,
                                fontSize = 22.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = (-0.4).sp,
                                color = palette.fg,
                                textAlign = TextAlign.Center
                            )
                            if (!resolvedPlaylist.description.isNullOrBlank()) {
                                Text(
                                    text = resolvedPlaylist.description.orEmpty(),
                                    fontSize = 13.sp,
                                    color = palette.fg60,
                                    textAlign = TextAlign.Center,
                                    maxLines = 3
                                )
                            }
                            Text(
                                text = "${tracks.size} треков",
                                fontSize = 12.sp,
                                color = palette.fg40
                            )
                        }

                        FlowDetailActionToolbar(
                            onPlay = {
                                if (tracks.isNotEmpty()) {
                                    coordinator.playbackController.playQueue(tracks, startIndex = 0, enableShuffle = false)
                                }
                            },
                            onShuffle = {
                                if (tracks.isNotEmpty()) {
                                    coordinator.playbackController.playQueue(tracks, startIndex = 0, enableShuffle = true)
                                }
                            },
                            playEnabled = tracks.isNotEmpty(),
                            modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)
                        ) {
                            FlowTonalIconButton(
                                icon = Icons.Filled.Waves,
                                contentDescription = "Волна по плейлисту",
                                onClick = {
                                    coordinator.waveSessionController.startWave(
                                        context = YMWaveContext.forPlaylist(
                                            resolvedPlaylist,
                                            tracks.map { it.cleanTrackId }
                                        )
                                    )
                                },
                                size = 44.dp,
                                tint = palette.accent
                            )
                            FlowTonalIconButton(
                                icon = Icons.Filled.DownloadForOffline,
                                contentDescription = "Скачать плейлист",
                                onClick = { coordinator.offlineManager.enqueueTracks(tracks) },
                                size = 44.dp,
                                enabled = tracks.isNotEmpty()
                            )
                        }
                    }
                }

                itemsIndexed(
                    items = tracks,
                    key = { idx, _ -> trackKeys[idx] },
                    contentType = { _, _ -> "track" }
                ) { idx, track ->
                    PlaylistTrackItem(
                        track = track,
                        idx = idx,
                        tracks = tracks,
                        resolvedPlaylist = resolvedPlaylist,
                        playlistsRepository = playlistsRepository,
                        coordinator = coordinator
                    )
                }
            }
        }
    }

    if (showEditDialog && playlist != null) {
        PlaylistEditorDialog(
            initialTitle = playlist.title,
            initialDescription = playlist.description.orEmpty(),
            initialIsPrivate = playlist.isPrivate,
            isEditing = true,
            onDismiss = { showEditDialog = false },
            onConfirm = { title, desc, visibility ->
                showEditDialog = false
                scope.launch {
                    playlistsRepository.updatePlaylist(playlist.kind, title, desc, visibility)
                }
            }
        )
    }

    if (showDeleteConfirm && playlist != null) {
        AlertDialog(
            onDismissRequest = { showDeleteConfirm = false },
            containerColor = palette.surface,
            title = { Text("Удалить плейлист?", color = palette.fg, fontWeight = FontWeight.Bold) },
            text = { Text("Плейлист «${playlist.title}» будет удалён без возможности восстановления.", color = palette.fg80) },
            confirmButton = {
                Button(
                    onClick = {
                        showDeleteConfirm = false
                        scope.launch {
                            if (playlistsRepository.deletePlaylist(playlist.kind)) {
                                onBack()
                            }
                        }
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = FlowDesignTokens.HeartRed, contentColor = Color.White)
                ) {
                    Text("Удалить")
                }
            },
            dismissButton = {
                TextButton(onClick = { showDeleteConfirm = false }) {
                    Text("Отмена", color = palette.fg60)
                }
            }
        )
    }
}

@Composable
private fun PlaylistTrackItem(
    track: com.flow.yandexmusic.domain.model.YMTrack,
    idx: Int,
    tracks: List<com.flow.yandexmusic.domain.model.YMTrack>,
    resolvedPlaylist: com.flow.yandexmusic.domain.model.YMPlaylist,
    playlistsRepository: PlaylistsRepository,
    coordinator: TrackRowCoordinator
) {
    val scope = rememberCoroutineScope()
    val likedIds by coordinator.likesRepository.likedTrackIds.collectAsStateWithLifecycle()
    val currentTrack by coordinator.playbackController.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by coordinator.playbackController.isPlaying.collectAsStateWithLifecycle()
    val isWaveMode by coordinator.playbackController.isWaveMode.collectAsStateWithLifecycle()
    val showAIBadges by coordinator.aiMetadataStore.isShowingAIBadges.collectAsStateWithLifecycle()

    val isCur = currentTrack?.cleanTrackId == track.cleanTrackId
    TrackRow(
        track = track,
        isCurrent = isCur,
        isPlaying = isCur && isPlaying,
        isLiked = likedIds.contains(track.cleanTrackId),
        isWaveMode = isWaveMode,
        aiMetadataStore = coordinator.aiMetadataStore,
        offlineManager = coordinator.offlineManager,
        showAIBadges = showAIBadges,
        onClick = {
            coordinator.playbackController.playQueue(tracks, startIndex = idx, enableShuffle = false)
        },
        onToggleLike = { coordinator.toggleLike(track) },
        onPlayNext = { coordinator.playNext(track) },
        onAddToQueue = { coordinator.addToQueue(track) },
        onStartWaveFromTrack = { coordinator.startWaveFromTrack(track) },
        onAddToActiveWave = { coordinator.addToActiveWave(listOf(track)) },
        onAddToPlaylist = { coordinator.openPlaylistPicker(listOf(track)) },
        onNavigateArtist = coordinator.onNavigateArtist,
        onNavigateAlbum = coordinator.onNavigateAlbum,
        onRemoveFromPlaylist = {
            scope.launch {
                playlistsRepository.removeTrack(resolvedPlaylist, track, atIndexHint = idx)
            }
        }
    )
}
