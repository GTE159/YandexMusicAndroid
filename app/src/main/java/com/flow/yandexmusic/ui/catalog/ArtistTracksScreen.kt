package com.flow.yandexmusic.ui.catalog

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
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.audio.state.QueueContinuationSource
import com.flow.yandexmusic.data.repository.CatalogRepository
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.TrackRow
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.components.buildStableTrackKeys
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch

private const val ARTIST_TRACKS_PAGE_SIZE = 20

@Composable
fun ArtistTracksScreen(
    artistId: String,
    artistName: String,
    catalogRepository: CatalogRepository,
    coordinator: TrackRowCoordinator,
    onBack: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()

    var tracks by remember(artistId) { mutableStateOf<List<YMTrack>>(emptyList()) }
    var currentPage by remember(artistId) { mutableIntStateOf(0) }
    var isInitialLoading by remember(artistId) { mutableStateOf(true) }
    var isLoadingMore by remember(artistId) { mutableStateOf(false) }
    var hasMore by remember(artistId) { mutableStateOf(true) }
    var errorMessage by remember(artistId) { mutableStateOf<String?>(null) }

    suspend fun loadNextPage(isInitial: Boolean) {
        if (isLoadingMore || (!isInitial && !hasMore)) return
        if (isInitial) {
            isInitialLoading = true
            errorMessage = null
        } else {
            isLoadingMore = true
        }
        runCatching {
            catalogRepository.fetchArtistTracks(
                artistId = artistId,
                page = currentPage,
                pageSize = ARTIST_TRACKS_PAGE_SIZE
            )
        }.onSuccess { fetched ->
            if (fetched.isEmpty()) {
                hasMore = false
            } else {
                val existingIds = tracks.mapTo(HashSet()) { it.cleanTrackId }
                val uniqueNew = fetched.filter { existingIds.add(it.cleanTrackId) }
                tracks = tracks + uniqueNew
                currentPage += 1
                if (fetched.size < ARTIST_TRACKS_PAGE_SIZE) {
                    hasMore = false
                }
            }
            errorMessage = null
        }.onFailure { err ->
            if (tracks.isEmpty()) {
                errorMessage = err.message ?: "Не удалось загрузить треки"
            }
            hasMore = false
        }
        isInitialLoading = false
        isLoadingMore = false
    }

    LaunchedEffect(artistId) {
        tracks = emptyList()
        currentPage = 0
        hasMore = true
        errorMessage = null
        loadNextPage(isInitial = true)
    }

    val shouldLoadMore by remember(artistId) {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: -1
            hasMore && !isInitialLoading && !isLoadingMore && tracks.isNotEmpty() &&
                lastVisible >= (tracks.size - 5).coerceAtLeast(0)
        }
    }

    LaunchedEffect(shouldLoadMore) {
        if (shouldLoadMore) {
            loadNextPage(isInitial = false)
        }
    }

    val continuationSource = if (hasMore) {
        QueueContinuationSource.ArtistTracks(artistId, currentPage)
    } else {
        QueueContinuationSource.None
    }

    val likedIds by coordinator.likesRepository.likedTrackIds.collectAsStateWithLifecycle()
    val currentTrack by coordinator.playbackController.currentTrack.collectAsStateWithLifecycle()
    val isPlaying by coordinator.playbackController.isPlaying.collectAsStateWithLifecycle()
    val isWaveMode by coordinator.playbackController.isWaveMode.collectAsStateWithLifecycle()
    val showAIBadges by coordinator.aiMetadataStore.isShowingAIBadges.collectAsStateWithLifecycle()

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        FlowScreenHeader(
            title = "$artistName · Все треки",
            onBack = onBack
        )

        if (isInitialLoading) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = palette.accent)
            }
            return@Column
        }

        if (errorMessage != null && tracks.isEmpty()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(
                    text = errorMessage.orEmpty(),
                    color = palette.fg60,
                    fontSize = 14.sp,
                    textAlign = TextAlign.Center
                )
                Spacer(modifier = Modifier.height(14.dp))
                Button(
                    onClick = {
                        scope.launch {
                            hasMore = true
                            loadNextPage(isInitial = true)
                        }
                    },
                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                    colors = ButtonDefaults.buttonColors(
                        containerColor = palette.accent,
                        contentColor = palette.onAccent
                    )
                ) {
                    Text("Повторить", fontWeight = FontWeight.SemiBold)
                }
            }
            return@Column
        }

        if (tracks.isEmpty()) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    text = "Треки не найдены",
                    color = palette.fg60,
                    fontSize = 15.sp
                )
            }
            return@Column
        }

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Button(
                onClick = {
                    coordinator.playbackController.playQueue(
                        tracks = tracks,
                        startIndex = 0,
                        enableShuffle = false,
                        continuation = continuationSource
                    )
                },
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
                Spacer(modifier = Modifier.width(6.dp))
                Text("Слушать всё", fontWeight = FontWeight.SemiBold)
            }
            OutlinedButton(
                onClick = {
                    coordinator.playbackController.playQueue(
                        tracks = tracks,
                        startIndex = 0,
                        enableShuffle = true,
                        continuation = continuationSource
                    )
                },
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                modifier = Modifier
                    .weight(1f)
                    .height(44.dp)
            ) {
                Icon(Icons.Filled.Shuffle, null, modifier = Modifier.size(17.dp), tint = palette.accent)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Перемешать", color = palette.fg, fontWeight = FontWeight.SemiBold)
            }
        }

        val trackKeys = remember(tracks) { buildStableTrackKeys(tracks) }

        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            itemsIndexed(
                items = tracks,
                key = { idx, _ -> trackKeys[idx] },
                contentType = { _, _ -> "track" }
            ) { idx, track ->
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
                            continuation = continuationSource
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

            if (isLoadingMore) {
                item(key = "artist_tracks_loading_more", contentType = "loading") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(vertical = 16.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(24.dp),
                            strokeWidth = 2.5.dp,
                            color = palette.accent
                        )
                    }
                }
            }
        }
    }
}
