package com.flow.yandexmusic.ui.catalog

import androidx.compose.foundation.background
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.audio.state.QueueContinuationSource
import com.flow.yandexmusic.data.repository.CatalogRepository
import com.flow.yandexmusic.domain.model.YMArtistBriefInfo
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowHeroGradientBackdrop
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowSectionTitle
import com.flow.yandexmusic.ui.components.TrackRow
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.components.buildStableTrackKeys
import com.flow.yandexmusic.ui.components.rememberCoverAccentColor
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme

@Composable
fun ArtistScreen(
    artistId: String,
    catalogRepository: CatalogRepository,
    coordinator: TrackRowCoordinator,
    onOpenAllTracks: (String, String) -> Unit = { _, _ -> },
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette

    var info by remember(artistId) { mutableStateOf<YMArtistBriefInfo?>(null) }
    var isLoading by remember(artistId) { mutableStateOf(true) }

    LaunchedEffect(artistId) {
        isLoading = true
        info = runCatching { catalogRepository.fetchArtistBriefInfo(artistId) }.getOrNull()
        isLoading = false
    }

    val coverColor by rememberCoverAccentColor(
        coverUri = info?.artist?.coverUri,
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
                title = info?.artist?.name ?: "Исполнитель",
                onBack = onBack
            )

            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
                return@Column
            }

            val details = info ?: return@Column
            val tracks = details.popularTracks
            val trackKeys = remember(tracks) { buildStableTrackKeys(tracks) }

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                item(key = "artist_header", contentType = "header") {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        Box(
                            modifier = Modifier
                                .size(136.dp)
                                .shadow(
                                    elevation = 18.dp,
                                    shape = CircleShape,
                                    ambientColor = coverColor.copy(alpha = 0.55f),
                                    spotColor = coverColor.copy(alpha = 0.55f)
                                )
                        ) {
                            CoverImage(
                                coverUri = details.artist.coverUri,
                                size = YMCoverSize.ARTWORK,
                                shape = CircleShape,
                                showBorder = false,
                                modifier = Modifier.fillMaxSize()
                            )
                        }

                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = details.artist.name,
                                fontSize = 26.sp,
                                fontWeight = FontWeight.ExtraBold,
                                letterSpacing = (-0.5).sp,
                                color = palette.fg,
                                textAlign = TextAlign.Center
                            )
                            val listeners = details.stats?.formattedListeners.orEmpty()
                            if (listeners.isNotEmpty()) {
                                Text(listeners, fontSize = 13.sp, color = palette.fg60)
                            }
                            details.description?.text?.takeIf { it.isNotBlank() }?.let { desc ->
                                Text(
                                    text = desc,
                                    fontSize = 12.5.sp,
                                    color = palette.fg60,
                                    maxLines = 3,
                                    overflow = TextOverflow.Ellipsis,
                                    textAlign = TextAlign.Center
                                )
                            }
                        }

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Button(
                                onClick = {
                                    if (tracks.isNotEmpty()) {
                                        coordinator.playbackController.playQueue(
                                            tracks = tracks,
                                            startIndex = 0,
                                            continuation = QueueContinuationSource.ArtistTracks(artistId, 1)
                                        )
                                    }
                                },
                                enabled = tracks.isNotEmpty(),
                                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp),
                                colors = ButtonDefaults.buttonColors(
                                    containerColor = palette.accent,
                                    contentColor = palette.onAccent
                                )
                            ) {
                                Icon(Icons.Filled.PlayArrow, null, modifier = Modifier.size(18.dp))
                                Spacer(modifier = Modifier.width(5.dp))
                                Text("Топ треки", fontWeight = FontWeight.SemiBold)
                            }
                            OutlinedButton(
                                onClick = {
                                    coordinator.waveSessionController.startWave(
                                        context = YMWaveContext.forArtist(details.artist)
                                    )
                                },
                                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                modifier = Modifier
                                    .weight(1f)
                                    .height(44.dp)
                            ) {
                                Icon(Icons.Filled.Waves, null, modifier = Modifier.size(17.dp), tint = palette.accent)
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Волна", color = palette.fg, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                }

                if (tracks.isNotEmpty()) {
                    item(key = "artist_tracks_title", contentType = "section") {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            FlowSectionTitle(
                                title = "Популярные треки"
                            )
                            val totalCount = details.counts?.tracks ?: 0
                            val allTracksLabel = if (totalCount > 0) "Все треки ($totalCount)" else "Все треки"
                            Row(
                                modifier = Modifier
                                    .clickable { onOpenAllTracks(artistId, details.artist.name) }
                                    .padding(vertical = 4.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = allTracksLabel,
                                    fontSize = 13.5.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    color = palette.accent
                                )
                                Icon(
                                    imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                                    contentDescription = null,
                                    tint = palette.accent,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                        }
                    }
                    itemsIndexed(
                        items = tracks,
                        key = { idx, _ -> trackKeys[idx] },
                        contentType = { _, _ -> "track" }
                    ) { idx, track ->
                        Box(modifier = Modifier.padding(horizontal = 8.dp)) {
                            ArtistTrackItem(
                                track = track,
                                idx = idx,
                                artistId = artistId,
                                tracks = tracks,
                                coordinator = coordinator
                            )
                        }
                    }
                }

                val allAlbums = (details.albums + details.alsoAlbums).distinctBy { it.id }
                if (allAlbums.isNotEmpty()) {
                    item(key = "artist_albums", contentType = "section") {
                        Spacer(modifier = Modifier.height(6.dp))
                        FlowSectionTitle(
                            title = "Альбомы и релизы",
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                        Spacer(modifier = Modifier.height(10.dp))
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(allAlbums, key = { it.id }) { album ->
                                Column(
                                    modifier = Modifier
                                        .width(134.dp)
                                        .clickable { coordinator.onNavigateAlbum(album.id) }
                                ) {
                                    CoverImage(
                                        coverUri = album.coverUri,
                                        size = YMCoverSize.MEDIUM,
                                        cornerRadius = 14.dp,
                                        modifier = Modifier.size(134.dp)
                                    )
                                    Spacer(modifier = Modifier.height(7.dp))
                                    Text(
                                        album.title,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    album.year?.let {
                                        Text(it.toString(), fontSize = 11.5.sp, color = palette.fg60)
                                    }
                                }
                            }
                        }
                        Spacer(modifier = Modifier.height(12.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistTrackItem(
    track: com.flow.yandexmusic.domain.model.YMTrack,
    idx: Int,
    artistId: String,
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
        leadingRank = idx + 1,
        showAIBadges = showAIBadges,
        onClick = {
            coordinator.playbackController.playQueue(
                tracks = tracks,
                startIndex = idx,
                continuation = QueueContinuationSource.ArtistTracks(artistId, 1)
            )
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
