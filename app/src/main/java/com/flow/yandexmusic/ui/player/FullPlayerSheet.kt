package com.flow.yandexmusic.ui.player

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DownloadDone
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Equalizer
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.LaptopMac
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.Lyrics
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.RepeatOne
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.ThumbDown
import androidx.compose.material.icons.filled.ThumbUp
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.compositeOver
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.flow.yandexmusic.audio.state.FlowRepeatMode
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.audio.state.PlaybackProgressTracker
import com.flow.yandexmusic.data.offline.OfflineDownloadManager
import com.flow.yandexmusic.data.repository.CatalogRepository
import com.flow.yandexmusic.data.repository.TrackAIMetadataStore
import com.flow.yandexmusic.data.rotor.WaveSessionController
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMSyncedLyrics
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveTuningSignal
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowPillChip
import com.flow.yandexmusic.ui.components.FlowSyncOutputBadgePill
import com.flow.yandexmusic.ui.components.FlowSyncStatusBanner
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.TrackAIBadgeChip
import com.flow.yandexmusic.ui.components.flowSafeTopPadding
import com.flow.yandexmusic.ui.components.rememberCoverAccentColor
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.delay
import java.util.Locale
import kotlin.math.roundToInt

private enum class FullPlayerTab(val title: String) {
    COVER("Плеер"),
    LYRICS("Текст"),
    WAVE("Волна"),
    QUEUE("Очередь")
}

