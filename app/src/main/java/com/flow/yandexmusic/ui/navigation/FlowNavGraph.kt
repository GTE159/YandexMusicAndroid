package com.flow.yandexmusic.ui.navigation

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.automirrored.outlined.QueueMusic
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.outlined.FavoriteBorder
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.flow.yandexmusic.audio.output.AndroidAudioDeviceManager
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.data.offline.OfflineDownloadManager
import com.flow.yandexmusic.data.offline.OfflineStorageStore
import com.flow.yandexmusic.data.repository.CatalogRepository
import com.flow.yandexmusic.data.repository.LikesRepository
import com.flow.yandexmusic.data.repository.PlaylistsRepository
import com.flow.yandexmusic.data.repository.SearchRepository
import com.flow.yandexmusic.data.repository.TrackAIMetadataStore
import com.flow.yandexmusic.data.rotor.RotorDiagnosticsStore
import com.flow.yandexmusic.data.rotor.WaveSessionController
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.sync.AndroidBluetoothHandoffManager
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.ui.catalog.AlbumScreen
import com.flow.yandexmusic.ui.catalog.ArtistScreen
import com.flow.yandexmusic.ui.catalog.ArtistTracksScreen
import com.flow.yandexmusic.ui.catalog.ChartScreen
import com.flow.yandexmusic.ui.catalog.SearchScreen
import com.flow.yandexmusic.ui.components.FlowImagePipeline
import com.flow.yandexmusic.ui.components.FlowSyncDeviceSwitcherSheet
import com.flow.yandexmusic.ui.components.PlaylistEditorDialog
import com.flow.yandexmusic.ui.components.PlaylistPickerSheet
import com.flow.yandexmusic.ui.components.SaveWaveSheet
import com.flow.yandexmusic.ui.components.SubscriptionRequiredDialog
import com.flow.yandexmusic.ui.components.TrackRowCoordinator
import com.flow.yandexmusic.ui.components.flowSafeHorizontalPadding
import com.flow.yandexmusic.ui.library.FavoritesScreen
import com.flow.yandexmusic.ui.library.PlaylistDetailScreen
import com.flow.yandexmusic.ui.library.PlaylistsScreen
import com.flow.yandexmusic.ui.offline.OfflineDownloadsScreen
import com.flow.yandexmusic.ui.player.EqualizerSheet
import com.flow.yandexmusic.ui.player.FullPlayerSheet
import com.flow.yandexmusic.ui.player.MiniPlayerBar
import com.flow.yandexmusic.ui.settings.FlowSyncSettingsScreen
import com.flow.yandexmusic.ui.settings.SettingsScreen
import com.flow.yandexmusic.ui.theme.FlowDesignTokens
import com.flow.yandexmusic.ui.theme.FlowTheme
import com.flow.yandexmusic.ui.wave.MyWaveScreen
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import javax.inject.Inject

@Serializable object WaveRoute
@Serializable object SearchRoute
@Serializable object FavoritesRoute
@Serializable object PlaylistsRoute
@Serializable object SettingsRoute
@Serializable data class PlaylistDetailRoute(val uid: String, val kind: Int)
@Serializable data class ArtistRoute(val artistId: String)
@Serializable data class ArtistTracksRoute(val artistId: String, val artistName: String)
@Serializable data class AlbumRoute(val albumId: String)
@Serializable object ChartRoute
@Serializable object OfflineDownloadsRoute
@Serializable object FlowSyncRoute

@HiltViewModel
class FlowShellViewModel @Inject constructor(
    val authService: AuthService,
    val settingsDataStore: SettingsDataStore,
    val playbackController: PlaybackController,
    val waveSessionController: WaveSessionController,
    val likesRepository: LikesRepository,
    val playlistsRepository: PlaylistsRepository,
    val searchRepository: SearchRepository,
    val catalogRepository: CatalogRepository,
    val aiMetadataStore: TrackAIMetadataStore,
    val offlineManager: OfflineDownloadManager,
    val offlineStorageStore: OfflineStorageStore,
    val audioDeviceManager: AndroidAudioDeviceManager,
    val diagnosticsStore: RotorDiagnosticsStore,
    val networkClient: YMNetworkClient,
    val imagePipeline: FlowImagePipeline,
    val flowSyncCoordinator: FlowSyncCoordinator,
    val bluetoothHandoffManager: AndroidBluetoothHandoffManager
) : ViewModel()

