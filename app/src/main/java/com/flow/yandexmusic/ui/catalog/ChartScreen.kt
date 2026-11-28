package com.flow.yandexmusic.ui.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material3.CircularProgressIndicator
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
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.repository.CatalogRepository
import com.flow.yandexmusic.domain.model.YMChartItem
import com.flow.yandexmusic.ui.components.FlowDetailActionToolbar
import com.flow.yandexmusic.ui.components.FlowHeroGradientBackdrop
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.TrackRow
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch

@Composable
fun ChartScreen(
    catalogRepository: CatalogRepository,
    coordinator: TrackRowCoordinator,
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

    var chartItems by remember { mutableStateOf<List<YMChartItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }

    fun reload() {
        scope.launch {
            isLoading = true
            chartItems = runCatching { catalogRepository.fetchChart() }.getOrDefault(emptyList())
            isLoading = false
        }
    }

    LaunchedEffect(Unit) { reload() }

    val tracks = remember(chartItems) { chartItems.mapNotNull { it.track } }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        FlowHeroGradientBackdrop(
            dominantColor = palette.accent,
            modifier = Modifier
                .fillMaxWidth()
                .height(270.dp)
        )

        Column(modifier = Modifier.fillMaxSize()) {
            FlowScreenHeader(
                title = "Чарт Яндекс Музыки",
                subtitle = "Топ треков прямо сейчас",
                onBack = onBack
            ) {
                FlowTonalIconButton(
                    icon = Icons.Filled.Refresh,
                    contentDescription = "Обновить",
                    onClick = ::reload,
                    size = 38.dp
                )
            }

            if (isLoading && chartItems.isEmpty()) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
                return@Column
            }

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp)
            ) {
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
                    playEnabled = tracks.isNotEmpty()
                ) {
                    Text(
                        text = "${tracks.size} позиций",
                        fontSize = 13.sp,
                        color = palette.fg60
                    )
                }
            }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                itemsIndexed(
                    items = chartItems,
                    key = { _, item -> item.id },
                    contentType = { _, _ -> "track" }
                ) { idx, item ->
                    val track = item.track ?: return@itemsIndexed
                    ChartTrackItem(
                        track = track,
                        rank = item.chart?.safePosition?.takeIf { it > 0 } ?: (idx + 1),
                        tracks = tracks,
                        coordinator = coordinator
                    )
                }
            }
        }
    }
}

@Composable
private fun ChartTrackItem(
    track: com.flow.yandexmusic.domain.model.YMTrack,
    rank: Int,
    tracks: List<com.flow.yandexmusic.domain.model.YMTrack>,
    coordinator: TrackRowCoordinator
) {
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
        leadingRank = rank,
        showAIBadges = showAIBadges,
        onClick = {
            val validIdx = tracks.indexOfFirst { it.cleanTrackId == track.cleanTrackId }.coerceAtLeast(0)
            coordinator.playbackController.playQueue(tracks, startIndex = validIdx, enableShuffle = false)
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
