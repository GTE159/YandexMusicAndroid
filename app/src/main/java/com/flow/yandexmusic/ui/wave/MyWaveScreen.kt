package com.flow.yandexmusic.ui.wave

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material.icons.filled.LocalFireDepartment
import androidx.compose.material.icons.filled.ThumbDown
import com.flow.yandexmusic.domain.model.YMWaveTuningSignal
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.BookmarkAdd
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Leaderboard
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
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
import androidx.compose.ui.draw.scale
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.data.rotor.WaveSessionController
import com.flow.yandexmusic.domain.model.SavedWavePreset
import com.flow.yandexmusic.domain.model.YMCoverSize
import com.flow.yandexmusic.domain.model.YMPersonalWaveStation
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.ui.components.CoverImage
import com.flow.yandexmusic.ui.components.FlowAmbientGlow
import com.flow.yandexmusic.ui.components.FlowSectionTitle
import com.flow.yandexmusic.ui.components.FlowSyncOutputBadgePill
import com.flow.yandexmusic.ui.components.FlowSyncStatusBanner
import com.flow.yandexmusic.ui.components.FlowTonalIconButton
import com.flow.yandexmusic.ui.components.flowSafeTopPadding
import com.flow.yandexmusic.ui.components.rememberCoverAccentColor
import com.flow.yandexmusic.ui.components.toImageVector
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import kotlinx.coroutines.launch

private val QuickVibePresets = listOf(
    YMWaveVibePreset.DEFAULT_WAVE,
    YMWaveVibePreset.FOCUS,
    YMWaveVibePreset.ENERGETIC,
    YMWaveVibePreset.CALM,
    YMWaveVibePreset.JOYFUL,
    YMWaveVibePreset.SAD,
    YMWaveVibePreset.WORKOUT
)

private val CharacterPresets = listOf(
    YMWaveVibePreset.DEFAULT_WAVE,
    YMWaveVibePreset.UNFAMILIAR,
    YMWaveVibePreset.FAMILIAR,
    YMWaveVibePreset.POPULAR,
    YMWaveVibePreset.RUSSIAN,
    YMWaveVibePreset.FOREIGN
)

private enum class WaveTuningSection(val title: String) {
    MOOD("Настроение"),
    CHARACTER("Характер"),
    GENRES("Жанры и станции")
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MyWaveScreen(
    playbackController: PlaybackController,
    waveSessionController: WaveSessionController,
    flowSyncCoordinator: FlowSyncCoordinator,
    isCurrentLiked: Boolean = false,
    onToggleLike: () -> Unit = {},
    onOpenSaveWaveSheet: () -> Unit,
    onOpenChart: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenDeviceSwitcher: () -> Unit
) {
    val palette = FlowTheme.palette
    val scope = rememberCoroutineScope()

    val isWaveMode by playbackController.isWaveMode.collectAsStateWithLifecycle()
    val isPlaying by playbackController.isPlaying.collectAsStateWithLifecycle()
    val activeWaveContext by playbackController.activeWaveContext.collectAsStateWithLifecycle()
    val activeVibe by playbackController.activeWaveVibe.collectAsStateWithLifecycle()
    val currentTrack by playbackController.currentTrack.collectAsStateWithLifecycle()

    val dashboardStations by waveSessionController.dashboardStations.collectAsStateWithLifecycle()
    val allStations by waveSessionController.allStations.collectAsStateWithLifecycle()
    val isFetchingTracks by waveSessionController.isFetchingTracks.collectAsStateWithLifecycle()
    val waveError by waveSessionController.waveError.collectAsStateWithLifecycle()
    val savedPresets by waveSessionController.savedPresets.collectAsStateWithLifecycle()
    val activeSavedPreset by waveSessionController.activeSavedWavePreset.collectAsStateWithLifecycle()
    val driftSuggestion by waveSessionController.driftSuggestion.collectAsStateWithLifecycle()

    var showTuningSheet by remember { mutableStateOf(false) }

    val dynamicHaloColor by rememberCoverAccentColor(
        coverUri = if (isWaveMode) currentTrack?.effectiveCoverUri else null,
        offlineTrackId = if (isWaveMode) currentTrack?.cleanTrackId else null,
        fallback = palette.accent
    )

    val secondaryHaloColor = remember(palette.isLight, palette.accent, dynamicHaloColor) {
        if (palette.isLight) {
            palette.accent.copy(alpha = 0.65f)
        } else {
            Color(0xFF7B94B8)
        }
    }

    LaunchedEffect(Unit) {
        if (dashboardStations.isEmpty()) {
            waveSessionController.loadDashboard()
        }
    }

    BoxWithConstraints(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        val stageMinHeight = (maxHeight * 0.72f).coerceAtLeast(440.dp)

        // Edge-to-edge seamless atmospheric glow dissolving into palette.bg
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(480.dp)
        ) {
            FlowAmbientGlow(
                primaryColor = dynamicHaloColor,
                secondaryColor = secondaryHaloColor,
                isActive = isWaveMode && isPlaying,
                modifier = Modifier.fillMaxSize()
            )
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(
                        Brush.verticalGradient(
                            colorStops = arrayOf(
                                0.0f to Color.Transparent,
                                0.55f to palette.bg.copy(alpha = 0.35f),
                                1.0f to palette.bg
                            )
                        )
                    )
            )
        }

        LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = PaddingValues(bottom = 36.dp),
            verticalArrangement = Arrangement.spacedBy(26.dp)
        ) {
            // 1. Minimalist Top Bar + Monolithic Hero Stage
            item(key = "wave_hero", contentType = "hero") {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = stageMinHeight)
                        .flowSafeTopPadding(),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 22.dp, vertical = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Text(
                            text = "flow~",
                            fontSize = 26.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = (-0.7).sp,
                            color = palette.fg
                        )

                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FlowSyncOutputBadgePill(
                                flowSyncCoordinator = flowSyncCoordinator,
                                playbackController = playbackController,
                                onClick = onOpenDeviceSwitcher,
                                compact = true,
                                showBorder = false
                            )
                            FlowTonalIconButton(
                                icon = Icons.Outlined.Settings,
                                contentDescription = "Настройки",
                                onClick = onOpenSettings,
                                size = 38.dp
                            )
                        }
                    }

                    FlowSyncStatusBanner(
                        flowSyncCoordinator = flowSyncCoordinator,
                        modifier = Modifier.padding(horizontal = 22.dp, vertical = 4.dp)
                    )

                    // Monolithic Hero Anchor
                    Column(
                        modifier = Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(horizontal = 24.dp, vertical = 24.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        MonolithicWaveTrigger(
                            accentColor = palette.accent,
                            haloColor = dynamicHaloColor,
                            isPlaying = isWaveMode && isPlaying,
                            isLoading = isFetchingTracks && !isPlaying,
                            onClick = {
                                if (isWaveMode) {
                                    playbackController.togglePlayPause()
                                } else {
                                    waveSessionController.startWave()
                                }
                            }
                        )

                        Spacer(modifier = Modifier.height(28.dp))

                        Text(
                            text = if (isWaveMode) activeWaveContext.title else "Моя волна",
                            fontSize = 32.sp,
                            fontWeight = FontWeight.ExtraBold,
                            letterSpacing = (-0.8).sp,
                            color = palette.fg,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        Spacer(modifier = Modifier.height(8.dp))

                        val subtitleText = if (isWaveMode && currentTrack != null) {
                            "${activeVibe.title} · ${currentTrack!!.artistsString} — ${currentTrack!!.displayTitle}"
                        } else {
                            "${activeVibe.title} · Персональный поток"
                        }
                        Text(
                            text = subtitleText,
                            fontSize = 14.5.sp,
                            color = palette.fg60,
                            textAlign = TextAlign.Center,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )

                        if (isWaveMode && currentTrack != null) {
                            Spacer(modifier = Modifier.height(18.dp))
                            Row(
                                modifier = Modifier
                                    .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                    .background(palette.surfaceComponent)
                                    .padding(horizontal = 12.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                CoverImage(
                                    coverUri = currentTrack!!.effectiveCoverUri,
                                    size = YMCoverSize.SMALL,
                                    offlineTrackId = currentTrack!!.cleanTrackId,
                                    shape = CircleShape,
                                    showBorder = false,
                                    enableCrossfade = false,
                                    modifier = Modifier.size(26.dp)
                                )
                                Row(
                                    modifier = Modifier
                                        .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
                                        .clickable(onClick = onOpenSaveWaveSheet)
                                        .padding(horizontal = 4.dp, vertical = 2.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                                ) {
                                    Icon(
                                        imageVector = Icons.Filled.BookmarkAdd,
                                        contentDescription = "Сохранить волну",
                                        tint = palette.accent,
                                        modifier = Modifier.size(17.dp)
                                    )
                                    Text(
                                        text = "Сохранить",
                                        fontSize = 13.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.fg
                                    )
                                }
                                FlowTonalIconButton(
                                    icon = Icons.Filled.ThumbDown,
                                    contentDescription = "Не нравится",
                                    onClick = { waveSessionController.sendTuningSignal(YMWaveTuningSignal.LESS_LIKE_THIS) },
                                    size = 30.dp,
                                    tint = palette.fg80,
                                    containerColor = palette.surfaceComponentHover
                                )
                                FlowTonalIconButton(
                                    icon = if (isCurrentLiked) Icons.Filled.Favorite else Icons.Filled.FavoriteBorder,
                                    contentDescription = "Нравится",
                                    onClick = onToggleLike,
                                    size = 30.dp,
                                    tint = if (isCurrentLiked) FlowDesignTokens.HeartRed else palette.fg80,
                                    containerColor = if (isCurrentLiked) FlowDesignTokens.HeartRed.copy(alpha = 0.16f) else palette.surfaceComponentHover
                                )
                                FlowTonalIconButton(
                                    icon = Icons.Filled.LocalFireDepartment,
                                    contentDescription = "Больше похожего (Огонёк)",
                                    onClick = { waveSessionController.sendTuningSignal(YMWaveTuningSignal.MORE_LIKE_THIS) },
                                    size = 30.dp,
                                    tint = Color(0xFFFF9500),
                                    containerColor = Color(0xFFFF9500).copy(alpha = 0.16f)
                                )
                                FlowTonalIconButton(
                                    icon = Icons.Filled.SkipNext,
                                    contentDescription = "Следующий трек",
                                    onClick = { playbackController.next() },
                                    size = 30.dp,
                                    tint = palette.fg80,
                                    containerColor = palette.surfaceComponentHover
                                )
                            }
                        }
                    }
                }
            }

            // 2. Quick Vibe Strip + Tune Wave Trigger
            item(key = "wave_vibe_controls", contentType = "vibes") {
                Column(
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 22.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(QuickVibePresets, key = { it.rawValue }) { preset ->
                            MonolithicVibePill(
                                label = preset.title,
                                selected = activeVibe == preset,
                                onClick = {
                                    if (isWaveMode) {
                                        waveSessionController.applyVibe(preset)
                                    } else {
                                        waveSessionController.startWave(YMWaveContext.MyWaveDefault, preset)
                                    }
                                }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 22.dp)
                            .height(54.dp)
                            .clip(RoundedCornerShape(24.dp))
                            .background(palette.surfaceHigh)
                            .clickable {
                                if (allStations.isEmpty()) {
                                    waveSessionController.loadAllStations()
                                }
                                showTuningSheet = true
                            }
                            .padding(horizontal = 20.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Tune,
                                contentDescription = null,
                                tint = palette.accent,
                                modifier = Modifier.size(20.dp)
                            )
                            Text(
                                text = "Настроить волну",
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = palette.fg
                            )
                        }
                        Icon(
                            imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                            contentDescription = null,
                            tint = palette.fg60,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
            }

            // 3. Taste Drift Banner (borderless monolithic card)
            if (driftSuggestion != null) {
                item(key = "wave_drift", contentType = "banner") {
                    AnimatedVisibility(visible = driftSuggestion != null) {
                        driftSuggestion?.let { suggestion ->
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 22.dp)
                                    .clip(RoundedCornerShape(24.dp))
                                    .background(palette.surfaceHigh)
                                    .padding(18.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(40.dp)
                                        .clip(CircleShape)
                                        .background(palette.accent.copy(alpha = 0.16f)),
                                    contentAlignment = Alignment.Center
                                ) {
                                    Icon(
                                        Icons.Filled.AutoAwesome,
                                        contentDescription = null,
                                        tint = palette.accent,
                                        modifier = Modifier.size(20.dp)
                                    )
                                }
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(2.dp)
                                ) {
                                    Text(
                                        text = suggestion.title,
                                        fontSize = 14.5.sp,
                                        fontWeight = FontWeight.SemiBold,
                                        color = palette.fg
                                    )
                                    Text(
                                        text = suggestion.subtitle,
                                        fontSize = 12.5.sp,
                                        color = palette.fg60
                                    )
                                }
                                Button(
                                    onClick = onOpenSaveWaveSheet,
                                    shape = RoundedCornerShape(FlowDesignTokens.PillRadius),
                                    contentPadding = PaddingValues(horizontal = 14.dp, vertical = 8.dp),
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = palette.accent,
                                        contentColor = palette.onAccent
                                    )
                                ) {
                                    Text("Сохранить", fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                                IconButton(
                                    onClick = { waveSessionController.dismissDriftBanner() },
                                    modifier = Modifier.size(28.dp)
                                ) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = "Закрыть",
                                        tint = palette.fg60,
                                        modifier = Modifier.size(18.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            if (!waveError.isNullOrBlank()) {
                item(key = "wave_error", contentType = "error") {
                    Text(
                        text = waveError.orEmpty(),
                        fontSize = 13.sp,
                        color = FlowDesignTokens.HeartRed,
                        modifier = Modifier.padding(horizontal = 24.dp)
                    )
                }
            }

            // 4. Saved Waves (monolithic borderless cards)
            if (savedPresets.isNotEmpty()) {
                item(key = "wave_saved", contentType = "saved_waves") {
                    Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        FlowSectionTitle(
                            title = "Сохранённые волны",
                            modifier = Modifier.padding(horizontal = 22.dp)
                        )
                        LazyRow(
                            contentPadding = PaddingValues(horizontal = 22.dp),
                            horizontalArrangement = Arrangement.spacedBy(14.dp)
                        ) {
                            items(savedPresets, key = { it.id }) { preset ->
                                SavedWaveCard(
                                    preset = preset,
                                    isActive = isWaveMode && activeSavedPreset?.id == preset.id,
                                    onPlay = { waveSessionController.startSavedWave(preset) },
                                    onDelete = {
                                        scope.launch { waveSessionController.deleteSavedPreset(preset.id) }
                                    }
                                )
                            }
                        }
                    }
                }
            }

            // 5. Spacious Borderless Chart Card
            item(key = "wave_chart_card", contentType = "chart") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 22.dp)
                        .clip(RoundedCornerShape(24.dp))
                        .background(palette.surface)
                        .clickable(onClick = onOpenChart)
                        .padding(20.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(52.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(palette.surfaceComponent),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Leaderboard,
                            contentDescription = null,
                            tint = palette.accent,
                            modifier = Modifier.size(26.dp)
                        )
                    }
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp)
                    ) {
                        Text(
                            text = "Чарт Топ-100",
                            fontSize = 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = palette.fg
                        )
                        Text(
                            text = "Самые популярные треки прямо сейчас",
                            fontSize = 13.sp,
                            color = palette.fg60
                        )
                    }
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = null,
                        tint = palette.fg40,
                        modifier = Modifier.size(22.dp)
                    )
                }
            }
        }
    }

    if (showTuningSheet) {
        val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
        ModalBottomSheet(
            onDismissRequest = { showTuningSheet = false },
            sheetState = sheetState,
            containerColor = palette.surface,
            contentColor = palette.fg
        ) {
            WaveTuningSheetContent(
                activeVibe = activeVibe,
                activeWaveContext = activeWaveContext,
                stations = allStations.ifEmpty { dashboardStations },
                onSelectVibe = { preset ->
                    showTuningSheet = false
                    if (isWaveMode) {
                        waveSessionController.applyVibe(preset)
                    } else {
                        waveSessionController.startWave(YMWaveContext.MyWaveDefault, preset)
                    }
                },
                onSelectStation = { station ->
                    showTuningSheet = false
                    waveSessionController.startWave(context = station.toWaveContext())
                }
            )
        }
    }
}

