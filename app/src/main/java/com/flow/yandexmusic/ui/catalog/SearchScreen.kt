package com.flow.yandexmusic.ui.catalog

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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.audio.state.QueueContinuationSource
import com.flow.yandexmusic.data.repository.SearchRepository
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMFullSearchResult
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowScreenHeader
import com.flow.yandexmusic.ui.components.FlowSearchField
import com.flow.yandexmusic.ui.components.FlowSectionTitle
import com.flow.yandexmusic.ui.components.TrackRow
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.components.buildStableTrackKeys
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

@Composable
fun SearchScreen(
    searchRepository: SearchRepository,
    coordinator: TrackRowCoordinator,
    onOpenChart: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

    var query by remember { mutableStateOf("") }
    var result by remember { mutableStateOf(YMFullSearchResult()) }
    var currentPage by remember { mutableIntStateOf(0) }
    var hasMore by remember { mutableStateOf(false) }
    var isSearching by remember { mutableStateOf(false) }
    var isLoadingMore by remember { mutableStateOf(false) }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(query) {
        val trimmed = query.trim()
        if (trimmed.isEmpty()) {
            result = YMFullSearchResult()
            currentPage = 0
            hasMore = false
            isSearching = false
            errorMsg = null
            return@LaunchedEffect
        }
        delay(350L)
        isSearching = true
        errorMsg = null
        try {
            val fresh = searchRepository.searchAll(trimmed, page = 0)
            result = fresh
            currentPage = 0
            hasMore = fresh.tracks.size >= 15
        } catch (t: Throwable) {
            errorMsg = "Ошибка поиска: ${t.message ?: t::class.java.simpleName}"
        } finally {
            isSearching = false
        }
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        FlowScreenHeader(title = "Поиск")

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .padding(bottom = 12.dp)
        ) {
            FlowSearchField(
                value = query,
                onValueChange = { query = it },
                placeholder = "Треки, артисты, альбомы"
            )
        }

        if (query.isBlank()) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(18.dp))
                        .background(
                            Brush.linearGradient(
                                colors = listOf(
                                    palette.accent.copy(alpha = if (palette.isLight) 0.22f else 0.28f),
                                    palette.surface
                                )
                            )
                        )
                        .border(0.75.dp, palette.accent.copy(alpha = 0.35f), RoundedCornerShape(18.dp))
                        .clickable(onClick = onOpenChart)
                        .padding(18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(14.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(palette.accent.copy(alpha = 0.20f)),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(Icons.Filled.Leaderboard, null, tint = palette.accent, modifier = Modifier.size(28.dp))
                    }
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                        Text(
                            text = "Чарт Яндекс Музыки",
                            fontSize = 16.5.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.fg
                        )
                        Text(
                            text = "Самые популярные треки прямо сейчас",
                            fontSize = 12.5.sp,
                            color = palette.fg60
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = palette.fg60
                    )
                }

                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    contentAlignment = Alignment.Center
                ) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Search,
                            contentDescription = null,
                            tint = palette.fg40,
                            modifier = Modifier.size(38.dp)
                        )
                        Text(
                            text = "Найдите любимую музыку",
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = palette.fg60
                        )
                        Text(
                            text = "Введите название трека, альбома или имя исполнителя",
                            fontSize = 12.5.sp,
                            color = palette.fg40,
                            textAlign = TextAlign.Center
                        )
                    }
                }
            }
            return@Column
        }

        if (isSearching) {
            Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = palette.accent)
            }
            return@Column
        }

        if (!errorMsg.isNullOrBlank()) {
            Text(
                text = errorMsg.orEmpty(),
                color = FlowDesignTokens.HeartRed,
                fontSize = 13.sp,
                modifier = Modifier.padding(16.dp)
            )
        }

        val trackKeys = remember(result.tracks) { buildStableTrackKeys(result.tracks) }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            if (result.artists.isNotEmpty()) {
                item(key = "search_artists", contentType = "section") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        FlowSectionTitle(
                            title = "Исполнители",
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            items(result.artists, key = { it.id }) { artist ->
                                Column(
                                    modifier = Modifier
                                        .width(90.dp)
                                        .clickable { coordinator.onNavigateArtist(artist.id) },
                                    horizontalAlignment = Alignment.CenterHorizontally
                                ) {
                                    CoverImage(
                                        coverUri = artist.coverUri,
                                        size = YMCoverSize.MEDIUM,
                                        shape = CircleShape,
                                        modifier = Modifier.size(80.dp)
                                    )
                                    Spacer(modifier = Modifier.height(7.dp))
                                    Text(
                                        text = artist.name,
                                        fontSize = 12.5.sp,
                                        fontWeight = FontWeight.Medium,
                                        color = palette.fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                        textAlign = TextAlign.Center
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (result.albums.isNotEmpty()) {
                item(key = "search_albums", contentType = "section") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        FlowSectionTitle(
                            title = "Альбомы",
                            modifier = Modifier.padding(horizontal = 16.dp)
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 16.dp),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            items(result.albums, key = { it.id }) { album ->
                                Column(
                                    modifier = Modifier
                                        .width(132.dp)
                                        .clickable { coordinator.onNavigateAlbum(album.id) }
                                ) {
                                    CoverImage(
                                        coverUri = album.coverUri,
                                        size = YMCoverSize.MEDIUM,
                                        cornerRadius = 14.dp,
                                        modifier = Modifier.size(132.dp)
                                    )
                                    Spacer(modifier = Modifier.height(7.dp))
                                    Text(
                                        text = album.title,
                                        fontSize = 13.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.fg,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    album.year?.let { y ->
                                        Text(text = y.toString(), fontSize = 11.5.sp, color = palette.fg60)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            if (result.tracks.isNotEmpty()) {
                item(key = "search_tracks_title", contentType = "section") {
                    FlowSectionTitle(
                        title = "Треки",
                        modifier = Modifier.padding(horizontal = 16.dp)
                    )
                }
                itemsIndexed(
                    items = result.tracks,
                    key = { idx, _ -> trackKeys[idx] },
                    contentType = { _, _ -> "track" }
                ) { idx, track ->
                    Box(modifier = Modifier.padding(horizontal = 8.dp)) {
                        SearchTrackItem(
                            track = track,
                            idx = idx,
                            tracks = result.tracks,
                            query = query,
                            currentPage = currentPage,
                            coordinator = coordinator
                        )
                    }
                }
            }

            if (hasMore) {
                item(key = "search_load_more", contentType = "loader") {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        contentAlignment = Alignment.Center
                    ) {
                        if (isLoadingMore) {
                            CircularProgressIndicator(modifier = Modifier.size(22.dp), strokeWidth = 2.dp, color = palette.accent)
                        } else {
                            OutlinedButton(
                                onClick = {
                                    isLoadingMore = true
                                    val nextPage = currentPage + 1
                                    scope.launch {
                                        val extra = runCatching {
                                            searchRepository.searchTracks(query.trim(), page = nextPage)
                                        }.getOrDefault(emptyList())
                                        if (extra.isNotEmpty()) {
                                            val seen = result.tracks.map { it.cleanTrackId }.toHashSet()
                                            val merged = result.tracks + extra.filter { seen.add(it.cleanTrackId) }
                                            result = result.copy(tracks = merged)
                                            currentPage = nextPage
                                            hasMore = extra.size >= 10
                                        } else {
                                            hasMore = false
                                        }
                                        isLoadingMore = false
                                    }
                                },
                                shape = RoundedCornerShape(FlowDesignTokens.PillRadius)
                            ) {
                                Text("Загрузить ещё", color = palette.fg)
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SearchTrackItem(
    track: com.flow.yandexmusic.domain.model.YMTrack,
    idx: Int,
    tracks: List<com.flow.yandexmusic.domain.model.YMTrack>,
    query: String,
    currentPage: Int,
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
        showAIBadges = showAIBadges,
        onClick = {
            coordinator.playbackController.playQueue(
                tracks = tracks,
                startIndex = idx,
                enableShuffle = false,
                continuation = QueueContinuationSource.Search(query.trim(), currentPage + 1)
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
