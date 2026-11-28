package com.flow.yandexmusic.ui.catalog

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.data.repository.CatalogRepository
import com.flow.yandexmusic.domain.model.YMAlbumWithTracks
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowDetailActionToolbar
import com.flow.yandexmusic.ui.components.FlowHeroGradientBackdrop
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.TrackRow
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.components.buildStableTrackKeys
import com.flow.yandexmusic.ui.components.rememberCoverAccentColor
import com.flow.yandexmusic.ui.theme.FlowTheme

@Composable
fun AlbumScreen(
    albumId: String,
    catalogRepository: CatalogRepository,
    coordinator: TrackRowCoordinator,
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette

    var album by remember(albumId) { mutableStateOf<YMAlbumWithTracks?>(null) }
    var isLoading by remember(albumId) { mutableStateOf(true) }

    LaunchedEffect(albumId) {
        isLoading = true
        album = runCatching { catalogRepository.fetchAlbumWithTracks(albumId) }.getOrNull()
        isLoading = false
    }

    val coverColor by rememberCoverAccentColor(
        coverUri = album?.coverUri,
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
                title = album?.title ?: "Альбом",
                onBack = onBack
            ) {
                if (album != null) {
                    FlowTonalIconButton(
                        icon = Icons.Filled.DownloadForOffline,
                        contentDescription = "Скачать альбом",
                        onClick = { coordinator.offlineManager.enqueueTracks(album!!.allTracks) },
                        size = 38.dp
                    )
                }
            }

            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
                return@Column
            }

            val resolvedAlbum = album ?: return@Column
            val allTracks = remember(resolvedAlbum) { resolvedAlbum.allTracks }
            val trackKeys = remember(allTracks) { buildStableTrackKeys(allTracks) }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(horizontal = 10.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                item(key = "album_header", contentType = "header") {
                    AlbumHeaderSection(
                        resolvedAlbum = resolvedAlbum,
                        allTracks = allTracks,
                        coverColor = coverColor,
                        coordinator = coordinator
                    )
                }

                itemsIndexed(
                    items = allTracks,
                    key = { idx, _ -> trackKeys[idx] },
                    contentType = { _, _ -> "track" }
                ) { idx, track ->
                    AlbumTrackItem(
                        track = track,
                        idx = idx,
                        allTracks = allTracks,
                        coordinator = coordinator
                    )
                }
            }
        }
    }
}

@Composable
private fun AlbumHeaderSection(
    resolvedAlbum: YMAlbumWithTracks,
    allTracks: List<com.flow.yandexmusic.domain.model.YMTrack>,
    coverColor: androidx.compose.ui.graphics.Color,
    coordinator: TrackRowCoordinator
) {
    val palette = FlowTheme.palette
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 8.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Box(
            modifier = Modifier
                .size(180.dp)
                .shadow(
                    elevation = 18.dp,
                    shape = RoundedCornerShape(18.dp),
                    ambientColor = coverColor.copy(alpha = 0.55f),
                    spotColor = coverColor.copy(alpha = 0.55f)
                )
        ) {
            CoverImage(
                coverUri = resolvedAlbum.coverUri,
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
                text = resolvedAlbum.title,
                fontSize = 22.sp,
                fontWeight = FontWeight.ExtraBold,
                letterSpacing = (-0.4).sp,
                color = palette.fg,
                textAlign = TextAlign.Center
            )
            val primaryArtist = resolvedAlbum.artists.firstOrNull()
            Text(
                text = resolvedAlbum.artistsString,
                fontSize = 15.sp,
                fontWeight = FontWeight.SemiBold,
                color = palette.accent,
                modifier = Modifier.clickable(enabled = primaryArtist != null) {
                    primaryArtist?.let { coordinator.onNavigateArtist(it.id) }
                }
            )
            Text(
                text = resolvedAlbum.formattedInfo,
                fontSize = 12.5.sp,
                color = palette.fg60,
                textAlign = TextAlign.Center
            )
        }

        FlowDetailActionToolbar(
            onPlay = {
                if (allTracks.isNotEmpty()) {
                    coordinator.playbackController.playQueue(allTracks, startIndex = 0, enableShuffle = false)
                }
            },
            onShuffle = {
                if (allTracks.isNotEmpty()) {
                    coordinator.playbackController.playQueue(allTracks, startIndex = 0, enableShuffle = true)
                }
            },
            playEnabled = allTracks.isNotEmpty(),
            modifier = Modifier.padding(top = 4.dp, bottom = 6.dp)
        ) {
            FlowTonalIconButton(
                icon = Icons.Filled.DownloadForOffline,
                contentDescription = "Скачать альбом",
                onClick = { coordinator.offlineManager.enqueueTracks(allTracks) },
                size = 44.dp,
                enabled = allTracks.isNotEmpty()
            )
        }
    }
}

@Composable
private fun AlbumTrackItem(
    track: com.flow.yandexmusic.domain.model.YMTrack,
    idx: Int,
    allTracks: List<com.flow.yandexmusic.domain.model.YMTrack>,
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
        leadingRank = idx + 1,
        showAIBadges = showAIBadges,
        onClick = {
            coordinator.playbackController.playQueue(allTracks, startIndex = idx, enableShuffle = false)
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