@Composable
private fun MonolithicWaveTrigger(
    accentColor: Color,
    haloColor: Color,
    isPlaying: Boolean,
    isLoading: Boolean,
    onClick: () -> Unit
) {
    val palette = FlowTheme.palette
    val lifecycleOwner = LocalLifecycleOwner.current
    val lifecycleState by lifecycleOwner.lifecycle.currentStateAsState()
    val shouldAnimate = lifecycleState.isAtLeast(Lifecycle.State.RESUMED)

    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()

    val breathScale: Float
    if (shouldAnimate && isPlaying) {
        val transition = rememberInfiniteTransition(label = "waveTriggerBreath")
        val animated by transition.animateFloat(
            initialValue = 1.0f,
            targetValue = 1.045f,
            animationSpec = infiniteRepeatable(
                animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse
            ),
            label = "breathScale"
        )
        breathScale = animated
    } else {
        breathScale = 1.0f
    }

    val pressScale by animateFloatAsState(
        targetValue = when {
            isPressed -> 0.93f
            isPlaying -> breathScale
            else -> 1.0f
        },
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioMediumBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "triggerScale"
    )

    val containerColor by animateColorAsState(
        targetValue = if (isPlaying) accentColor else palette.surfaceHigh,
        animationSpec = tween(260),
        label = "triggerBg"
    )
    val iconColor by animateColorAsState(
        targetValue = if (isPlaying) palette.onAccent else palette.fg,
        animationSpec = tween(260),
        label = "triggerIcon"
    )

    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(144.dp)
    ) {
        // Soft ambient aura behind the monolithic sphere
        Box(
            modifier = Modifier
                .size(136.dp)
                .scale(if (isPlaying) breathScale * 1.08f else 1.0f)
                .clip(CircleShape)
                .background(
                    Brush.radialGradient(
                        colors = listOf(
                            (if (isPlaying) accentColor else haloColor).copy(
                                alpha = if (isPlaying) 0.34f else 0.18f
                            ),
                            Color.Transparent
                        )
                    )
                )
        )

        Box(
            modifier = Modifier
                .size(98.dp)
                .scale(pressScale)
                .shadow(
                    elevation = if (isPlaying) 24.dp else 14.dp,
                    shape = CircleShape,
                    ambientColor = if (isPlaying) accentColor.copy(alpha = 0.50f) else palette.shadowColor,
                    spotColor = if (isPlaying) accentColor.copy(alpha = 0.50f) else palette.shadowColor
                )
                .clip(CircleShape)
                .background(containerColor)
                .clickable(
                    interactionSource = interactionSource,
                    indication = null,
                    onClick = onClick
                ),
            contentAlignment = Alignment.Center
        ) {
            if (isLoading) {
                CircularProgressIndicator(
                    modifier = Modifier.size(32.dp),
                    strokeWidth = 2.6.dp,
                    color = if (isPlaying) palette.onAccent else accentColor
                )
            } else {
                Icon(
                    imageVector = if (isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                    contentDescription = if (isPlaying) "Пауза" else "Играть волну",
                    tint = iconColor,
                    modifier = Modifier.size(46.dp)
                )
            }
        }
    }
}

