package com.flow.yandexmusic.ui.library

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.Checklist
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.audio.state.QueueContinuationSource
import com.flow.yandexmusic.ui.components.FlowDetailActionToolbar
import com.flow.yandexmusic.ui.components.FlowHeroGradientBackdrop
import com.flow.yandexmusic.ui.components.FlowSearchField
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.TrackRow
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.components.buildStableTrackKeys
import com.flow.yandexmusic.ui.components.flowSafeTopPadding
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch

@Composable
fun FavoritesScreen(
    coordinator: TrackRowCoordinator
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

    val likedTracks by coordinator.likesRepository.likedTracks.collectAsStateWithLifecycle()
    val isSyncing by coordinator.likesRepository.isSyncing.collectAsStateWithLifecycle()
    val isLoadingMore by coordinator.likesRepository.isLoadingMore.collectAsStateWithLifecycle()
    val hasMoreLikes by coordinator.likesRepository.hasMoreLikes.collectAsStateWithLifecycle()

    var filterQuery by remember { mutableStateOf("") }
    var selectionMode by remember { mutableStateOf(false) }
    var selectedIds by remember { mutableStateOf(emptySet<String>()) }

    LaunchedEffect(Unit) {
        if (likedTracks.isEmpty() && !isSyncing) {
            coordinator.likesRepository.syncLikes()
        }
    }

    val loadedTracks = remember(likedTracks) {
        likedTracks.filter { !it.isPlaceholder && !it.isSpacer }
    }

    val filteredTracks = remember(likedTracks, filterQuery) {
        val q = filterQuery.trim().lowercase()
        if (q.isEmpty()) {
            likedTracks
        } else {
            likedTracks.filter {
                !it.isPlaceholder && (
                    it.displayTitle.lowercase().contains(q) ||
                        it.artistsString.lowercase().contains(q)
                    )
            }
        }
    }

    val trackKeys = remember(filteredTracks) { buildStableTrackKeys(filteredTracks) }
    val listState = rememberLazyListState()

    LaunchedEffect(listState, filteredTracks, isLoadingMore) {
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.map { it.index }
        }.collect { visibleIndices ->
            if (visibleIndices.isNotEmpty()) {
                val firstPlaceholderIdx = visibleIndices
                    .map { it - 1 }
                    .firstOrNull { idx -> filteredTracks.getOrNull(idx)?.isPlaceholder == true }
                if (firstPlaceholderIdx != null) {
                    val targetTrack = filteredTracks[firstPlaceholderIdx]
                    val realIdx = likedTracks.indexOfFirst { it.cleanTrackId == targetTrack.cleanTrackId }
                        .let { if (it >= 0) it else firstPlaceholderIdx }
                    coordinator.likesRepository.loadMoreLikedTracks(
                        batchSize = 50,
                        preferredStartIndex = realIdx
                    )
                }
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        // Edge-to-edge backdrop bleeding behind status bar & display cutout
        FlowHeroGradientBackdrop(
            dominantColor = FlowDesignTokens.HeartRed,
            modifier = Modifier
                .fillMaxWidth()
                .height(340.dp)
        )

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 24.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            // Airy scrolling Hero Header + Toolbar
            item(key = "favorites_header", contentType = "header") {
                FavoritesHeaderSection(
                    palette = palette,
                    tracksCount = likedTracks.size,
                    filterQuery = filterQuery,
                    onFilterQueryChange = { filterQuery = it },
                    selectionMode = selectionMode,
                    selectedIds = selectedIds,
                    loadedTracks = loadedTracks,
                    coordinator = coordinator,
                    onToggleSelectionMode = {
                        selectionMode = !selectionMode
                        if (!selectionMode) selectedIds = emptySet()
                    },
                    onClearSelection = {
                        selectionMode = false
                        selectedIds = emptySet()
                    }
                )
            }

            if (isSyncing && likedTracks.isEmpty()) {
                item(key = "favorites_syncing", contentType = "loader") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 48.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = palette.accent)
                    }
                }
            } else {
                itemsIndexed(
                    items = filteredTracks,
                    key = { idx, _ -> trackKeys[idx] },
                    contentType = { _, _ -> "track" }
                ) { _, track ->
                    val cleanId = track.cleanTrackId
                    Box(modifier = Modifier.padding(horizontal = 10.dp)) {
                        FavoritesTrackItem(
                            track = track,
                            cleanId = cleanId,
                            coordinator = coordinator,
                            loadedTracks = loadedTracks,
                            selectionMode = selectionMode,
                            isSelected = selectedIds.contains(cleanId),
                            onToggleSelect = {
                                selectedIds = if (selectedIds.contains(cleanId)) {
                                    selectedIds - cleanId
                                } else {
                                    selectedIds + cleanId
                                }
                            }
                        )
                    }
                }

                if (hasMoreLikes || isLoadingMore) {
                    item(key = "favorites_load_more", contentType = "loader") {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(16.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            if (isLoadingMore) {
                                CircularProgressIndicator(
                                    modifier = Modifier.size(22.dp),
                                    strokeWidth = 2.dp,
                                    color = palette.accent
                                )
                            } else {
                                OutlinedButton(
                                    onClick = {
                                        scope.launch { coordinator.likesRepository.loadMoreLikedTracks(50) }
                                    },
                                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius)
                                ) {
                                    Text("Загрузить ещё 50", color = palette.fg)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FavoritesTrackItem(
    track: com.flow.yandexmusic.domain.model.YMTrack,
    cleanId: String,
    coordinator: TrackRowCoordinator,
    loadedTracks: List<com.flow.yandexmusic.domain.model.YMTrack>,
    selectionMode: Boolean,
    isSelected: Boolean,
    onToggleSelect: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val likedIds by coordinator.likesRepository.likedTrackIds.collectAsStateWithLifecycle()
    val currentTrack by coordinator.playbackController.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by coordinator.playbackController.isPlaying.collectAsStateWithLifecycle()
    val isWaveMode by coordinator.playbackController.isWaveMode.collectAsStateWithLifecycle()
    val showAIBadges by coordinator.aiMetadataStore.isShowingAIBadges.collectAsStateWithLifecycle()

    val isCur = currentTrack?.cleanTrackId == cleanId
    TrackRow(
        track = track,
        isCurrent = isCur,
        isPlaying = isCur && isPlaying,
        isLiked = likedIds.contains(cleanId),
        isWaveMode = isWaveMode,
        aiMetadataStore = coordinator.aiMetadataStore,
        offlineManager = coordinator.offlineManager,
        selectionMode = selectionMode,
        isSelected = isSelected,
        onToggleSelect = onToggleSelect,
        showAIBadges = showAIBadges,
        onClick = {
            scope.launch {
                val slice = coordinator.likesRepository.prepareFavoritesPlaybackSlice(track.id)
                if (slice != null && slice.tracks.isNotEmpty()) {
                    coordinator.playbackController.playQueue(
                        tracks = slice.tracks,
                        startIndex = slice.startIndex,
                        enableShuffle = false,
                        continuation = QueueContinuationSource.FavoritesFromIndex(slice.nextOffset)
                    )
                } else {
                    val fallbackIdx = loadedTracks.indexOfFirst { it.cleanTrackId == cleanId }.coerceAtLeast(0)
                    if (loadedTracks.isNotEmpty()) {
                        coordinator.playbackController.playQueue(
                            tracks = loadedTracks,
                            startIndex = fallbackIdx,
                            enableShuffle = false,
                            continuation = QueueContinuationSource.FavoritesSequential
                        )
                    }
                }
            }
        },
        onToggleLike = { coordinator.toggleLike(track) },
        onPlayNext = { coordinator.playNext(track) },
        onAddToQueue = { coordinator.addToQueue(track) },
        onStartWaveFromTrack = { coordinator.startWaveFromTrack(track) },
        onAddToActiveWave = { coordinator.addToActiveWave(listOf(track)) },
        onAddToPlaylist = { coordinator.openPlaylistPicker(listOf(track)) },
        onNavigateArtist = coordinator.onNavigateArtist,
        onNavigateAlbum = coordinator.onNavigateAlbum
    )
}

@Composable
private fun FavoritesHeaderSection(
    palette: com.flow.yandexmusic.ui.theme.FlowPalette,
    tracksCount: Int,
    filterQuery: String,
    onFilterQueryChange: (String) -> Unit,
    selectionMode: Boolean,
    selectedIds: Set<String>,
    loadedTracks: List<com.flow.yandexmusic.domain.model.YMTrack>,
    coordinator: TrackRowCoordinator,
    onToggleSelectionMode: () -> Unit,
    onClearSelection: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val isWaveMode by coordinator.playbackController.isWaveMode.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .flowSafeTopPadding()
            .padding(horizontal = 20.dp)
            .padding(top = 14.dp, bottom = 14.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        // Top action row
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Коллекция",
                fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 0.4.sp,
                color = palette.fg60
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FlowTonalIconButton(
                    icon = if (selectionMode) Icons.Filled.Close else Icons.Filled.Checklist,
                    contentDescription = "Выбор треков",
                    onClick = onToggleSelectionMode,
                    size = 38.dp,
                    tint = if (selectionMode) palette.accent else palette.fg80,
                    containerColor = if (selectionMode) palette.accent.copy(alpha = 0.16f) else palette.surfaceComponent
                )
                FlowTonalIconButton(
                    icon = Icons.Filled.Refresh,
                    contentDescription = "Обновить",
                    onClick = { scope.launch { coordinator.likesRepository.syncLikes() } },
                    size = 38.dp
                )
            }
        }

        // Spacious Hero Tile + Title
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            Box(
                modifier = Modifier
                    .size(76.dp)
                    .shadow(
                        elevation = 16.dp,
                        shape = RoundedCornerShape(20.dp),
                        ambientColor = FlowDesignTokens.HeartRed.copy(alpha = 0.5f),
                        spotColor = FlowDesignTokens.HeartRed.copy(alpha = 0.5f)
                    )
                    .clip(RoundedCornerShape(20.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(
                                Color(0xFFFF4D5A),
                                Color(0xFFC0267D)
                            )
                        )
                    ),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.Favorite,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(34.dp)
                )
            }

            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Text(
                    text = "Мне нравится",
                    fontSize = 28.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.6).sp,
                    color = palette.fg
                )
                Text(
                    text = "$tracksCount треков",
                    fontSize = 13.5.sp,
                    color = palette.fg60
                )
            }
        }

        FlowSearchField(
            value = filterQuery,
            onValueChange = onFilterQueryChange,
            placeholder = "Поиск в любимых треках"
        )

        if (selectionMode) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(palette.surfaceHigh)
                    .border(0.75.dp, palette.accent.copy(alpha = 0.4f), RoundedCornerShape(16.dp))
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Text(
                    text = "Выбрано: ${selectedIds.size}",
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.fg
                )
                Row {
                    if (isWaveMode) {
                        IconButton(
                            onClick = {
                                val chosen = loadedTracks.filter { selectedIds.contains(it.cleanTrackId) }
                                scope.launch {
                                    val resolved = coordinator.likesRepository.resolveTracks(chosen)
                                    coordinator.addToActiveWave(resolved)
                                    onClearSelection()
                                }
                            },
                            enabled = selectedIds.isNotEmpty()
                        ) {
                            Icon(Icons.Filled.Waves, "В активную волну", tint = palette.accent)
                        }
                    }
                    IconButton(
                        onClick = {
                            val chosen = loadedTracks.filter { selectedIds.contains(it.cleanTrackId) }
                            scope.launch {
                                val resolved = coordinator.likesRepository.resolveTracks(chosen)
                                coordinator.openPlaylistPicker(resolved)
                                onClearSelection()
                            }
                        },
                        enabled = selectedIds.isNotEmpty()
                    ) {
                        Icon(Icons.AutoMirrored.Filled.PlaylistAdd, "В плейлист", tint = palette.fg)
                    }
                    IconButton(
                        onClick = {
                            val chosen = loadedTracks.filter { selectedIds.contains(it.cleanTrackId) }
                            scope.launch {
                                val resolved = coordinator.likesRepository.resolveTracks(chosen)
                                coordinator.offlineManager.enqueueTracks(resolved)
                                onClearSelection()
                            }
                        },
                        enabled = selectedIds.isNotEmpty()
                    ) {
                        Icon(Icons.Filled.DownloadForOffline, "Скачать", tint = palette.fg)
                    }
                }
            }
        } else {
            FlowDetailActionToolbar(
                onPlay = {
                    if (loadedTracks.isNotEmpty()) {
                        coordinator.playbackController.playQueue(
                            tracks = loadedTracks,
                            startIndex = 0,
                            enableShuffle = false,
                            continuation = QueueContinuationSource.FavoritesSequential
                        )
                    }
                },
                onShuffle = {
                    scope.launch {
                        val sampled = coordinator.likesRepository.fetchRandomLikedTracksForShuffle(limit = 50)
                        if (sampled.isNotEmpty()) {
                            coordinator.playbackController.playQueue(
                                tracks = sampled,
                                startIndex = 0,
                                enableShuffle = false,
                                continuation = QueueContinuationSource.FavoritesShuffled
                            )
                        }
                    }
                },
                playEnabled = loadedTracks.isNotEmpty()
            ) {
                Text(
                    text = if (tracksCount == 0) "Синхронизация…" else "Последовательно или вперемешку",
                    fontSize = 12.5.sp,
                    color = palette.fg60
                )
            }
        }
    }
}