private val FlowWavePulseIcon: ImageVector by lazy {
    ImageVector.Builder(
        name = "FlowWavePulse",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f
    ).apply {
        path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = 1.9f,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round
        ) {
            moveTo(2.5f, 12f)
            lineTo(6.5f, 12f)
            lineTo(9.2f, 6.2f)
            lineTo(13.2f, 17.8f)
            lineTo(16.4f, 10.2f)
            lineTo(18.2f, 12f)
            lineTo(21.5f, 12f)
        }
    }.build()
}

@Composable
fun FlowMainShell(
    viewModel: FlowShellViewModel = hiltViewModel()
) {
    val palette = FlowTheme.palette
    val navController = rememberNavController()
    val scope = rememberCoroutineScope()

    var showFullPlayer by remember { mutableStateOf(false) }
    var showEqualizerSheet by remember { mutableStateOf(false) }
    var showSaveWaveSheet by remember { mutableStateOf(false) }
    var showDeviceSwitcherSheet by remember { mutableStateOf(false) }
    var pendingPlaylistPickerTracks by remember { mutableStateOf<List<YMTrack>?>(null) }

    val coordinator = remember(viewModel, navController, scope) {
        TrackRowCoordinator(
            playbackController = viewModel.playbackController,
            waveSessionController = viewModel.waveSessionController,
            likesRepository = viewModel.likesRepository,
            aiMetadataStore = viewModel.aiMetadataStore,
            offlineManager = viewModel.offlineManager,
            scope = scope,
            onRequestPlaylistPicker = { tracks ->
                pendingPlaylistPickerTracks = tracks
                if (viewModel.playlistsRepository.playlists.value.isEmpty()) {
                    scope.launch { viewModel.playlistsRepository.fetchUserPlaylists(forceRefresh = false) }
                }
            },
            onNavigateArtist = { artistId -> navController.navigate(ArtistRoute(artistId)) },
            onNavigateAlbum = { albumId -> navController.navigate(AlbumRoute(albumId)) }
        )
    }

    val switchTopTab: (Any) -> Unit = remember(navController) {
        { route ->
            navController.navigate(route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(palette.bg)
    ) {
        Scaffold(
            modifier = Modifier.fillMaxSize(),
            containerColor = palette.bg,
            contentWindowInsets = WindowInsets(0),
            bottomBar = {
                FlowBottomBar(
                    viewModel = viewModel,
                    navController = navController,
                    coordinator = coordinator,
                    onExpandPlayer = { showFullPlayer = true },
                    onOpenDeviceSwitcher = { showDeviceSwitcherSheet = true },
                    onSwitchTopTab = switchTopTab
                )
            }
        ) { innerPadding ->
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(bottom = innerPadding.calculateBottomPadding())
            ) {
                NavHost(
                    navController = navController,
                    startDestination = WaveRoute
                ) {
                    composable<WaveRoute> {
                        val waveCurrentTrack by viewModel.playbackController.currentTrack.collectAsStateWithLifecycle()
                        val waveLikedIds by viewModel.likesRepository.likedTrackIds.collectAsStateWithLifecycle()
                        val isWaveTrackLiked = waveCurrentTrack?.let {
                            waveLikedIds.contains(it.cleanTrackId) || waveLikedIds.contains(it.id)
                        } ?: false
                        MyWaveScreen(
                            playbackController = viewModel.playbackController,
                            waveSessionController = viewModel.waveSessionController,
                            flowSyncCoordinator = viewModel.flowSyncCoordinator,
                            isCurrentLiked = isWaveTrackLiked,
                            onToggleLike = { waveCurrentTrack?.let(coordinator::toggleLike) },
                            onOpenSaveWaveSheet = { showSaveWaveSheet = true },
                            onOpenChart = { navController.navigate(ChartRoute) },
                            onOpenSettings = { switchTopTab(SettingsRoute) },
                            onOpenDeviceSwitcher = { showDeviceSwitcherSheet = true }
                        )
                    }
                    composable<SearchRoute> {
                        SearchScreen(
                            searchRepository = viewModel.searchRepository,
                            coordinator = coordinator,
                            onOpenChart = { navController.navigate(ChartRoute) }
                        )
                    }
                    composable<FavoritesRoute> {
                        FavoritesScreen(coordinator = coordinator)
                    }
                    composable<PlaylistsRoute> {
                        PlaylistsScreen(
                            playlistsRepository = viewModel.playlistsRepository,
                            offlineManager = viewModel.offlineManager,
                            onOpenPlaylist = { uid, kind ->
                                navController.navigate(PlaylistDetailRoute(uid, kind))
                            },
                            onOpenOfflineDownloads = {
                                navController.navigate(OfflineDownloadsRoute)
                            }
                        )
                    }
                    composable<SettingsRoute> {
                        SettingsScreen(
                            authService = viewModel.authService,
                            settingsDataStore = viewModel.settingsDataStore,
                            audioDeviceManager = viewModel.audioDeviceManager,
                            diagnosticsStore = viewModel.diagnosticsStore,
                            networkClient = viewModel.networkClient,
                            imagePipeline = viewModel.imagePipeline,
                            likesRepository = viewModel.likesRepository,
                            flowSyncCoordinator = viewModel.flowSyncCoordinator,
                            onOpenEqualizer = { showEqualizerSheet = true },
                            onOpenOfflineDownloads = { navController.navigate(OfflineDownloadsRoute) },
                            onOpenFlowSyncSettings = { navController.navigate(FlowSyncRoute) }
                        )
                    }
                    composable<FlowSyncRoute> {
                        FlowSyncSettingsScreen(
                            flowSyncCoordinator = viewModel.flowSyncCoordinator,
                            bluetoothHandoffManager = viewModel.bluetoothHandoffManager,
                            settingsDataStore = viewModel.settingsDataStore,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable<PlaylistDetailRoute> { entry ->
                        val route = entry.toRoute<PlaylistDetailRoute>()
                        PlaylistDetailScreen(
                            uid = route.uid,
                            kind = route.kind,
                            playlistsRepository = viewModel.playlistsRepository,
                            coordinator = coordinator,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable<ArtistRoute> { entry ->
                        val route = entry.toRoute<ArtistRoute>()
                        ArtistScreen(
                            artistId = route.artistId,
                            catalogRepository = viewModel.catalogRepository,
                            coordinator = coordinator,
                            onOpenAllTracks = { id, name ->
                                navController.navigate(ArtistTracksRoute(id, name))
                            },
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable<ArtistTracksRoute> { entry ->
                        val route = entry.toRoute<ArtistTracksRoute>()
                        ArtistTracksScreen(
                            artistId = route.artistId,
                            artistName = route.artistName,
                            catalogRepository = viewModel.catalogRepository,
                            coordinator = coordinator,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable<AlbumRoute> { entry ->
                        val route = entry.toRoute<AlbumRoute>()
                        AlbumScreen(
                            albumId = route.albumId,
                            catalogRepository = viewModel.catalogRepository,
                            coordinator = coordinator,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable<ChartRoute> {
                        ChartScreen(
                            catalogRepository = viewModel.catalogRepository,
                            coordinator = coordinator,
                            onBack = { navController.popBackStack() }
                        )
                    }
                    composable<OfflineDownloadsRoute> {
                        OfflineDownloadsScreen(
                            offlineManager = viewModel.offlineManager,
                            offlineStorageStore = viewModel.offlineStorageStore,
                            settingsDataStore = viewModel.settingsDataStore,
                            coordinator = coordinator,
                            onBack = { navController.popBackStack() }
                        )
                    }
                }
            }
        }

        FlowFullPlayerOverlay(
            viewModel = viewModel,
            coordinator = coordinator,
            showFullPlayer = showFullPlayer,
            onDismiss = { showFullPlayer = false },
            onOpenEqualizer = { showEqualizerSheet = true },
            onSaveWave = { showSaveWaveSheet = true },
            onAddTrackToPlaylist = { t -> pendingPlaylistPickerTracks = listOf(t) },
            onSaveQueueAsPlaylist = { q -> pendingPlaylistPickerTracks = q },
            onNavigateArtist = { id -> navController.navigate(ArtistRoute(id)) },
            onNavigateAlbum = { id -> navController.navigate(AlbumRoute(id)) },
            onOpenDeviceSwitcher = { showDeviceSwitcherSheet = true }
        )
    }

    FlowShellSheetsAndDialogs(
        viewModel = viewModel,
        showDeviceSwitcherSheet = showDeviceSwitcherSheet,
        onDismissDeviceSwitcher = { showDeviceSwitcherSheet = false },
        onOpenFlowSyncSettings = {
            showFullPlayer = false
            navController.navigate(FlowSyncRoute)
        },
        showEqualizerSheet = showEqualizerSheet,
        onDismissEqualizer = { showEqualizerSheet = false },
        showSaveWaveSheet = showSaveWaveSheet,
        onDismissSaveWave = { showSaveWaveSheet = false },
        pendingPlaylistPickerTracks = pendingPlaylistPickerTracks,
        onDismissPlaylistPicker = { pendingPlaylistPickerTracks = null }
    )
}

@Composable
private fun FlowBottomBar(
    viewModel: FlowShellViewModel,
    navController: androidx.navigation.NavHostController,
    coordinator: TrackRowCoordinator,
    onExpandPlayer: () -> Unit,
    onOpenDeviceSwitcher: () -> Unit,
    onSwitchTopTab: (Any) -> Unit
) {
    val palette = FlowTheme.palette
    val backStackEntry by navController.currentBackStackEntryAsState()
    val currentDest = backStackEntry?.destination
    val currentTrack by viewModel.playbackController.currentTrack.collectAsStateWithLifecycle()
    val likedIds by viewModel.likesRepository.likedTrackIds.collectAsStateWithLifecycle()
    val isCurrentLiked = currentTrack?.let { likedIds.contains(it.cleanTrackId) } ?: false

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .background(
                Brush.verticalGradient(
                    colors = listOf(
                        Color.Transparent,
                        palette.bg.copy(alpha = 0.85f),
                        palette.bg.copy(alpha = 0.96f)
                    )
                )
            )
            .navigationBarsPadding()
            .flowSafeHorizontalPadding()
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        AnimatedVisibility(
            visible = currentTrack != null,
            enter = fadeIn() + slideInVertically { it / 2 },
            exit = fadeOut() + slideOutVertically { it / 2 }
        ) {
            MiniPlayerBar(
                playbackController = viewModel.playbackController,
                flowSyncCoordinator = viewModel.flowSyncCoordinator,
                isCurrentLiked = isCurrentLiked,
                onExpand = onExpandPlayer,
                onToggleLike = { currentTrack?.let(coordinator::toggleLike) },
                onOpenDeviceSwitcher = onOpenDeviceSwitcher
            )
        }

        // Sleek Floating Capsule Navigation Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .height(62.dp)
                .shadow(
                    elevation = 14.dp,
                    shape = RoundedCornerShape(32.dp),
                    ambientColor = palette.shadowColor,
                    spotColor = palette.shadowColor
                )
                .clip(RoundedCornerShape(32.dp))
                .background(palette.sidebarBg.copy(alpha = 0.95f))
                .border(0.75.dp, palette.borderHover.copy(alpha = 0.6f), RoundedCornerShape(32.dp))
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically
        ) {
            CapsuleNavItem(
                contentDescription = "Волна",
                selected = currentDest?.hasRoute(WaveRoute::class) == true,
                selectedIcon = FlowWavePulseIcon,
                unselectedIcon = FlowWavePulseIcon,
                onClick = { onSwitchTopTab(WaveRoute) },
                modifier = Modifier.weight(1f)
            )
            CapsuleNavItem(
                contentDescription = "Поиск",
                selected = currentDest?.hasRoute(SearchRoute::class) == true,
                selectedIcon = Icons.Filled.Search,
                unselectedIcon = Icons.Outlined.Search,
                onClick = { onSwitchTopTab(SearchRoute) },
                modifier = Modifier.weight(1f)
            )
            CapsuleNavItem(
                contentDescription = "Любимое",
                selected = currentDest?.hasRoute(FavoritesRoute::class) == true,
                selectedIcon = Icons.Filled.Favorite,
                unselectedIcon = Icons.Outlined.FavoriteBorder,
                onClick = { onSwitchTopTab(FavoritesRoute) },
                modifier = Modifier.weight(1f)
            )
            CapsuleNavItem(
                contentDescription = "Медиа",
                selected = currentDest?.hasRoute(PlaylistsRoute::class) == true,
                selectedIcon = Icons.AutoMirrored.Filled.QueueMusic,
                unselectedIcon = Icons.AutoMirrored.Outlined.QueueMusic,
                onClick = { onSwitchTopTab(PlaylistsRoute) },
                modifier = Modifier.weight(1f)
            )
            CapsuleNavItem(
                contentDescription = "Настройки",
                selected = currentDest?.hasRoute(SettingsRoute::class) == true,
                selectedIcon = Icons.Filled.Tune,
                unselectedIcon = Icons.Outlined.Tune,
                onClick = { onSwitchTopTab(SettingsRoute) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

@Composable
private fun FlowFullPlayerOverlay(
    viewModel: FlowShellViewModel,
    coordinator: TrackRowCoordinator,
    showFullPlayer: Boolean,
    onDismiss: () -> Unit,
    onOpenEqualizer: () -> Unit,
    onSaveWave: () -> Unit,
    onAddTrackToPlaylist: (YMTrack) -> Unit,
    onSaveQueueAsPlaylist: (List<YMTrack>) -> Unit,
    onNavigateArtist: (String) -> Unit,
    onNavigateAlbum: (String) -> Unit,
    onOpenDeviceSwitcher: () -> Unit
) {
    val currentTrack by viewModel.playbackController.currentTrack.collectAsStateWithLifecycle()
    val likedIds by viewModel.likesRepository.likedTrackIds.collectAsStateWithLifecycle()
    val isCurrentLiked = currentTrack?.let { likedIds.contains(it.cleanTrackId) } ?: false
    val activeFullPlayerVisible = showFullPlayer && currentTrack != null

    BackHandler(enabled = activeFullPlayerVisible) {
        onDismiss()
    }
    AnimatedVisibility(
        visible = activeFullPlayerVisible,
        enter = slideInVertically(animationSpec = tween(320)) { it } + fadeIn(tween(220)),
        exit = slideOutVertically(animationSpec = tween(260)) { it } + fadeOut(tween(180))
    ) {
        FullPlayerSheet(
            playbackController = viewModel.playbackController,
            waveSessionController = viewModel.waveSessionController,
            flowSyncCoordinator = viewModel.flowSyncCoordinator,
            catalogRepository = viewModel.catalogRepository,
            offlineManager = viewModel.offlineManager,
            aiMetadataStore = viewModel.aiMetadataStore,
            isCurrentLiked = isCurrentLiked,
            onDismiss = onDismiss,
            onToggleLike = { currentTrack?.let(coordinator::toggleLike) },
            onOpenEqualizer = onOpenEqualizer,
            onSaveWave = onSaveWave,
            onAddTrackToPlaylist = onAddTrackToPlaylist,
            onSaveQueueAsPlaylist = onSaveQueueAsPlaylist,
            onNavigateArtist = onNavigateArtist,
            onNavigateAlbum = onNavigateAlbum,
            onOpenDeviceSwitcher = onOpenDeviceSwitcher
        )
    }
}

@Composable
private fun FlowShellSheetsAndDialogs(
    viewModel: FlowShellViewModel,
    showDeviceSwitcherSheet: Boolean,
    onDismissDeviceSwitcher: () -> Unit,
    onOpenFlowSyncSettings: () -> Unit,
    showEqualizerSheet: Boolean,
    onDismissEqualizer: () -> Unit,
    showSaveWaveSheet: Boolean,
    onDismissSaveWave: () -> Unit,
    pendingPlaylistPickerTracks: List<YMTrack>?,
    onDismissPlaylistPicker: () -> Unit
) {
    val scope = rememberCoroutineScope()
    val playlists by viewModel.playlistsRepository.playlists.collectAsStateWithLifecycle()
    val pendingQuickCreateTracks by viewModel.playlistsRepository.tracksPendingQuickCreate.collectAsStateWithLifecycle()
    val showSubscriptionDialog by viewModel.playbackController.showSubscriptionRequiredDialog.collectAsStateWithLifecycle()

    if (showDeviceSwitcherSheet) {
        FlowSyncDeviceSwitcherSheet(
            flowSyncCoordinator = viewModel.flowSyncCoordinator,
            playbackController = viewModel.playbackController,
            audioDeviceManager = viewModel.audioDeviceManager,
            settingsDataStore = viewModel.settingsDataStore,
            onOpenFlowSyncSettings = onOpenFlowSyncSettings,
            onDismiss = onDismissDeviceSwitcher
        )
    }

    if (showEqualizerSheet) {
        val settings by viewModel.settingsDataStore.settingsFlow.collectAsStateWithLifecycle(initialValue = FlowUserSettings())
        val bpStatus by viewModel.audioDeviceManager.bitPerfectStatus.collectAsStateWithLifecycle()
        EqualizerSheet(
            enabled = settings.eqEnabled,
            presetId = settings.eqPresetId,
            preampDb = settings.eqPreampDb,
            bandsDb = settings.eqBandsDb,
            isBypassedForBitPerfect = bpStatus.isBitPerfectActive && settings.usbBitPerfectEnabled,
            onDismiss = onDismissEqualizer,
            onUpdate = viewModel.playbackController::updateEqualizer,
            onSelectPreset = viewModel.playbackController::applyEqualizerPreset,
            onReset = viewModel.playbackController::resetEqualizer,
            onBandChange = viewModel.playbackController::updateEqualizerBand
        )
    }

    if (showSaveWaveSheet) {
        val activeCtx by viewModel.playbackController.activeWaveContext.collectAsStateWithLifecycle()
        val activeVibe by viewModel.playbackController.activeWaveVibe.collectAsStateWithLifecycle()
        val anchors = remember(showSaveWaveSheet) {
            viewModel.waveSessionController.currentSuggestedAnchors()
        }
        SaveWaveSheet(
            suggestedName = activeCtx.title,
            suggestedAnchors = anchors,
            vibeTitle = activeVibe.title,
            onDismiss = onDismissSaveWave,
            onSave = { name, icon, chosenAnchors ->
                viewModel.waveSessionController.saveCurrentWaveAsPreset(
                    name = name,
                    icon = icon,
                    anchorsOverride = chosenAnchors
                )
            }
        )
    }

    pendingPlaylistPickerTracks?.let { tracks ->
        PlaylistPickerSheet(
            playlists = playlists,
            pendingTracks = tracks,
            onDismiss = onDismissPlaylistPicker,
            onSelectPlaylist = { targetPlaylist ->
                onDismissPlaylistPicker()
                scope.launch {
                    viewModel.playlistsRepository.addTracks(targetPlaylist, tracks)
                }
            },
            onRequestQuickCreate = {
                onDismissPlaylistPicker()
                viewModel.playlistsRepository.beginQuickCreate(tracks)
            }
        )
    }

    pendingQuickCreateTracks?.let { tracks ->
        PlaylistEditorDialog(
            pendingTracksCount = tracks.size,
            onDismiss = { viewModel.playlistsRepository.dismissQuickCreate() },
            onConfirm = { title, desc, visibility ->
                scope.launch {
                    viewModel.playlistsRepository.createPlaylist(
                        title = title,
                        description = desc,
                        visibility = visibility,
                        initialTracks = tracks
                    )
                }
            }
        )
    }

    if (showSubscriptionDialog) {
        SubscriptionRequiredDialog(
            onDismiss = { viewModel.playbackController.dismissSubscriptionDialog() }
        )
    }
}

@Composable
private fun CapsuleNavItem(
    contentDescription: String,
    selected: Boolean,
    selectedIcon: ImageVector,
    unselectedIcon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = FlowTheme.palette
    val iconTint = if (selected) palette.fg else palette.fg40
    Box(
        modifier = modifier
            .height(48.dp)
            .clip(RoundedCornerShape(FlowDesignTokens.PillRadius))
            .background(if (selected) palette.surfaceComponentHover else Color.Transparent)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Icon(
            imageVector = if (selected) selectedIcon else unselectedIcon,
            contentDescription = contentDescription,
            tint = iconTint,
            modifier = Modifier.size(22.dp)
        )
        if (selected) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 4.dp)
                    .size(4.dp)
                    .shadow(4.dp, CircleShape, ambientColor = palette.accent, spotColor = palette.accent)
                    .clip(CircleShape)
                    .background(palette.accent)
            )
        }
    }
}