@Composable
private fun MonolithicVibePill(
    label: String,
    selected: Boolean,
    onClick: () -> Unit
) {
    val palette = FlowTheme.palette
    val containerColor by animateColorAsState(
        targetValue = if (selected) palette.accent else palette.surfaceComponent,
        animationSpec = tween(220),
        label = "vibePillBg"
    )
    val contentColor by animateColorAsState(
        targetValue = if (selected) palette.onAccent else palette.fg80,
        animationSpec = tween(220),
        label = "vibePillFg"
    )

    Box(
        modifier = Modifier
            .height(46.dp)
            .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
            .background(containerColor)
            .clickable(onClick = onClick)
            .padding(horizontal = 18.dp, vertical = 12.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = label,
            fontSize = 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            color = contentColor,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun SavedWaveCard(
    preset: SavedWavePreset,
    isActive: Boolean,
    onPlay: () -> Unit,
    onDelete: () -> Unit
) {
    val palette = FlowTheme.palette
    Column(
        modifier = Modifier
            .width(204.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(if (isActive) palette.surfaceHigh else palette.surface)
            .clickable(onClick = onPlay)
            .padding(18.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(if (isActive) palette.accent.copy(alpha = 0.18f) else palette.surfaceComponent),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = preset.icon.toImageVector(),
                    contentDescription = null,
                    tint = if (isActive) palette.accent else palette.fg80,
                    modifier = Modifier.size(20.dp)
                )
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(28.dp)) {
                Icon(
                    Icons.Filled.DeleteOutline,
                    contentDescription = "Удалить",
                    tint = palette.fg40,
                    modifier = Modifier.size(18.dp)
                )
            }
        }
        Text(
            text = preset.name,
            fontSize = 15.5.sp,
            fontWeight = FontWeight.SemiBold,
            color = palette.fg,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = preset.styleSummary,
            fontSize = 12.5.sp,
            color = palette.fg60,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WaveTuningSheetContent(
    activeVibe: YMWaveVibePreset,
    activeWaveContext: YMWaveContext,
    stations: List<YMPersonalWaveStation>,
    onSelectVibe: (YMWaveVibePreset) -> Unit,
    onSelectStation: (YMPersonalWaveStation) -> Unit
) {
    val palette = FlowTheme.palette
    var selectedSection by remember { mutableStateOf(WaveTuningSection.MOOD) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        Text(
            text = "Настройка волны",
            fontSize = 22.sp,
            fontWeight = FontWeight.Bold,
            color = palette.fg
        )

        LazyRow(
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(WaveTuningSection.entries, key = { it.name }) { section ->
                MonolithicVibePill(
                    label = section.title,
                    selected = section == selectedSection,
                    onClick = { selectedSection = section }
                )
            }
        }

        when (selectedSection) {
            WaveTuningSection.MOOD -> {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    QuickVibePresets.forEach { preset ->
                        MonolithicVibePill(
                            label = preset.title,
                            selected = activeVibe == preset,
                            onClick = { onSelectVibe(preset) }
                        )
                    }
                }
            }

            WaveTuningSection.CHARACTER -> {
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    CharacterPresets.forEach { preset ->
                        MonolithicVibePill(
                            label = preset.title,
                            selected = activeVibe == preset,
                            onClick = { onSelectVibe(preset) }
                        )
                    }
                }
            }

            WaveTuningSection.GENRES -> {
                LazyVerticalGrid(
                    columns = GridCells.Fixed(2),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.height(380.dp)
                ) {
                    items(stations, key = { it.id }) { station ->
                        val isSelected = station.title == activeWaveContext.title
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(20.dp))
                                .background(if (isSelected) palette.surfaceHigh else palette.surfaceComponent)
                                .clickable { onSelectStation(station) }
                                .padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Text(
                                text = station.title,
                                fontSize = 14.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (isSelected) palette.accent else palette.fg,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            Text(
                                text = station.categoryLabel,
                                fontSize = 12.sp,
                                color = palette.fg60,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    }
                }
            }
        }
    }
}