@Composable
fun MiniPlayerBar(
    playbackController: PlaybackController,
    flowSyncCoordinator: FlowSyncCoordinator,
    isCurrentLiked: Boolean,
    onExpand: () -> Unit,
    onToggleLike: () -> Unit,
    onOpenDeviceSwitcher: () -> Unit
) {
    val palette = FlowTheme.palette
    val currentTrack by playbackController.currentTrack.collectAsStateWithLifecycle()
    val track = currentTrack ?: return
    val isPlaying by playbackController.isPlaying.collectAsStateWithLifecycle()
    val isLoading by playbackController.isLoading.collectAsStateWithLifecycle()
    val isRemote by playbackController.isRemoteControlledFlow.collectAsStateWithLifecycle()
    val remoteOwner by playbackController.remoteOwnerName.collectAsStateWithLifecycle()
    val remoteOutput by playbackController.remoteOutputInfo.collectAsStateWithLifecycle()
    val connectedPeer by flowSyncCoordinator.connectedPeer.collectAsStateWithLifecycle()

    val coverColor by rememberCoverAccentColor(
        coverUri = track.effectiveCoverUri,
        offlineTrackId = track.cleanTrackId,
        fallback = palette.playerBg
    )
    val tintAlpha = if (palette.isLight) 0.14f else 0.28f
    val cardBg = coverColor.copy(alpha = tintAlpha).compositeOver(palette.playerBg)
    var dragAccumulated by remember { mutableFloatStateOf(0f) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .shadow(
                elevation = 12.dp,
                shape = RoundedCornerShape(22.dp),
                ambientColor = palette.playerBarShadow,
                spotColor = palette.playerBarShadow
            )
            .clip(RoundedCornerShape(22.dp))
            .background(cardBg)
            .border(0.75.dp, palette.borderHover.copy(alpha = 0.6f), RoundedCornerShape(22.dp))
            .pointerInput(track.cleanTrackId) {
                detectHorizontalDragGestures(
                    onDragStart = { dragAccumulated = 0f },
                    onHorizontalDrag = { _, dragAmount -> dragAccumulated += dragAmount },
                    onDragEnd = {
                        if (dragAccumulated < -90f) {
                            playbackController.next()
                        } else if (dragAccumulated > 90f) {
                            playbackController.previous()
                        }
                        dragAccumulated = 0f
                    }
                )
            }
            .clickable { onExpand() }
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            CoverImage(
                coverUri = track.effectiveCoverUri,
                size = YMCoverSize.SMALL,
                cornerRadius = 10.dp,
                offlineTrackId = track.cleanTrackId,
                modifier = Modifier.size(44.dp)
            )
            Spacer(modifier = Modifier.width(10.dp))
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(1.dp)
            ) {
                Text(
                    text = track.displayTitle,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = track.artistsString,
                    fontSize = 12.sp,
                    color = palette.fg60,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                if (isRemote) {
                    val macLabel = remoteOwner ?: connectedPeer?.peerName ?: "Mac"
                    val outLabel = remoteOutput?.deviceName?.let { " · $it" }.orEmpty()
                    Text(
                        text = "Играет на $macLabel$outLabel",
                        fontSize = 10.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = palette.accent,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            if (isRemote || connectedPeer != null) {
                IconButton(onClick = onOpenDeviceSwitcher, modifier = Modifier.size(34.dp)) {
                    Icon(
                        imageVector = Icons.Filled.LaptopMac,
                        contentDescription = "Устройство вывода",
                        tint = if (isRemote) palette.accent else palette.fg60,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }

            IconButton(onClick = onToggleLike, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = if (isCurrentLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                    contentDescription = "Нравится",
                    tint = if (isCurrentLiked) FlowDesignTokens.HeartRed else palette.fg60,
                    modifier = Modifier.size(20.dp)
                )
            }

            Spacer(modifier = Modifier.width(2.dp))

            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(CircleShape)
                    .background(palette.surfaceComponentHover)
                    .clickable { playbackController.togglePlayPause() },
                contentAlignment = Alignment.Center
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(18.dp),
                        strokeWidth = 2.dp,
                        color = palette.accent
                    )
                } else {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Пауза" else "Играть",
                        tint = palette.fg,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            IconButton(onClick = { playbackController.next() }, modifier = Modifier.size(36.dp)) {
                Icon(
                    imageVector = Icons.Filled.SkipNext,
                    contentDescription = "Следующий",
                    tint = palette.fg80,
                    modifier = Modifier.size(22.dp)
                )
            }
        }

        MiniPlayerProgressHairline(progressTracker = playbackController.progressTracker)
    }
}

@Composable
private fun MiniPlayerProgressHairline(progressTracker: PlaybackProgressTracker) {
    val palette = FlowTheme.palette
    val progress by progressTracker.progress.collectAsStateWithLifecycle()
    val fraction = if (progress.durationSec > 0.0) {
        (progress.currentTimeSec / progress.durationSec).toFloat().coerceIn(0f, 1f)
    } else {
        0f
    }
    LinearProgressIndicator(
        progress = { fraction },
        modifier = Modifier
            .fillMaxWidth()
            .height(2.dp),
        color = palette.accent,
        trackColor = palette.border
    )
}

@Composable
fun FullPlayerSheet(
    playbackController: PlaybackController,
    waveSessionController: WaveSessionController,
    flowSyncCoordinator: FlowSyncCoordinator,
    catalogRepository: CatalogRepository,
    offlineManager: OfflineDownloadManager,
    aiMetadataStore: TrackAIMetadataStore,
    isCurrentLiked: Boolean,
    onDismiss: () -> Unit,
    onToggleLike: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onSaveWave: () -> Unit,
    onAddTrackToPlaylist: (YMTrack) -> Unit,
    onSaveQueueAsPlaylist: (List<YMTrack>) -> Unit,
    onNavigateArtist: (String) -> Unit,
    onNavigateAlbum: (String) -> Unit,
    onOpenDeviceSwitcher: () -> Unit
) {
    val palette = FlowTheme.palette
    val track by playbackController.currentTrack.collectAsStateWithLifecycle()
    val activeTrack = track ?: return

    val isWaveMode by playbackController.isWaveMode.collectAsStateWithLifecycle()
    var activeTab by remember { mutableStateOf(FullPlayerTab.COVER) }

    val coverColor by rememberCoverAccentColor(
        coverUri = activeTrack.effectiveCoverUri,
        offlineTrackId = activeTrack.cleanTrackId,
        fallback = palette.accent
    )

    val topAlpha = if (palette.isLight) 0.28f else 0.58f
    val midAlpha = if (palette.isLight) 0.12f else 0.30f

    var dragOffsetY by remember { mutableFloatStateOf(0f) }
    val animatedOffsetY by animateFloatAsState(
        targetValue = dragOffsetY,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "playerDragY"
    )

    // Full edge-to-edge screen surface: paints seamlessly behind notch/cutout, status bar, and nav bar
    // Consume all background taps so clicks never leak through to covered screens (lists, etc.).
    val rootInteractionSource = remember { MutableInteractionSource() }
    Box(
        modifier = Modifier
            .fillMaxSize()
            .offset { IntOffset(0, animatedOffsetY.roundToInt()) }
            .background(
                Brush.verticalGradient(
                    colorStops = arrayOf(
                        0.0f to coverColor.copy(alpha = topAlpha).compositeOver(palette.bg),
                        0.52f to coverColor.copy(alpha = midAlpha).compositeOver(palette.bg),
                        1.0f to palette.bg
                    )
                )
            )
            .clickable(
                interactionSource = rootInteractionSource,
                indication = null,
                onClick = {}
            )
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .flowSafeTopPadding()
                .navigationBarsPadding()
                .padding(horizontal = 22.dp, vertical = 8.dp)
        ) {
            // Draggable top handle + bar
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .pointerInput(Unit) {
                        detectVerticalDragGestures(
                            onDragEnd = {
                                if (dragOffsetY > 220f) {
                                    onDismiss()
                                }
                                dragOffsetY = 0f
                            },
                            onDragCancel = { dragOffsetY = 0f },
                            onVerticalDrag = { _, dragAmount ->
                                dragOffsetY = (dragOffsetY + dragAmount).coerceAtLeast(0f)
                            }
                        )
                    },
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Box(
                    modifier = Modifier
                        .padding(top = 2.dp, bottom = 10.dp)
                        .width(40.dp)
                        .height(4.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(palette.fg40.copy(alpha = 0.55f))
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    FlowTonalIconButton(
                        icon = Icons.Filled.KeyboardArrowDown,
                        contentDescription = "Свернуть",
                        onClick = onDismiss,
                        size = 40.dp,
                        tint = palette.fg
                    )

                    Row(
                        modifier = Modifier
                            .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                            .background(palette.surfaceComponent)
                            .border(0.5.dp, palette.border, RoundedCornerShape(FlowDesignTokens.PillRadius))
                            .padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(2.dp)
                    ) {
                        val tabs = if (isWaveMode) {
                            listOf(FullPlayerTab.COVER, FullPlayerTab.LYRICS, FullPlayerTab.WAVE, FullPlayerTab.QUEUE)
                        } else {
                            listOf(FullPlayerTab.COVER, FullPlayerTab.LYRICS, FullPlayerTab.QUEUE)
                        }
                        tabs.forEach { tab ->
                            val selected = tab == activeTab
                            Text(
                                text = tab.title,
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                                color = if (selected) palette.onAccent else palette.fg80,
                                modifier = Modifier
                                    .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                    .background(if (selected) palette.accent else Color.Transparent)
                                    .clickable { activeTab = tab }
                                    .padding(horizontal = 12.dp, vertical = 6.dp)
                            )
                        }
                    }

                    FlowTonalIconButton(
                        icon = Icons.Filled.Equalizer,
                        contentDescription = "Эквалайзер",
                        onClick = onOpenEqualizer,
                        size = 40.dp,
                        tint = palette.fg
                    )
                }
            }

            Spacer(modifier = Modifier.height(10.dp))

            FlowSyncStatusBanner(
                flowSyncCoordinator = flowSyncCoordinator,
                modifier = Modifier.padding(bottom = 8.dp)
            )

            when (activeTab) {
                FullPlayerTab.COVER -> CoverAndControlsTab(
                    track = activeTrack,
                    coverColor = coverColor,
                    playbackController = playbackController,
                    waveSessionController = waveSessionController,
                    flowSyncCoordinator = flowSyncCoordinator,
                    offlineManager = offlineManager,
                    aiMetadataStore = aiMetadataStore,
                    isCurrentLiked = isCurrentLiked,
                    onToggleLike = onToggleLike,
                    onAddTrackToPlaylist = { onAddTrackToPlaylist(activeTrack) },
                    onNavigateArtist = { artistId ->
                        onDismiss()
                        onNavigateArtist(artistId)
                    },
                    onNavigateAlbum = { albumId ->
                        onDismiss()
                        onNavigateAlbum(albumId)
                    },
                    onOpenDeviceSwitcher = onOpenDeviceSwitcher
                )

                FullPlayerTab.LYRICS -> LyricsTab(
                    track = activeTrack,
                    playbackController = playbackController,
                    catalogRepository = catalogRepository,
                    flowSyncCoordinator = flowSyncCoordinator,
                    progressTracker = playbackController.progressTracker,
                    onSeekToSeconds = playbackController::seekToSeconds
                )

                FullPlayerTab.WAVE -> WaveTuningTab(
                    playbackController = playbackController,
                    waveSessionController = waveSessionController,
                    currentTrack = activeTrack,
                    onSaveWave = onSaveWave
                )

                FullPlayerTab.QUEUE -> QueueTab(
                    playbackController = playbackController,
                    onSaveQueueAsPlaylist = onSaveQueueAsPlaylist
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class, ExperimentalMaterial3Api::class)
@Composable
private fun CoverAndControlsTab(
    track: YMTrack,
    coverColor: Color,
    playbackController: PlaybackController,
    waveSessionController: WaveSessionController,
    flowSyncCoordinator: FlowSyncCoordinator,
    offlineManager: OfflineDownloadManager,
    aiMetadataStore: TrackAIMetadataStore,
    isCurrentLiked: Boolean,
    onToggleLike: () -> Unit,
    onAddTrackToPlaylist: () -> Unit,
    onNavigateArtist: (String) -> Unit,
    onNavigateAlbum: (String) -> Unit,
    onOpenDeviceSwitcher: () -> Unit
) {
    val palette = FlowTheme.palette
    val isPlaying by playbackController.isPlaying.collectAsStateWithLifecycle()
    val isLoading by playbackController.isLoading.collectAsStateWithLifecycle()
    val isShuffle by playbackController.isShuffleEnabled.collectAsStateWithLifecycle()
    val repeatMode by playbackController.repeatMode.collectAsStateWithLifecycle()
    val isWaveMode by playbackController.isWaveMode.collectAsStateWithLifecycle()
    val formatBadge by playbackController.audioFormatBadge.collectAsStateWithLifecycle()
    val availableInfos by playbackController.availableStreamInfos.collectAsStateWithLifecycle()
    val errorMsg by playbackController.errorMessage.collectAsStateWithLifecycle()

    var variantMenuOpen by remember { mutableStateOf(false) }
    val clickableArtists = remember(track.artists) {
        track.artists.filter { it.id.isNotBlank() && it.id != "0" }
    }
    var showArtistPicker by remember(track.cleanTrackId) { mutableStateOf(false) }

    val coverScale by animateFloatAsState(
        targetValue = if (isPlaying) 1.0f else 0.93f,
        animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessLow),
        label = "coverScale"
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(bottom = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        // Flexible artwork container: breathes naturally on any screen height without leaving dead space below
        BoxWithConstraints(
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 8.dp),
            contentAlignment = Alignment.Center
        ) {
            val artSize = minOf(maxWidth * 0.90f, maxHeight * 0.92f)
                .coerceAtLeast(180.dp)
                .coerceAtMost(370.dp)

            Box(
                modifier = Modifier
                    .size(artSize)
                    .scale(coverScale)
                    .shadow(
                        elevation = if (isPlaying) 28.dp else 12.dp,
                        shape = RoundedCornerShape(22.dp),
                        ambientColor = coverColor.copy(alpha = 0.65f),
                        spotColor = coverColor.copy(alpha = 0.65f)
                    )
            ) {
                CoverImage(
                    coverUri = track.effectiveCoverUri,
                    size = YMCoverSize.LARGE,
                    offlineTrackId = track.cleanTrackId,
                    cornerRadius = 22.dp,
                    showBorder = false,
                    modifier = Modifier.fillMaxSize()
                )
            }
        }

        // Output device + Quality + AI credits badge row
        FlowRow(
            verticalArrangement = Arrangement.spacedBy(8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            modifier = Modifier
                .fillMaxWidth()
                .padding(bottom = 14.dp)
        ) {
            FlowSyncOutputBadgePill(
                flowSyncCoordinator = flowSyncCoordinator,
                playbackController = playbackController,
                onClick = onOpenDeviceSwitcher
            )
            if (formatBadge != null) {
                Box {
                    val b = formatBadge!!
                    val label = buildString {
                        append(b.codec)
                        if (b.bitrateKbps > 0) append(" · ${b.bitrateKbps} kbps")
                        if (b.isOffline) append(" · OFFLINE")
                        if (b.isBitPerfectUsb) append(" · USB BIT-PERFECT")
                    }
                    Text(
                        text = label,
                        fontSize = 10.5.sp,
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.SemiBold,
                        color = if (b.isLossless || b.isBitPerfectUsb) palette.accent else palette.fg60,
                        modifier = Modifier
                            .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                            .background(palette.surfaceComponent)
                            .clickable(enabled = availableInfos.size > 1) { variantMenuOpen = true }
                            .padding(horizontal = 11.dp, vertical = 5.dp)
                    )
                    DropdownMenu(
                        expanded = variantMenuOpen,
                        onDismissRequest = { variantMenuOpen = false },
                        containerColor = palette.surfaceHigh,
                        shape = RoundedCornerShape(14.dp)
                    ) {
                        availableInfos.forEach { info ->
                            DropdownMenuItem(
                                text = { Text(info.displayDescription, color = palette.fg) },
                                onClick = {
                                    variantMenuOpen = false
                                    playbackController.selectStreamVariant(info)
                                }
                            )
                        }
                    }
                }
            }
            TrackAIBadgeChip(trackId = track.cleanTrackId, store = aiMetadataStore)
        }

        // Track Title + Artist + Like
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.displayTitle,
                    fontSize = 23.sp,
                    fontWeight = FontWeight.ExtraBold,
                    letterSpacing = (-0.4).sp,
                    color = palette.fg,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = track.artistsString,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Medium,
                    color = palette.fg80,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.clickable(enabled = clickableArtists.isNotEmpty()) {
                        if (clickableArtists.size == 1) {
                            onNavigateArtist(clickableArtists.first().id)
                        } else if (clickableArtists.size > 1) {
                            showArtistPicker = true
                        }
                    }
                )
                val albumTitle = track.primaryAlbumTitle
                val albumId = track.primaryAlbumId
                if (!albumTitle.isNullOrBlank() && !albumId.isNullOrBlank()) {
                    Spacer(modifier = Modifier.height(2.dp))
                    Text(
                        text = albumTitle,
                        fontSize = 12.5.sp,
                        color = palette.fg40,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.clickable { onNavigateAlbum(albumId) }
                    )
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            FlowTonalIconButton(
                icon = if (isCurrentLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                contentDescription = "Нравится",
                onClick = onToggleLike,
                size = 46.dp,
                tint = if (isCurrentLiked) FlowDesignTokens.HeartRed else palette.fg80,
                containerColor = if (isCurrentLiked) FlowDesignTokens.HeartRed.copy(alpha = 0.16f) else palette.surfaceComponent
            )
        }

        if (isWaveMode) {
            val insight = waveSessionController.insightForTrack(track.cleanTrackId)?.formattedInsight
            if (!insight.isNullOrBlank()) {
                Spacer(modifier = Modifier.height(8.dp))
                Text(
                    text = insight,
                    fontSize = 11.5.sp,
                    color = palette.accent,
                    modifier = Modifier.fillMaxWidth()
                )
            }
        }

        if (!errorMsg.isNullOrBlank()) {
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = errorMsg.orEmpty(),
                fontSize = 12.sp,
                color = FlowDesignTokens.HeartRed,
                modifier = Modifier.fillMaxWidth()
            )
        }

        Spacer(modifier = Modifier.height(16.dp))

        // Isolated SeekBar + TimeLabels
        PlaybackSeekSection(
            progressTracker = playbackController.progressTracker,
            fallbackDurationSec = track.durationSeconds,
            onSeekCommit = playbackController::seekToSeconds
        )

        Spacer(modifier = Modifier.height(14.dp))

        // Main Transport Controls
        var flamePulsed by remember(track.cleanTrackId) { mutableStateOf(false) }
        var dislikePulsed by remember(track.cleanTrackId) { mutableStateOf(false) }
        LaunchedEffect(flamePulsed) {
            if (flamePulsed) {
                delay(320L)
                flamePulsed = false
            }
        }
        LaunchedEffect(dislikePulsed) {
            if (dislikePulsed) {
                delay(320L)
                dislikePulsed = false
            }
        }
        val flameScale by animateFloatAsState(
            targetValue = if (flamePulsed) 1.28f else 1f,
            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
            label = "flameScale"
        )
        val dislikeScale by animateFloatAsState(
            targetValue = if (dislikePulsed) 1.24f else 1f,
            animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy, stiffness = Spring.StiffnessMediumLow),
            label = "dislikeScale"
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            if (isWaveMode) {
                IconButton(
                    onClick = {
                        dislikePulsed = true
                        waveSessionController.sendTuningSignal(YMWaveTuningSignal.LESS_LIKE_THIS)
                    },
                    modifier = Modifier.scale(dislikeScale)
                ) {
                    Icon(
                        imageVector = Icons.Filled.ThumbDown,
                        contentDescription = "Не нравится (Волна)",
                        tint = if (dislikePulsed) FlowDesignTokens.HeartRed else palette.fg60,
                        modifier = Modifier.size(22.dp)
                    )
                }
            } else {
                IconButton(
                    onClick = { playbackController.toggleShuffle() }
                ) {
                    Icon(
                        imageVector = Icons.Filled.Shuffle,
                        contentDescription = "Перемешать",
                        tint = if (isShuffle) palette.accent else palette.fg40,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }

            IconButton(
                onClick = { playbackController.previous() },
                modifier = Modifier.size(56.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.SkipPrevious,
                    contentDescription = "Назад",
                    tint = palette.fg,
                    modifier = Modifier.size(38.dp)
                )
            }

            Box(
                modifier = Modifier
                    .size(74.dp)
                    .shadow(
                        elevation = 16.dp,
                        shape = CircleShape,
                        ambientColor = palette.accent.copy(alpha = 0.42f),
                        spotColor = palette.accent.copy(alpha = 0.42f)
                    )
                    .clip(CircleShape)
                    .background(palette.accent)
                    .border(0.75.dp, palette.fg.copy(alpha = 0.22f), CircleShape)
                    .clickable { playbackController.togglePlayPause() },
                contentAlignment = Alignment.Center
            ) {
                if (isLoading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(28.dp),
                        strokeWidth = 2.5.dp,
                        color = palette.onAccent
                    )
                } else {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Пауза" else "Играть",
                        tint = palette.onAccent,
                        modifier = Modifier.size(40.dp)
                    )
                }
            }

            IconButton(
                onClick = { playbackController.next() },
                modifier = Modifier.size(56.dp)
            ) {
                Icon(
                    imageVector = Icons.Filled.SkipNext,
                    contentDescription = "Далее",
                    tint = palette.fg,
                    modifier = Modifier.size(38.dp)
                )
            }

            if (isWaveMode) {
                IconButton(
                    onClick = {
                        flamePulsed = true
                        waveSessionController.sendTuningSignal(YMWaveTuningSignal.MORE_LIKE_THIS)
                    },
                    modifier = Modifier.scale(flameScale)
                ) {
                    Icon(
                        imageVector = Icons.Filled.LocalFireDepartment,
                        contentDescription = "Больше похожего (Огонёк)",
                        tint = if (flamePulsed) Color(0xFFFF9500) else Color(0xFFFF9500).copy(alpha = 0.85f),
                        modifier = Modifier.size(24.dp)
                    )
                }
            } else {
                IconButton(onClick = { playbackController.cycleRepeatMode() }) {
                    Icon(
                        imageVector = if (repeatMode == FlowRepeatMode.ONE) Icons.Filled.RepeatOne else Icons.Filled.Repeat,
                        contentDescription = repeatMode.title,
                        tint = if (repeatMode != FlowRepeatMode.OFF) palette.accent else palette.fg40,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(22.dp))

        // Anchored Bottom Utility Pill Dock (eliminates dead bottom void & gives clear labeled actions)
        val phase by offlineManager.phaseFlow(track.cleanTrackId).collectAsStateWithLifecycle()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(palette.surfaceComponent)
                .border(0.75.dp, palette.border, RoundedCornerShape(18.dp))
                .padding(horizontal = 8.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            PlayerDockAction(
                icon = if (phase.isDownloaded) Icons.Filled.DownloadDone else Icons.Filled.DownloadForOffline,
                label = if (phase.isDownloaded) "Офлайн" else "Скачать",
                active = phase.isDownloaded,
                onClick = {
                    if (phase.isDownloaded) {
                        offlineManager.deleteTrack(track.cleanTrackId)
                    } else if (!phase.isActive) {
                        offlineManager.enqueueTrack(track)
                    }
                },
                modifier = Modifier.weight(1f)
            )
            PlayerDockAction(
                icon = Icons.AutoMirrored.Filled.PlaylistAdd,
                label = "Плейлист",
                onClick = onAddTrackToPlaylist,
                modifier = Modifier.weight(1f)
            )
        }
    }

    if (showArtistPicker && clickableArtists.size > 1) {
        ModalBottomSheet(
            onDismissRequest = { showArtistPicker = false },
            containerColor = palette.surfaceHigh
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp)
            ) {
                Text(
                    text = "Исполнители",
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.fg,
                    modifier = Modifier.padding(horizontal = 20.dp, vertical = 10.dp)
                )
                HorizontalDivider(color = palette.fg.copy(alpha = 0.08f))
                clickableArtists.forEach { artist ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clickable {
                                showArtistPicker = false
                                onNavigateArtist(artist.id)
                            }
                            .padding(horizontal = 20.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        CoverImage(
                            coverUri = artist.coverUri,
                            size = YMCoverSize.SMALL,
                            shape = CircleShape,
                            modifier = Modifier.size(42.dp)
                        )
                        Spacer(modifier = Modifier.width(14.dp))
                        Text(
                            text = artist.name,
                            fontSize = 15.5.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = palette.fg40,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayerDockAction(
    icon: ImageVector,
    label: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    active: Boolean = false
) {
    val palette = FlowTheme.palette
    val tint = if (active) palette.accent else palette.fg80
    Column(
        modifier = modifier
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(4.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = tint,
            modifier = Modifier.size(20.dp)
        )
        Text(
            text = label,
            fontSize = 11.sp,
            fontWeight = FontWeight.Medium,
            color = tint,
            maxLines = 1
        )
    }
}

@Composable
private fun PlaybackSeekSection(
    progressTracker: PlaybackProgressTracker,
    fallbackDurationSec: Double,
    onSeekCommit: (Double) -> Unit
) {
    val palette = FlowTheme.palette
    val state by progressTracker.progress.collectAsStateWithLifecycle()
    val duration = if (state.durationSec > 0.0) state.durationSec else fallbackDurationSec
    var isDragging by remember { mutableStateOf(false) }
    var dragPosSec by remember { mutableFloatStateOf(0f) }

    val shownSec = if (isDragging) dragPosSec.toDouble() else state.currentTimeSec
    val maxRange = duration.toFloat().coerceAtLeast(1f)

    Column(modifier = Modifier.fillMaxWidth()) {
        Slider(
            value = shownSec.toFloat().coerceIn(0f, maxRange),
            onValueChange = { pos ->
                isDragging = true
                progressTracker.isScrubbing = true
                dragPosSec = pos
            },
            onValueChangeFinished = {
                val target = dragPosSec.toDouble()
                isDragging = false
                progressTracker.isScrubbing = false
                onSeekCommit(target)
            },
            valueRange = 0f..maxRange,
            colors = SliderDefaults.colors(
                thumbColor = palette.fg,
                activeTrackColor = palette.fg,
                inactiveTrackColor = palette.surfaceComponentHover
            )
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 4.dp),
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = formatSeconds(shownSec),
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = palette.fg60
            )
            Text(
                text = formatSeconds(duration),
                fontSize = 11.5.sp,
                fontFamily = FontFamily.Monospace,
                color = palette.fg60
            )
        }
    }
}

@Composable
private fun LyricsTab(
    track: YMTrack,
    playbackController: PlaybackController,
    catalogRepository: CatalogRepository,
    flowSyncCoordinator: FlowSyncCoordinator,
    progressTracker: PlaybackProgressTracker,
    onSeekToSeconds: (Double) -> Unit
) {
    val palette = FlowTheme.palette
    val isPlaying by playbackController.isPlaying.collectAsStateWithLifecycle()
    val isRemote by playbackController.isRemoteControlledFlow.collectAsStateWithLifecycle()
    val remoteOwner by playbackController.remoteOwnerName.collectAsStateWithLifecycle()
    val connectedPeer by flowSyncCoordinator.connectedPeer.collectAsStateWithLifecycle()
    val activeChannel by flowSyncCoordinator.activeChannel.collectAsStateWithLifecycle()
    var synced by remember(track.cleanTrackId) { mutableStateOf<YMSyncedLyrics?>(null) }
    var plainText by remember(track.cleanTrackId) { mutableStateOf<String?>(null) }
    var isLoading by remember(track.cleanTrackId) { mutableStateOf(true) }

    LaunchedEffect(track.cleanTrackId, connectedPeer?.peerId, activeChannel) {
        if (synced != null || !plainText.isNullOrBlank()) {
            isLoading = false
            return@LaunchedEffect
        }
        isLoading = true
        val lrc = runCatching { catalogRepository.fetchTrackLyricsLRC(track.cleanTrackId) }.getOrNull()
        if (lrc != null && !lrc.isEmpty) {
            synced = lrc
        } else {
            val sup = runCatching { catalogRepository.fetchTrackSupplement(track.cleanTrackId) }.getOrNull()
            plainText = sup?.lyrics?.fullLyrics ?: sup?.lyrics?.lyrics
        }
        isLoading = false
    }

    Column(modifier = Modifier.fillMaxSize()) {
        // Compact sticky track header inside Lyrics
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(palette.surfaceComponent)
                .padding(10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            CoverImage(
                coverUri = track.effectiveCoverUri,
                size = YMCoverSize.SMALL,
                offlineTrackId = track.cleanTrackId,
                cornerRadius = 8.dp,
                modifier = Modifier.size(42.dp)
            )
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = track.displayTitle,
                    fontSize = 14.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = palette.fg,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = track.artistsString,
                    fontSize = 12.sp,
                    color = palette.fg60,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (isRemote) {
                Text(
                    text = remoteOwner ?: "Mac",
                    fontSize = 10.5.sp,
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.SemiBold,
                    color = palette.accent,
                    modifier = Modifier
                        .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                        .background(palette.accent.copy(alpha = 0.14f))
                        .padding(horizontal = 9.dp, vertical = 4.dp)
                )
            }
        }

        BoxWithConstraints(modifier = Modifier.weight(1f)) {
            val containerHeightPx = constraints.maxHeight.toFloat()
            if (isLoading) {
                Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = palette.accent)
                }
            } else {
                val lrc = synced
                if (lrc != null && !lrc.isEmpty) {
                    val listState = rememberLazyListState()
                    val progress by progressTracker.progress.collectAsStateWithLifecycle()
                    val activeIdx = remember(progress.currentTimeSec, lrc) {
                        lrc.activeLineIndex(progress.currentTimeSec)
                    }
                    var manualScrollUntilMs by remember { mutableLongStateOf(0L) }

                    LaunchedEffect(listState.isScrollInProgress) {
                        if (listState.isScrollInProgress) {
                            manualScrollUntilMs = System.currentTimeMillis() + 4000L
                        }
                    }
                    LaunchedEffect(activeIdx, containerHeightPx) {
                        if (activeIdx != null && System.currentTimeMillis() >= manualScrollUntilMs) {
                            val targetOffset = -(containerHeightPx * 0.28f).roundToInt()
                            listState.animateScrollToItem(
                                index = activeIdx,
                                scrollOffset = targetOffset
                            )
                        }
                    }

                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(top = 36.dp, bottom = 72.dp),
                        verticalArrangement = Arrangement.spacedBy(16.dp)
                    ) {
                        itemsIndexed(lrc.lines, key = { _, line -> line.id }) { idx, line ->
                            val isActive = idx == activeIdx
                            val past = activeIdx != null && idx < activeIdx
                            val textColor by animateColorAsState(
                                targetValue = when {
                                    isActive -> palette.fg
                                    past -> palette.fg40
                                    else -> palette.fg80
                                },
                                animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
                                label = "lyricColor"
                            )
                            val lineScale by animateFloatAsState(
                                targetValue = if (isActive) 1.06f else 0.94f,
                                animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
                                label = "lyricScale"
                            )
                            val lineAlpha by animateFloatAsState(
                                targetValue = when {
                                    isActive -> 1f
                                    past -> 0.44f
                                    else -> 0.72f
                                },
                                animationSpec = tween(durationMillis = 320, easing = FastOutSlowInEasing),
                                label = "lyricAlpha"
                            )
                            Text(
                                text = line.text,
                                fontSize = 20.sp,
                                lineHeight = 28.sp,
                                fontWeight = if (isActive) FontWeight.ExtraBold else FontWeight.SemiBold,
                                color = textColor,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(10.dp))
                                    .clickable { onSeekToSeconds(line.time) }
                                    .padding(start = 6.dp, end = 40.dp, top = 6.dp, bottom = 6.dp)
                                    .graphicsLayer {
                                        scaleX = lineScale
                                        scaleY = lineScale
                                        alpha = lineAlpha
                                        transformOrigin = TransformOrigin(0f, 0.5f)
                                    }
                            )
                        }
                    }
                } else if (!plainText.isNullOrBlank()) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(vertical = 22.dp)
                    ) {
                        Text(
                            text = plainText.orEmpty(),
                            fontSize = 18.sp,
                            lineHeight = 29.sp,
                            fontWeight = FontWeight.Medium,
                            color = palette.fg80
                        )
                    }
                } else {
                    Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Icon(Icons.Filled.Lyrics, null, tint = palette.fg40, modifier = Modifier.size(38.dp))
                            Text("Текст песни отсутствует", color = palette.fg60, fontSize = 14.sp)
                        }
                    }
                }
            }
        }

        // Compact floating playback bar inside Lyrics with interactive timeline scrubber
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(top = 6.dp, bottom = 6.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            PlaybackSeekSection(
                progressTracker = progressTracker,
                fallbackDurationSec = track.durationSeconds,
                onSeekCommit = onSeekToSeconds
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = { playbackController.previous() }) {
                    Icon(Icons.Filled.SkipPrevious, "Назад", tint = palette.fg80, modifier = Modifier.size(28.dp))
                }
                Spacer(modifier = Modifier.width(18.dp))
                Box(
                    modifier = Modifier
                        .size(56.dp)
                        .clip(CircleShape)
                        .background(palette.fg)
                        .clickable { playbackController.togglePlayPause() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (isPlaying) "Пауза" else "Играть",
                        tint = palette.bg,
                        modifier = Modifier.size(30.dp)
                    )
                }
                Spacer(modifier = Modifier.width(18.dp))
                IconButton(onClick = { playbackController.next() }) {
                    Icon(Icons.Filled.SkipNext, "Далее", tint = palette.fg80, modifier = Modifier.size(28.dp))
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WaveTuningTab(
    playbackController: PlaybackController,
    waveSessionController: WaveSessionController,
    currentTrack: YMTrack,
    onSaveWave: () -> Unit
) {
    val palette = FlowTheme.palette
    val waveContext by playbackController.activeWaveContext.collectAsStateWithLifecycle()
    val activeVibe by playbackController.activeWaveVibe.collectAsStateWithLifecycle()
    val insight = waveSessionController.insightForTrack(currentTrack.cleanTrackId)?.formattedInsight

    Column(
        modifier = Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(palette.surfaceComponent)
                .border(0.75.dp, palette.border, RoundedCornerShape(18.dp))
                .padding(18.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(Icons.Filled.Waves, null, tint = palette.accent, modifier = Modifier.size(20.dp))
                Text(waveContext.title, fontSize = 18.sp, fontWeight = FontWeight.Bold, color = palette.fg)
            }
            Text(waveContext.subtitle, fontSize = 13.5.sp, color = palette.fg60)
            if (!insight.isNullOrBlank()) {
                Text(insight, fontSize = 12.sp, fontFamily = FontFamily.Monospace, color = palette.accent)
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            OutlinedButton(
                onClick = { waveSessionController.sendTuningSignal(YMWaveTuningSignal.MORE_LIKE_THIS) },
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.LocalFireDepartment, null, modifier = Modifier.size(16.dp), tint = Color(0xFFFF9500))
                Spacer(modifier = Modifier.width(6.dp))
                Text("Огонёк", fontSize = 12.sp, color = palette.fg)
            }
            OutlinedButton(
                onClick = { waveSessionController.sendTuningSignal(YMWaveTuningSignal.LESS_LIKE_THIS) },
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.ThumbDown, null, modifier = Modifier.size(16.dp), tint = FlowDesignTokens.HeartRed)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Меньше", fontSize = 12.sp, color = palette.fg)
            }
            OutlinedButton(
                onClick = { waveSessionController.sendTuningSignal(YMWaveTuningSignal.MORE_DIVERSITY) },
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                modifier = Modifier.weight(1f)
            ) {
                Icon(Icons.Filled.AutoAwesome, null, modifier = Modifier.size(16.dp), tint = palette.fg80)
                Spacer(modifier = Modifier.width(6.dp))
                Text("Новое", fontSize = 12.sp, color = palette.fg)
            }
        }

        Text("Характер волны", fontSize = 15.sp, fontWeight = FontWeight.Bold, color = palette.fg)

        FlowRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            YMWaveVibePreset.entries.forEach { preset ->
                FlowPillChip(
                    label = preset.title,
                    selected = preset == activeVibe,
                    onClick = { waveSessionController.applyVibe(preset) }
                )
            }
        }

        Button(
            onClick = onSaveWave,
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp),
            shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
            colors = ButtonDefaults.buttonColors(
                containerColor = palette.accent,
                contentColor = palette.onAccent
            )
        ) {
            Icon(Icons.Filled.BookmarkAdd, null, modifier = Modifier.size(18.dp))
            Spacer(modifier = Modifier.width(8.dp))
            Text("Сохранить текущую волну", fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun QueueTab(
    playbackController: PlaybackController,
    onSaveQueueAsPlaylist: (List<YMTrack>) -> Unit
) {
    val palette = FlowTheme.palette
    val queue by playbackController.queue.collectAsStateWithLifecycle()
    val currentIndex by playbackController.currentIndex.collectAsStateWithLifecycle()

    Column(modifier = Modifier.fillMaxSize()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Очередь (${queue.size})",
                fontSize = 17.sp,
                fontWeight = FontWeight.Bold,
                color = palette.fg
            )
            OutlinedButton(
                onClick = { onSaveQueueAsPlaylist(queue) },
                enabled = queue.isNotEmpty(),
                shape = RoundedCornerShape(FlowDesignTokens.PillRadius)
            ) {
                Icon(Icons.AutoMirrored.Filled.PlaylistAdd, null, modifier = Modifier.size(16.dp), tint = palette.accent)
                Spacer(modifier = Modifier.width(6.dp))
                Text("В плейлист", fontSize = 12.sp, color = palette.fg)
            }
        }

        Spacer(modifier = Modifier.height(10.dp))
        HorizontalDivider(color = palette.border)

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            itemsIndexed(queue, key = { idx, t -> "${t.id}_${idx}" }) { idx, item ->
                val isCur = idx == currentIndex
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .animateItem()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isCur) palette.surfaceComponentHover else Color.Transparent)
                        .clickable { playbackController.playTrack(idx) }
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    CoverImage(
                        coverUri = item.effectiveCoverUri,
                        size = YMCoverSize.SMALL,
                        offlineTrackId = item.cleanTrackId,
                        cornerRadius = 8.dp,
                        modifier = Modifier.size(44.dp)
                    )
                    Spacer(modifier = Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            text = item.displayTitle,
                            fontSize = 14.sp,
                            fontWeight = if (isCur) FontWeight.Bold else FontWeight.Medium,
                            color = if (isCur) palette.accent else palette.fg,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = item.artistsString,
                            fontSize = 12.sp,
                            color = palette.fg60,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                    if (!isCur) {
                        if (idx > 0) {
                            IconButton(
                                onClick = { playbackController.moveQueueItem(idx, idx - 1) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(Icons.Filled.ArrowUpward, "Выше в очереди", tint = palette.fg60, modifier = Modifier.size(18.dp))
                            }
                        }
                        if (idx < queue.lastIndex) {
                            IconButton(
                                onClick = { playbackController.moveQueueItem(idx, idx + 1) },
                                modifier = Modifier.size(36.dp)
                            ) {
                                Icon(Icons.Filled.ArrowDownward, "Ниже в очереди", tint = palette.fg60, modifier = Modifier.size(18.dp))
                            }
                        }
                        IconButton(
                            onClick = { playbackController.removeFromQueue(idx) },
                            modifier = Modifier.size(36.dp)
                        ) {
                            Icon(Icons.Filled.Close, "Убрать из очереди", tint = palette.fg60, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
    }
}

private fun formatSeconds(seconds: Double): String {
    val total = seconds.toInt().coerceAtLeast(0)
    val m = total / 60
    val s = total % 60
    return String.format(Locale.US, "%d:%02d", m, s)
}
