package com.flow.yandexmusic.sync

import android.content.Context
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import com.flow.yandexmusic.audio.output.AndroidAudioDeviceManager
import com.flow.yandexmusic.audio.output.AudioDeviceKind
import com.flow.yandexmusic.audio.service.RemoteSyncPlayer
import com.flow.yandexmusic.audio.service.RemoteSyncPlayerDelegate
import com.flow.yandexmusic.audio.state.FlowRepeatMode
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.audio.state.PlaybackRemoteDelegate
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.local.FlowUserSettings
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.data.repository.LikesRepository
import com.flow.yandexmusic.data.rotor.SavedWavePresetStore
import com.flow.yandexmusic.data.rotor.WaveSessionController
import com.flow.yandexmusic.domain.model.YMWaveTuningSignal
import com.flow.yandexmusic.domain.model.YMWaveVibePreset
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.roundToLong

@Immutable
data class ConnectedFlowSyncPeer(
    val peerId: String,
    val peerName: String,
    val capabilities: FlowSyncCapabilities? = null
)

@Immutable
sealed interface FlowSyncHandoffState {
    data object Idle : FlowSyncHandoffState
    data class WakingMac(val peerName: String) : FlowSyncHandoffState
    data class PreparingOutgoing(val targetOwnerId: String) : FlowSyncHandoffState
    data class PreparingIncoming(val targetOwnerId: String, val fromPeerId: String) : FlowSyncHandoffState
    data class AwaitingCommit(val targetOwnerId: String, val previousOwnerId: String) : FlowSyncHandoffState
    data class Failed(val reason: HandoffAbortReason, val message: String) : FlowSyncHandoffState

    val isInProgress: Boolean
        get() = this is WakingMac ||
            this is PreparingOutgoing ||
            this is PreparingIncoming ||
            this is AwaitingCommit
}

data class FlowSyncCoordinatorConfig(
    val heartbeatIntervalMs: Long = 2_000L,
    val interpolationIntervalMs: Long = 200L,
    val seekThrottleMs: Long = 150L,
    val seekLockDurationMs: Long = 700L,
    val volumeThrottleMs: Long = 100L,
    val handoffTimeoutMs: Int = 18_000,
    val wolWaitTimeoutMs: Long = 8_000L,
    val handoffCooldownMs: Long = 2_500L,
    val shortDisconnectGraceMs: Long = 15_000L
) {
    companion object {
        val SPEC_DEFAULT = FlowSyncCoordinatorConfig()
    }
}

/**
 * Central Android coordinator for FlowSync v1:
 * - Single Active Owner state (`activeOwnerId`, `isRemoteControlled`)
 * - 2-phase transactional handoff (`Android <-> Mac`) with WoL, 150ms fade, BT A2DP handoff, and rollback
 * - Clock-skew-safe monotonic interpolation (`SystemClock.elapsedRealtime()` + `rttMs / 2`)
 * - Seek throttling (150ms + 700ms `seekLockUntil`) and volume throttling (100ms)
 * - Last Active Play Wins conflict resolution on reconnect
 * - Optional incoming call Mac pause + "Return music to Mac" prompt
 */
@Singleton
class FlowSyncCoordinator internal constructor(
    private val context: Context?,
    private val transport: FlowSyncTransport,
    private val keyStore: FlowSyncKeyStore,
    private val discoveryManager: MdnsDiscoveryManager,
    private val wakeOnLanSender: WakeOnLanSender,
    private val bluetoothHandoffManager: AndroidBluetoothHandoffManager,
    private val callStateMonitor: CallStateMonitor,
    private val settingsDataStore: SettingsDataStore,
    private val authService: AuthService,
    private val playbackController: PlaybackController,
    private val waveSessionController: WaveSessionController,
    private val likesRepository: LikesRepository,
    private val savedWavePresetStore: SavedWavePresetStore,
    private val audioDeviceManager: AndroidAudioDeviceManager,
    private val elapsedRealtimeMsProvider: () -> Long,
    private val epochMsProvider: () -> Long,
    private val config: FlowSyncCoordinatorConfig
) : SessionLifecycleListener, PlaybackRemoteDelegate, RemoteSyncPlayerDelegate {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        transport: FlowSyncTransport,
        keyStore: FlowSyncKeyStore,
        discoveryManager: MdnsDiscoveryManager,
        wakeOnLanSender: WakeOnLanSender,
        bluetoothHandoffManager: AndroidBluetoothHandoffManager,
        callStateMonitor: CallStateMonitor,
        settingsDataStore: SettingsDataStore,
        authService: AuthService,
        playbackController: PlaybackController,
        waveSessionController: WaveSessionController,
        likesRepository: LikesRepository,
        savedWavePresetStore: SavedWavePresetStore,
        audioDeviceManager: AndroidAudioDeviceManager
    ) : this(
        context = context,
        transport = transport,
        keyStore = keyStore,
        discoveryManager = discoveryManager,
        wakeOnLanSender = wakeOnLanSender,
        bluetoothHandoffManager = bluetoothHandoffManager,
        callStateMonitor = callStateMonitor,
        settingsDataStore = settingsDataStore,
        authService = authService,
        playbackController = playbackController,
        waveSessionController = waveSessionController,
        likesRepository = likesRepository,
        savedWavePresetStore = savedWavePresetStore,
        audioDeviceManager = audioDeviceManager,
        elapsedRealtimeMsProvider = { SystemClock.elapsedRealtime() },
        epochMsProvider = { System.currentTimeMillis() },
        config = FlowSyncCoordinatorConfig.SPEC_DEFAULT
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    val localDeviceId: String = keyStore.localDeviceId()

    private val _activeOwnerId = MutableStateFlow(localDeviceId)
    val activeOwnerId: StateFlow<String> = _activeOwnerId.asStateFlow()

    val transportState: StateFlow<FlowSyncTransportState> = transport.state
    val discoveredPeers: StateFlow<List<DiscoveredFlowSyncPeer>> = discoveryManager.discoveredPeers
    val isDiscovering: StateFlow<Boolean> = discoveryManager.isDiscovering
    val discoveryError: StateFlow<String?> = discoveryManager.discoveryError
    val pairedPeers: StateFlow<List<PairedPeerRecord>> = keyStore.pairedPeers
    val a2dpStatus: StateFlow<A2dpControlStatus> = bluetoothHandoffManager.a2dpStatus

    private val _connectedPeer = MutableStateFlow<ConnectedFlowSyncPeer?>(null)
    val connectedPeer: StateFlow<ConnectedFlowSyncPeer?> = _connectedPeer.asStateFlow()

    private val _handoffState = MutableStateFlow<FlowSyncHandoffState>(FlowSyncHandoffState.Idle)
    val handoffState: StateFlow<FlowSyncHandoffState> = _handoffState.asStateFlow()

    private val _rttMs = MutableStateFlow(0.0)
    val rttMs: StateFlow<Double> = _rttMs.asStateFlow()

    private val _lastErrorMessage = MutableStateFlow<String?>(null)
    val lastErrorMessage: StateFlow<String?> = _lastErrorMessage.asStateFlow()

    private val _nonFatalBannerMessage = MutableStateFlow<String?>(null)
    val nonFatalBannerMessage: StateFlow<String?> = _nonFatalBannerMessage.asStateFlow()

    private val _showReturnMusicToMacPrompt = MutableStateFlow(false)
    val showReturnMusicToMacPrompt: StateFlow<Boolean> = _showReturnMusicToMacPrompt.asStateFlow()

    private val _sharedAudioPool = MutableStateFlow<List<SharedAudioDeviceDTO>>(emptyList())
    val sharedAudioPool: StateFlow<List<SharedAudioDeviceDTO>> = _sharedAudioPool.asStateFlow()

    private val _selectedHeadphoneMac = MutableStateFlow<String?>(null)
    val selectedHeadphoneMac: StateFlow<String?> = _selectedHeadphoneMac.asStateFlow()

    private val _selectedHeadphoneName = MutableStateFlow<String?>(null)
    val selectedHeadphoneName: StateFlow<String?> = _selectedHeadphoneName.asStateFlow()

    val isLocalOwner: Boolean
        get() = _activeOwnerId.value.isEmpty() || _activeOwnerId.value == localDeviceId

    val isRemoteControlled: Boolean
        get() = !isLocalOwner

    private val revisionGuard = FlowSyncRevisionGuard()
    private var stateRevision: Long = 0L
    private var lastPublishedQueueVersion: Long = -1L
    private var lastPublishedQueueWindowRange: IntRange? = null
    private var lastPublishedQueueTotalCount: Int = -1
    private var latestSettings: FlowUserSettings = FlowUserSettings()
    private var lastRemoteSnapshot: PlaybackStateSnapshot? = null
    private var lastConnectedEndpoint: FlowSyncEndpoint? = null
    private var remoteAudioDevices: List<SharedAudioDeviceDTO> = emptyList()

    // Clock-skew-safe remote interpolation anchor
    private var remoteAnchorPositionMs: Long = 0L
    private var remoteAnchorElapsedMs: Long = 0L
    private var remoteAnchorRate: Double = 0.0
    private var remoteAnchorDurationMs: Long = 0L
    private var seekLockUntilElapsedMs: Long = 0L
    private var lastSeekSentElapsedMs: Long = 0L
    private var lastVolumeSentElapsedMs: Long = 0L
    private var pendingThrottledSeekCommand: CommandPayload? = null
    private var seekThrottleFlushJob: Job? = null
    private var pendingThrottledVolumeCommand: CommandPayload? = null
    private var volumeThrottleFlushJob: Job? = null
    private var pendingMacAudioOutputAfterHandoff: CommandPayload? = null
    private var disconnectGraceJob: Job? = null
    private var pausedMacForCall: Boolean = false

    private data class PendingOutgoingHandoff(
        val targetPeerId: String,
        val headphoneMac: String?,
        val headphoneName: String?,
        val headphoneMode: HeadphoneMode,
        val transferHeadphones: Boolean,
        val isPullToLocal: Boolean,
        val prePauseSnapshot: PlaybackStateSnapshot? = null,
        val bluetoothAlreadyReleased: Boolean = false
    )

    private data class PendingIncomingHandoff(
        val fromPeerId: String,
        val previousOwnerId: String,
        val prepare: HandoffPreparePayload
    )

    private var pendingOutgoingHandoff: PendingOutgoingHandoff? = null
    private var pendingIncomingHandoff: PendingIncomingHandoff? = null

    private val pendingAckWaiters = ConcurrentHashMap<String, CompletableDeferred<AckPayload>>()
    private var lastBtHandoffCompletedAtMs: Long = 0L
    private var handoffWakeLock: PowerManager.WakeLock? = null

    private fun acquireHandoffWakeLock() {
        val pm = context?.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return
        runCatching {
            val wl = handoffWakeLock ?: pm.newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK,
                "FlowSync:HandoffWakeLock"
            ).apply {
                setReferenceCounted(false)
                handoffWakeLock = this
            }
            if (!wl.isHeld) {
                wl.acquire(25_000L)
            }
        }
    }

    private fun releaseHandoffWakeLock() {
        runCatching {
            handoffWakeLock?.let { wl ->
                if (wl.isHeld) wl.release()
            }
        }
    }

    private suspend fun awaitBtHandoffCooldownIfNeeded() {
        val last = lastBtHandoffCompletedAtMs
        if (last <= 0L) return
        val elapsed = elapsedRealtimeMsProvider() - last
        val remaining = config.handoffCooldownMs - elapsed
        if (remaining > 0L) {
            delay(remaining)
        }
    }

    private var eventJob: Job? = null
    private var heartbeatJob: Job? = null
    private var interpolationJob: Job? = null
    private var handoffTimeoutJob: Job? = null
    private var sessionModeObserver: ((Boolean, RemoteSyncPlayer?) -> Unit)? = null
    private var activeRemoteSyncPlayer: RemoteSyncPlayer? = null

    init {
        playbackController.remoteCommandDelegate = this
        savedWavePresetStore.onPresetsMutated = { uid ->
            if (_connectedPeer.value != null) {
                scope.launch { sendSavedWavesSnapshot(uid) }
            }
        }
        audioDeviceManager.onAudioDevicesChanged = {
            scope.launch {
                rebuildSharedAudioPool()
                if (_connectedPeer.value != null) {
                    sendAudioPoolSnapshot()
                }
            }
        }
        startTransportEventCollection()
        observeSettings()
        observeDiscoveredPeers()
        startHeartbeatLoop()
        scope.launch { rebuildSharedAudioPool() }
    }

    private fun observeDiscoveredPeers() {
        scope.launch {
            discoveryManager.discoveredPeers.collect { peers ->
                if (!latestSettings.flowSyncEnabled) return@collect
                val compatible = peers.filter { it.matchesAccount }
                if (compatible.isEmpty()) return@collect

                val pairedPeer = compatible.firstOrNull { peer ->
                    keyStore.getPeer(peer.deviceId) != null
                } ?: return@collect

                val endpoint = pairedPeer.toEndpoint()
                val prev = lastConnectedEndpoint
                val changed = prev == null || prev.host != endpoint.host || prev.port != endpoint.port
                if (changed) {
                    lastConnectedEndpoint = endpoint
                    settingsDataStore.savePreferredMacEndpoint(
                        deviceId = endpoint.deviceId,
                        name = endpoint.displayName,
                        host = endpoint.host,
                        port = endpoint.port,
                        macAddress = endpoint.macAddress ?: prev?.macAddress
                    )
                }

                val client = transport as? FlowSyncClient
                val st = transport.state.value
                if (_connectedPeer.value == null &&
                    (st is FlowSyncTransportState.Stopped || st is FlowSyncTransportState.Failed)
                ) {
                    runCatching { transport.connect(endpoint) }
                } else {
                    client?.updateEndpointAndReconnectIfNeeded(endpoint)
                }
            }
        }
    }

    fun attachPlaybackServiceObserver(
        remotePlayer: RemoteSyncPlayer?,
        onModeChanged: (Boolean, RemoteSyncPlayer?) -> Unit
    ) {
        activeRemoteSyncPlayer = remotePlayer
        sessionModeObserver = onModeChanged
        onModeChanged(isRemoteControlled, remotePlayer)
        lastRemoteSnapshot?.let { snap ->
            if (isRemoteControlled) {
                remotePlayer?.updateFromSnapshot(snap, currentInterpolatedPositionMs())
            }
        }
    }

    fun detachPlaybackServiceObserver() {
        sessionModeObserver = null
        activeRemoteSyncPlayer = null
    }

    // MARK: - Discovery & Connection Controls

    fun startDiscovery() {
        val uid = authService.currentUserId()
        discoveryManager.startDiscovery(ownerUid = uid)
    }

    fun stopDiscovery() {
        discoveryManager.stopDiscovery()
    }

    fun pairWithPeer(peer: DiscoveredFlowSyncPeer, pin: String) {
        if (peer.accountMismatch) {
            _lastErrorMessage.value = "Аккаунт Яндекс Музыки на Mac не совпадает с текущим"
            return
        }
        val cleanPin = pin.trim()
        if (cleanPin.length != 6 || cleanPin.any { !it.isDigit() }) {
            _lastErrorMessage.value = "Введите 6-значный PIN с экрана Mac"
            return
        }
        _lastErrorMessage.value = null
        val endpoint = peer.toEndpoint()
        lastConnectedEndpoint = endpoint
        scope.launch {
            settingsDataStore.savePreferredMacEndpoint(
                deviceId = endpoint.deviceId,
                name = endpoint.displayName,
                host = endpoint.host,
                port = endpoint.port,
                macAddress = endpoint.macAddress
            )
            transport.pair(endpoint, cleanPin)
        }
    }

    fun connectToPeer(peer: DiscoveredFlowSyncPeer) {
        if (peer.accountMismatch) {
            _lastErrorMessage.value = "Аккаунт Яндекс Музыки на Mac не совпадает с текущим"
            return
        }
        if (keyStore.getPeer(peer.deviceId) == null) {
            _lastErrorMessage.value = "Сначала выполните сопряжение по 6-значному PIN"
            return
        }
        _lastErrorMessage.value = null
        val endpoint = peer.toEndpoint()
        lastConnectedEndpoint = endpoint
        scope.launch {
            settingsDataStore.savePreferredMacEndpoint(
                deviceId = endpoint.deviceId,
                name = endpoint.displayName,
                host = endpoint.host,
                port = endpoint.port,
                macAddress = endpoint.macAddress
            )
            transport.connect(endpoint)
        }
    }

    fun disconnectPeer() {
        scope.launch {
            transport.disconnect("USER_DISCONNECT")
            handleDisconnectedCleanup(restoreLocalIfRemote = true)
        }
    }

    fun unpairPeer(deviceId: String) {
        keyStore.removePeer(deviceId)
        if (_connectedPeer.value?.peerId == deviceId) {
            disconnectPeer()
        }
        if (latestSettings.flowSyncPreferredMacDeviceId == deviceId) {
            scope.launch {
                settingsDataStore.savePreferredMacEndpoint(null, null, null, 0, null)
            }
        }
    }

    fun wakeMac(macAddress: String? = null, host: String? = null, port: Int = 0) {
        val targetMac = macAddress
            ?: _connectedPeer.value?.let { keyStore.getPeer(it.peerId)?.peerMacAddress }
            ?: keyStore.getPairedPeers().firstOrNull()?.peerMacAddress
            ?: latestSettings.flowSyncPreferredMacAddress
        if (targetMac.isNullOrBlank()) {
            _lastErrorMessage.value = "MAC-адрес Mac не сохранён для Wake-on-LAN"
            return
        }
        _lastErrorMessage.value = null
        scope.launch {
            val res = wakeOnLanSender.sendMagicPacketBurst(targetMac, repeatCount = 3, intervalMs = 300L)
            if (res.isFailure) {
                _lastErrorMessage.value = "Ошибка отправки Wake-on-LAN: ${res.exceptionOrNull()?.message}"
            } else {
                _nonFatalBannerMessage.value = "Отправлен сигнал пробуждения Wake-on-LAN"
                startDiscovery()
            }
        }
    }

    fun dismissBanner() {
        _nonFatalBannerMessage.value = null
        _showReturnMusicToMacPrompt.value = false
    }

    fun clearError() {
        _lastErrorMessage.value = null
        if (_handoffState.value is FlowSyncHandoffState.Failed) {
            _handoffState.value = FlowSyncHandoffState.Idle
        }
    }

    fun isBluetoothEnabled(): Boolean = bluetoothHandoffManager.isBluetoothEnabled()

    fun onBluetoothPermissionsUpdated() {
        bluetoothHandoffManager.refreshPermissionStatus()
        scope.launch {
            rebuildSharedAudioPool()
            if (_connectedPeer.value != null) {
                sendAudioPoolSnapshot()
            }
        }
    }

    // MARK: - User-Initiated Hand-off (Android <-> Mac)

    /**
     * Transfers playback from Android -> Mac (`Scenario A`), waking Mac via WoL if sleeping,
     * preloading on Mac, fading out Android (150ms), releasing A2DP best-effort, and committing.
     */
    fun initiateHandoffToMac(overrideHeadphoneMode: HeadphoneMode? = null) {
        if (isRemoteControlled) return
        if (_handoffState.value.isInProgress) return

        _lastErrorMessage.value = null
        _nonFatalBannerMessage.value = null

        scope.launch {
            var peer = _connectedPeer.value
            if (peer == null) {
                peer = wakeAndAwaitMacConnection()
                if (peer == null) {
                    pendingMacAudioOutputAfterHandoff = null
                    _handoffState.value = FlowSyncHandoffState.Failed(
                        HandoffAbortReason.PEER_DISCONNECTED,
                        "Mac не отвечает"
                    )
                    _lastErrorMessage.value = "Mac не отвечает"
                    _nonFatalBannerMessage.value = "Mac не отвечает"
                    return@launch
                }
            }

            val mode = overrideHeadphoneMode ?: latestSettings.flowSyncHeadphoneMode
            if (transferHeadphonesForMode(mode)) {
                awaitBtHandoffCooldownIfNeeded()
            }
            acquireHandoffWakeLock()
            val btSnap = if (mode == HeadphoneMode.SINGLE_POINT_AUTO) {
                bluetoothHandoffManager.getConnectedHeadphones()
            } else {
                ConnectedHeadphonesSnapshot(null, null, false)
            }
            val firstPoolBt = _sharedAudioPool.value.firstOrNull { it.transport == AudioTransportKindDTO.BLUETOOTH }
            val effectiveMac = btSnap.macAddress ?: _selectedHeadphoneMac.value ?: firstPoolBt?.bluetoothMac
            val effectiveName = btSnap.name ?: _selectedHeadphoneName.value ?: firstPoolBt?.name
            val transferHeadphones = mode == HeadphoneMode.SINGLE_POINT_AUTO ||
                (mode == HeadphoneMode.MULTIPOINT && (btSnap.isA2dpConnected || !effectiveMac.isNullOrBlank()))

            val snapshot = buildCurrentLocalSnapshot(includeQueueWindow = true)
            pendingOutgoingHandoff = PendingOutgoingHandoff(
                targetPeerId = peer.peerId,
                headphoneMac = effectiveMac,
                headphoneName = effectiveName,
                headphoneMode = mode,
                transferHeadphones = transferHeadphones,
                isPullToLocal = false,
                prePauseSnapshot = snapshot
            )
            _handoffState.value = FlowSyncHandoffState.PreparingOutgoing(peer.peerId)

            val prepare = HandoffPreparePayload(
                targetOwnerId = peer.peerId,
                snapshot = snapshot,
                transferHeadphones = transferHeadphones,
                headphoneMode = mode,
                headphoneMac = effectiveMac,
                headphoneName = effectiveName,
                timeoutMs = config.handoffTimeoutMs
            )

            scheduleHandoffTimeout(
                timeoutMs = config.handoffTimeoutMs,
                restoreOwnerId = localDeviceId
            )

            runCatching {
                sendEnvelope(FlowSyncPayload.HandoffPrepare(prepare))
            }.onFailure { err ->
                handoffTimeoutJob?.cancel()
                pendingOutgoingHandoff = null
                releaseHandoffWakeLock()
                val msg = err.message ?: "Не удалось отправить handoff_prepare"
                _handoffState.value = FlowSyncHandoffState.Failed(HandoffAbortReason.PEER_DISCONNECTED, msg)
                _lastErrorMessage.value = msg
            }
        }
    }

    /**
     * Pulls playback from Mac -> Android (`Scenario B`).
     */
    fun initiateHandoffToLocal() {
        if (isLocalOwner) return
        if (_handoffState.value.isInProgress) return
        val peer = _connectedPeer.value ?: run {
            _lastErrorMessage.value = "Mac не подключён"
            return
        }

        _lastErrorMessage.value = null
        _nonFatalBannerMessage.value = null
        _showReturnMusicToMacPrompt.value = false

        val mode = latestSettings.flowSyncHeadphoneMode
        val remoteBtName = lastRemoteSnapshot?.audioOutputInfo
            ?.takeIf { it.transport == AudioTransportKindDTO.BLUETOOTH }
            ?.deviceName
            ?: _selectedHeadphoneName.value
        val resolvedPrefMac = _selectedHeadphoneMac.value
        val transferHeadphones = mode != HeadphoneMode.SPEAKERS_ONLY &&
            (!remoteBtName.isNullOrBlank() || !resolvedPrefMac.isNullOrBlank() || mode == HeadphoneMode.SINGLE_POINT_AUTO)

        pendingOutgoingHandoff = PendingOutgoingHandoff(
            targetPeerId = localDeviceId,
            headphoneMac = resolvedPrefMac,
            headphoneName = remoteBtName,
            headphoneMode = mode,
            transferHeadphones = transferHeadphones,
            isPullToLocal = true
        )
        _handoffState.value = FlowSyncHandoffState.PreparingIncoming(
            targetOwnerId = localDeviceId,
            fromPeerId = peer.peerId
        )

        val prepare = HandoffPreparePayload(
            targetOwnerId = localDeviceId,
            snapshot = null,
            transferHeadphones = transferHeadphones,
            headphoneMode = mode,
            headphoneMac = resolvedPrefMac,
            headphoneName = remoteBtName,
            timeoutMs = config.handoffTimeoutMs
        )

        scheduleHandoffTimeout(
            timeoutMs = config.handoffTimeoutMs,
            restoreOwnerId = peer.peerId
        )

        scope.launch {
            if (transferHeadphones && mode == HeadphoneMode.SINGLE_POINT_AUTO) {
                awaitBtHandoffCooldownIfNeeded()
            }
            acquireHandoffWakeLock()
            runCatching {
                sendEnvelope(FlowSyncPayload.HandoffPrepare(prepare))
            }.onFailure { err ->
                handoffTimeoutJob?.cancel()
                pendingOutgoingHandoff = null
                releaseHandoffWakeLock()
                val msg = err.message ?: "Не удалось запросить перенос с Mac"
                _handoffState.value = FlowSyncHandoffState.Failed(HandoffAbortReason.PEER_DISCONNECTED, msg)
                _lastErrorMessage.value = msg
            }
        }
    }

    private fun transferHeadphonesForMode(mode: HeadphoneMode): Boolean =
        mode == HeadphoneMode.SINGLE_POINT_AUTO

    fun returnMusicToMacAfterCall() {
        _showReturnMusicToMacPrompt.value = false
        _nonFatalBannerMessage.value = null
        if (isRemoteControlled) {
            onRemoteCommand(CommandPayload.play())
        } else {
            initiateHandoffToMac()
        }
    }

    private suspend fun wakeAndAwaitMacConnection(): ConnectedFlowSyncPeer? {
        val paired = keyStore.getPairedPeers().firstOrNull() ?: return null
        val savedMac = paired.peerMacAddress ?: latestSettings.flowSyncPreferredMacAddress
        val knownEndpoint = lastConnectedEndpoint ?: run {
            val host = latestSettings.flowSyncPreferredMacHost
            val port = latestSettings.flowSyncPreferredMacPort
            if (!host.isNullOrBlank() && port > 0) {
                FlowSyncEndpoint(
                    deviceId = paired.peerDeviceId,
                    displayName = paired.peerName,
                    host = host,
                    port = port,
                    uidHash = FlowSyncCrypto.computeUidHash(authService.currentUserId()),
                    macAddress = savedMac
                )
            } else {
                null
            }
        }

        _handoffState.value = FlowSyncHandoffState.WakingMac(paired.peerName)
        startDiscovery()

        if (!savedMac.isNullOrBlank()) {
            wakeOnLanSender.sendMagicPacketBurst(savedMac, repeatCount = 3, intervalMs = 300L)
        }
        if (knownEndpoint != null) {
            runCatching { transport.connect(knownEndpoint) }
        }

        return withTimeoutOrNull(config.wolWaitTimeoutMs) {
            while (_connectedPeer.value == null) {
                val discovered = discoveryManager.compatiblePeers()
                    .firstOrNull { it.deviceId == paired.peerDeviceId || keyStore.getPeer(it.deviceId) != null }
                if (discovered != null) {
                    val endpoint = discovered.toEndpoint()
                    val st = transportState.value
                    if (st is FlowSyncTransportState.Stopped || st is FlowSyncTransportState.Failed) {
                        runCatching { transport.connect(endpoint) }
                    } else {
                        (transport as? FlowSyncClient)?.updateEndpointAndReconnectIfNeeded(endpoint)
                    }
                }
                delay(200L)
            }
            _connectedPeer.value
        }
    }

    // MARK: - PlaybackRemoteDelegate & RemoteSyncPlayerDelegate

    override fun onRemoteCommand(command: CommandPayload) {
        if (!isRemoteControlled || _connectedPeer.value == null) return
        val now = elapsedRealtimeMsProvider()
        if (command.action == FlowSyncCommandAction.SET_VOLUME ||
            command.action == FlowSyncCommandAction.ADJUST_VOLUME
        ) {
            val elapsed = now - lastVolumeSentElapsedMs
            if (elapsed < config.volumeThrottleMs) {
                val existing = pendingThrottledVolumeCommand
                pendingThrottledVolumeCommand = if (
                    command.action == FlowSyncCommandAction.ADJUST_VOLUME &&
                    existing?.action == FlowSyncCommandAction.ADJUST_VOLUME
                ) {
                    CommandPayload.adjustVolume((existing.delta ?: 0f) + (command.delta ?: 0f))
                } else {
                    command
                }
                if (volumeThrottleFlushJob?.isActive != true) {
                    val waitMs = (config.volumeThrottleMs - elapsed).coerceAtLeast(10L)
                    volumeThrottleFlushJob = scope.launch {
                        delay(waitMs)
                        volumeThrottleFlushJob = null
                        val flushed = pendingThrottledVolumeCommand ?: return@launch
                        pendingThrottledVolumeCommand = null
                        onRemoteCommand(flushed)
                    }
                }
                return
            }
            pendingThrottledVolumeCommand = null
            volumeThrottleFlushJob?.cancel()
            volumeThrottleFlushJob = null
            lastVolumeSentElapsedMs = now
        }
        scope.launch {
            runCatching { sendEnvelope(FlowSyncPayload.Command(command)) }
        }
    }

    override fun onRemoteSeek(positionMs: Long) {
        if (!isRemoteControlled || _connectedPeer.value == null) return
        val now = elapsedRealtimeMsProvider()
        val safePos = positionMs.coerceAtLeast(0L)
        seekLockUntilElapsedMs = now + config.seekLockDurationMs
        remoteAnchorPositionMs = safePos
        remoteAnchorElapsedMs = now
        playbackController.progressTracker.update(
            currentTimeSec = safePos / 1000.0,
            durationSec = remoteAnchorDurationMs / 1000.0
        )
        activeRemoteSyncPlayer?.updateInterpolatedPosition(safePos)

        val elapsed = now - lastSeekSentElapsedMs
        if (elapsed < config.seekThrottleMs) {
            pendingThrottledSeekCommand = CommandPayload.seek(safePos)
            if (seekThrottleFlushJob?.isActive != true) {
                val waitMs = (config.seekThrottleMs - elapsed).coerceAtLeast(10L)
                seekThrottleFlushJob = scope.launch {
                    delay(waitMs)
                    seekThrottleFlushJob = null
                    val flushed = pendingThrottledSeekCommand ?: return@launch
                    pendingThrottledSeekCommand = null
                    lastSeekSentElapsedMs = elapsedRealtimeMsProvider()
                    runCatching { sendEnvelope(FlowSyncPayload.Command(flushed)) }
                }
            }
            return
        }
        pendingThrottledSeekCommand = null
        seekThrottleFlushJob?.cancel()
        seekThrottleFlushJob = null
        lastSeekSentElapsedMs = now
        scope.launch {
            runCatching { sendEnvelope(FlowSyncPayload.Command(CommandPayload.seek(safePos))) }
        }
    }

    override fun onRemoteToggleLike(track: com.flow.yandexmusic.domain.model.YMTrack) {
        val nextLiked = !likesRepository.isLiked(track.cleanTrackId)
        likesRepository.setOptimisticRemoteLikeState(track, nextLiked)
        if (!isRemoteControlled || _connectedPeer.value == null) return
        scope.launch {
            runCatching {
                sendEnvelope(
                    FlowSyncPayload.Command(
                        CommandPayload.toggleLike(track.id, track.primaryAlbumId)
                    )
                )
            }
        }
    }

    override fun onLocalPlaybackStateChanged(includeQueueWindow: Boolean) {
        if (!isLocalOwner || _connectedPeer.value == null) return
        scope.launch {
            broadcastStateIfOwner(includeQueueWindow)
        }
    }

    override fun onRemotePlay() = onRemoteCommand(CommandPayload.play())
    override fun onRemotePause() = onRemoteCommand(CommandPayload.pause())
    override fun onRemoteNext() = onRemoteCommand(CommandPayload.next())
    override fun onRemotePrevious() = onRemoteCommand(CommandPayload.previous())
    override fun onRemoteSetVolume(volume: Float) = onRemoteCommand(CommandPayload.setVolume(volume))
    override fun onRemoteAdjustVolume(delta: Float) = onRemoteCommand(CommandPayload.adjustVolume(delta))
    override fun onRemoteSetRepeatMode(mode: FlowSyncRepeatMode) = onRemoteCommand(CommandPayload.setRepeat(mode))
    override fun onRemoteToggleShuffle() = onRemoteCommand(CommandPayload.toggleShuffle())

    // MARK: - Transport Events

    private fun startTransportEventCollection() {
        eventJob?.cancel()
        eventJob = scope.launch {
            transport.events.collect { event ->
                handleTransportEvent(event)
            }
        }
    }

    private suspend fun handleTransportEvent(event: FlowSyncTransportEvent) {
        when (event) {
            is FlowSyncTransportEvent.StateChanged -> Unit

            is FlowSyncTransportEvent.PeerPaired -> Unit

            is FlowSyncTransportEvent.PeerConnected -> {
                disconnectGraceJob?.cancel()
                disconnectGraceJob = null
                revisionGuard.reset(0L)
                lastPublishedQueueVersion = -1L
                lastPublishedQueueWindowRange = null
                lastPublishedQueueTotalCount = -1
                _connectedPeer.value = ConnectedFlowSyncPeer(
                    peerId = event.peerId,
                    peerName = event.peerName,
                    capabilities = event.capabilities
                )
                _lastErrorMessage.value = null
                resolveInitialReconnectOwnership(
                    peerId = event.peerId,
                    peerName = event.peerName,
                    remoteSnapshot = event.initialSnapshot
                )
                sendSavedWavesSnapshot(authService.currentUserId())
                rebuildSharedAudioPool()
                sendAudioPoolSnapshot()
            }

            is FlowSyncTransportEvent.PeerDisconnected -> {
                if (event.closeCode == 1000 || config.shortDisconnectGraceMs <= 0L) {
                    handleDisconnectedCleanup(restoreLocalIfRemote = false)
                } else {
                    disconnectGraceJob?.cancel()
                    disconnectGraceJob = scope.launch {
                        delay(config.shortDisconnectGraceMs)
                        disconnectGraceJob = null
                        handleDisconnectedCleanup(restoreLocalIfRemote = false)
                    }
                }
            }

            is FlowSyncTransportEvent.RttUpdated -> {
                _rttMs.value = event.rttMs
            }

            is FlowSyncTransportEvent.MessageReceived -> {
                handleIncomingEnvelope(event.envelope, event.peerId)
            }

            is FlowSyncTransportEvent.PairingFailed -> {
                _lastErrorMessage.value = "Ошибка сопряжения: ${event.reason}"
            }

            is FlowSyncTransportEvent.AuthenticationRejected -> {
                _lastErrorMessage.value = "Ошибка авторизации: ${event.reason}"
                handleDisconnectedCleanup(restoreLocalIfRemote = true)
            }
        }
    }

    private suspend fun resolveInitialReconnectOwnership(
        peerId: String,
        peerName: String,
        remoteSnapshot: PlaybackStateSnapshot
    ) {
        val localSnap = buildCurrentLocalSnapshot(includeQueueWindow = false)
        val winner = resolveReconnectOwner(
            localSnapshot = localSnap,
            remoteSnapshot = remoteSnapshot,
            localDeviceId = localDeviceId,
            remoteDeviceId = peerId
        )
        if (winner == localDeviceId) {
            _activeOwnerId.value = localDeviceId
            playbackController.setRemoteControlled(false)
            stopInterpolationLoop()
            sessionModeObserver?.invoke(false, activeRemoteSyncPlayer)
            broadcastStateIfOwner(includeQueueWindow = true)
        } else {
            enterRemoteControllerMode(peerId = peerId, peerName = peerName, snapshot = remoteSnapshot)
        }
    }

    private suspend fun handleIncomingEnvelope(envelope: FlowSyncEnvelope, peerId: String) {
        when (val payload = envelope.payload) {
            is FlowSyncPayload.StateSync -> {
                if (!revisionGuard.shouldAccept(envelope.stateRevision)) return
                stateRevision = maxOf(stateRevision, envelope.stateRevision)
                (transport as? FlowSyncClient)?.updateKnownRevision(stateRevision)

                val snap = payload.value
                if (snap.activeOwnerId != localDeviceId) {
                    val peerName = _connectedPeer.value?.peerName ?: "Mac"
                    if (!isRemoteControlled) {
                        enterRemoteControllerMode(peerId = peerId, peerName = peerName, snapshot = snap)
                    } else {
                        applyRemoteSnapshotWithClockCompensation(snap, peerName)
                    }
                }
            }

            is FlowSyncPayload.Command -> {
                handleIncomingCommand(payload.value, envelope.msgId)
            }

            is FlowSyncPayload.HandoffPrepare -> {
                handleIncomingHandoffPrepare(payload.value, peerId)
            }

            is FlowSyncPayload.HandoffReady -> {
                handleIncomingHandoffReady(payload.value)
            }

            is FlowSyncPayload.HandoffCommit -> {
                handleIncomingHandoffCommit(payload.value)
            }

            is FlowSyncPayload.HandoffAbort -> {
                handleIncomingHandoffAbort(payload.value)
            }

            is FlowSyncPayload.SavedWavesSync -> {
                val uid = authService.currentUserId()
                if (!uid.isNullOrBlank()) {
                    savedWavePresetStore.mergeRemoteSync(payload.value, uid)
                }
            }

            is FlowSyncPayload.AudioPoolSync -> {
                handleIncomingAudioPoolSync(payload.value)
            }

            is FlowSyncPayload.Ack -> {
                envelope.replyTo?.let { msgId ->
                    pendingAckWaiters.remove(msgId)?.complete(payload.value)
                }
            }

            is FlowSyncPayload.Error -> {
                _lastErrorMessage.value = payload.value.message
            }

            else -> Unit
        }
    }

    private suspend fun enterRemoteControllerMode(
        peerId: String,
        peerName: String,
        snapshot: PlaybackStateSnapshot
    ) {
        _activeOwnerId.value = snapshot.activeOwnerId.ifBlank { peerId }
        waveSessionController.cancelPendingWaveWork()
        playbackController.setRemoteControlled(true, ownerName = peerName)
        sessionModeObserver?.invoke(true, activeRemoteSyncPlayer)
        applyRemoteSnapshotWithClockCompensation(snapshot, peerName)
    }

    private suspend fun applyRemoteSnapshotWithClockCompensation(
        snapshot: PlaybackStateSnapshot,
        peerName: String
    ) {
        val cached = lastRemoteSnapshot
        val effectiveSnapshot = if (snapshot.queueWindow == null &&
            cached?.queueWindow != null &&
            cached.queueWindow.isNotEmpty() &&
            (snapshot.queueVersion == cached.queueVersion ||
                (snapshot.currentTrack != null && cached.queueWindow.any {
                    it.id.substringBefore(':') == snapshot.currentTrack.id.substringBefore(':')
                }))
        ) {
            snapshot.copy(
                totalQueueCount = maxOf(snapshot.totalQueueCount, cached.totalQueueCount),
                queueWindowStart = cached.queueWindowStart,
                queueWindow = cached.queueWindow
            )
        } else {
            snapshot
        }

        lastRemoteSnapshot = effectiveSnapshot
        val now = elapsedRealtimeMsProvider()
        val isSeekLocked = now < seekLockUntilElapsedMs
        val compensatedMs = computeCompensatedPositionMs(
            snapshotPositionMs = effectiveSnapshot.positionMs,
            durationMs = effectiveSnapshot.durationMs,
            isPlaying = effectiveSnapshot.isPlaying,
            rttMs = _rttMs.value
        )

        if (!isSeekLocked) {
            remoteAnchorPositionMs = compensatedMs
            remoteAnchorElapsedMs = now
        }
        remoteAnchorRate = if (effectiveSnapshot.isPlaying) effectiveSnapshot.playbackRate.coerceAtLeast(0.0) else 0.0
        remoteAnchorDurationMs = effectiveSnapshot.durationMs

        val effectiveMs = if (isSeekLocked) remoteAnchorPositionMs else compensatedMs
        playbackController.applyRemoteSnapshot(
            snapshot = effectiveSnapshot,
            interpolatedPositionSec = effectiveMs / 1000.0,
            preserveSeekPosition = isSeekLocked,
            remotePeerName = peerName
        )
        activeRemoteSyncPlayer?.updateFromSnapshot(effectiveSnapshot, effectiveMs)

        effectiveSnapshot.currentTrack?.let { remoteTrackDto ->
            likesRepository.reconcileRemoteLikeState(
                track = remoteTrackDto.toYMTrack(),
                isLiked = remoteTrackDto.isLiked
            )
        }

        effectiveSnapshot.rotorState?.let { rotorDto ->
            waveSessionController.applySyncDTO(rotorDto)
        }

        if (effectiveSnapshot.isPlaying) {
            startInterpolationLoop()
        } else {
            stopInterpolationLoop()
        }
    }

    private suspend fun handleIncomingCommand(command: CommandPayload, msgId: String) {
        if (!isLocalOwner &&
            command.action != FlowSyncCommandAction.TOGGLE_LIKE &&
            command.action != FlowSyncCommandAction.SELECT_AUDIO_OUTPUT
        ) {
            runCatching {
                sendEnvelope(
                    replyTo = msgId,
                    payload = FlowSyncPayload.Error(
                        ErrorPayload("NOT_OWNER", "Android is in Remote Controller mode", recoverable = true)
                    )
                )
            }
            return
        }

        when (command.action) {
            FlowSyncCommandAction.PLAY -> playbackController.play()
            FlowSyncCommandAction.PAUSE -> playbackController.pause()
            FlowSyncCommandAction.TOGGLE_PLAY_PAUSE -> playbackController.togglePlayPause()
            FlowSyncCommandAction.NEXT -> playbackController.next()
            FlowSyncCommandAction.PREVIOUS -> playbackController.previous()
            FlowSyncCommandAction.SEEK -> playbackController.seekToSeconds((command.positionMs ?: 0L) / 1000.0)
            FlowSyncCommandAction.SET_VOLUME -> command.volume?.let(playbackController::setVolumeNormalized)
            FlowSyncCommandAction.ADJUST_VOLUME -> command.delta?.let(playbackController::adjustVolumeNormalized)
            FlowSyncCommandAction.SET_REPEAT -> command.repeatMode?.let {
                playbackController.setRepeatMode(it.toFlowRepeatMode())
            }
            FlowSyncCommandAction.TOGGLE_SHUFFLE -> playbackController.toggleShuffle()
            FlowSyncCommandAction.PLAY_QUEUE_INDEX -> command.index?.let(playbackController::playTrack)
            FlowSyncCommandAction.REMOVE_QUEUE_INDEX -> command.index?.let(playbackController::removeFromQueue)
            FlowSyncCommandAction.MOVE_QUEUE_ITEM -> {
                val fromIdx = command.fromIndex
                val toIdx = command.toIndex
                if (fromIdx != null && toIdx != null) {
                    playbackController.moveQueueItem(fromIdx, toIdx)
                }
            }
            FlowSyncCommandAction.PLAY_TRACK_CONTEXT -> {
                val tracks = command.tracks?.map { it.toYMTrack() }.orEmpty()
                if (tracks.isNotEmpty()) {
                    playbackController.playQueue(tracks, startIndex = command.startIndex ?: 0, waveMode = false)
                }
            }
            FlowSyncCommandAction.START_WAVE -> {
                val ctx = command.context?.toWaveContext()
                    ?: com.flow.yandexmusic.domain.model.YMWaveContext.MyWaveDefault
                val vibe = YMWaveVibePreset.fromRawValue(command.vibe)
                waveSessionController.startWave(context = ctx, vibe = vibe)
            }
            FlowSyncCommandAction.CHANGE_WAVE_VIBE -> {
                waveSessionController.applyVibe(YMWaveVibePreset.fromRawValue(command.vibe))
            }
            FlowSyncCommandAction.WAVE_TUNING -> {
                val signal = command.signal?.toYMWaveTuningSignal() ?: YMWaveTuningSignal.MORE_LIKE_THIS
                waveSessionController.sendTuningSignal(signal)
            }
            FlowSyncCommandAction.TOGGLE_LIKE -> {
                val targetId = command.trackId ?: playbackController.currentTrack.value?.id
                if (targetId != null) {
                    val existing = playbackController.queue.value.firstOrNull {
                        it.id == targetId || it.cleanTrackId == targetId.substringBefore(':')
                    } ?: com.flow.yandexmusic.domain.model.YMTrack(id = targetId, title = "")
                    likesRepository.toggleLike(existing)
                }
            }
            FlowSyncCommandAction.SELECT_AUDIO_OUTPUT -> {
                applyRemoteAudioOutputSelection(command)
            }
        }

        runCatching {
            sendEnvelope(
                replyTo = msgId,
                payload = FlowSyncPayload.Ack(AckPayload(status = "ok", action = command.action.rawValue))
            )
        }
        broadcastStateIfOwner(includeQueueWindow = true)
    }

    // MARK: - Handoff State Machine Handlers

    private suspend fun handleIncomingHandoffPrepare(prepare: HandoffPreparePayload, fromPeerId: String) {
        acquireHandoffWakeLock()
        // Mac pushed playback to Android (`targetOwnerId == localDeviceId`)
        if (prepare.targetOwnerId == localDeviceId) {
            val prevOwner = prepare.snapshot?.activeOwnerId ?: fromPeerId
            _handoffState.value = FlowSyncHandoffState.PreparingIncoming(localDeviceId, fromPeerId)
            pendingIncomingHandoff = PendingIncomingHandoff(fromPeerId, prevOwner, prepare)
            scheduleHandoffTimeout(prepare.timeoutMs, prevOwner)

            val trackDto = prepare.snapshot?.currentTrack
            if (trackDto != null) {
                val abortReason = playbackController.prepareForHandoff(
                    track = trackDto.toYMTrack(),
                    positionMs = prepare.snapshot.positionMs
                )
                if (abortReason != null) {
                    abortIncomingHandoff(
                        reason = abortReason,
                        restoreOwnerId = prevOwner,
                        message = abortReason.userMessage(),
                        notifyPeer = true
                    )
                    return
                }
            }

            _handoffState.value = FlowSyncHandoffState.AwaitingCommit(localDeviceId, prevOwner)
            val ready = HandoffReadyPayload(
                ready = true,
                preparedTrackId = trackDto?.id,
                preparedPositionMs = prepare.snapshot?.positionMs ?: 0L,
                canToggleBluetoothPower = null
            )
            runCatching { sendEnvelope(FlowSyncPayload.HandoffReady(ready)) }
                .onFailure {
                    abortIncomingHandoff(
                        reason = HandoffAbortReason.PEER_DISCONNECTED,
                        restoreOwnerId = prevOwner,
                        message = it.message ?: "Потеряна связь",
                        notifyPeer = false
                    )
                }
            return
        }

        // Mac initiated pull (`Android -> Mac` from Mac UI) while Android is Owner
        val exactPosMs = playbackController.localPositionMs()
        val wasPlaying = playbackController.isPlaying.value
        val snapshot = buildCurrentLocalSnapshot(includeQueueWindow = true).copy(
            positionMs = exactPosMs,
            isPlaying = wasPlaying,
            playbackRate = if (wasPlaying) 1.0 else 0.0
        )
        val btSnap = if (prepare.transferHeadphones && prepare.headphoneMode == HeadphoneMode.SINGLE_POINT_AUTO) {
            bluetoothHandoffManager.getConnectedHeadphones()
        } else {
            ConnectedHeadphonesSnapshot(null, null, false)
        }
        val outgoingHeadphoneMac = btSnap.macAddress ?: prepare.headphoneMac ?: _selectedHeadphoneMac.value
        val outgoingHeadphoneName = btSnap.name ?: prepare.headphoneName ?: _selectedHeadphoneName.value

        playbackController.fadeOutAndPauseForHandoff(durationMs = 120L)

        var bluetoothReleased = false
        if (prepare.transferHeadphones && prepare.headphoneMode == HeadphoneMode.SINGLE_POINT_AUTO) {
            val outcome = bluetoothHandoffManager.disconnectHeadphonesCleanly(
                targetMacAddress = outgoingHeadphoneMac,
                mode = prepare.headphoneMode,
                timeoutMs = 3_000L
            )
            bluetoothReleased = outcome.aclDisconnected
            rebuildSharedAudioPool()
            sendAudioPoolSnapshot()
        }

        pendingOutgoingHandoff = PendingOutgoingHandoff(
            targetPeerId = prepare.targetOwnerId,
            headphoneMac = outgoingHeadphoneMac,
            headphoneName = outgoingHeadphoneName,
            headphoneMode = prepare.headphoneMode,
            transferHeadphones = prepare.transferHeadphones,
            isPullToLocal = false,
            prePauseSnapshot = snapshot,
            bluetoothAlreadyReleased = true
        )
        _handoffState.value = FlowSyncHandoffState.AwaitingCommit(prepare.targetOwnerId, localDeviceId)
        scheduleHandoffTimeout(prepare.timeoutMs, localDeviceId)

        val ready = HandoffReadyPayload(
            ready = true,
            preparedTrackId = snapshot.currentTrack?.id,
            preparedPositionMs = exactPosMs,
            canToggleBluetoothPower = null,
            headphoneMac = outgoingHeadphoneMac,
            headphoneName = outgoingHeadphoneName,
            isPlaying = wasPlaying,
            snapshot = snapshot,
            bluetoothReleased = bluetoothReleased
        )
        runCatching { sendEnvelope(FlowSyncPayload.HandoffReady(ready)) }
            .onFailure {
                releaseHandoffWakeLock()
            }
    }

    private suspend fun handleIncomingHandoffReady(ready: HandoffReadyPayload) {
        val outgoing = pendingOutgoingHandoff ?: return
        if (!ready.ready) {
            handoffTimeoutJob?.cancel()
            pendingOutgoingHandoff = null
            playbackController.discardPreparedHandoff()
            releaseHandoffWakeLock()
            val msg = "Целевое устройство не готово к передаче"
            _handoffState.value = FlowSyncHandoffState.Failed(HandoffAbortReason.STREAM_ERROR, msg)
            _lastErrorMessage.value = msg
            return
        }

        // Pull flow: Mac -> Android
        if (outgoing.isPullToLocal) {
            val snap = ready.snapshot ?: lastRemoteSnapshot ?: PlaybackStateSnapshot.empty(localDeviceId)
            val track = snap.currentTrack?.toYMTrack()
            val shouldPlay = ready.isPlaying ?: snap.isPlaying
            val targetPosMs = if (ready.preparedPositionMs > 0L) ready.preparedPositionMs else snap.positionMs
            val compensatedMs = computeCompensatedPositionMs(
                snapshotPositionMs = targetPosMs,
                durationMs = snap.durationMs,
                isPlaying = shouldPlay,
                rttMs = _rttMs.value
            )

            if (track != null) {
                val abortReason = playbackController.prepareForHandoff(track, compensatedMs)
                if (abortReason != null) {
                    abortIncomingHandoff(
                        reason = abortReason,
                        restoreOwnerId = outgoing.targetPeerId,
                        message = abortReason.userMessage(),
                        notifyPeer = true
                    )
                    return
                }
            }

            handoffTimeoutJob?.cancel()
            pendingOutgoingHandoff = null

            val commit = HandoffCommitPayload(
                newOwnerId = localDeviceId,
                exactPositionMs = compensatedMs,
                wasPlaying = shouldPlay,
                snapshot = null
            )
            runCatching { sendEnvelope(FlowSyncPayload.HandoffCommit(commit)) }
                .onFailure {
                    playbackController.discardPreparedHandoff()
                    releaseHandoffWakeLock()
                    _handoffState.value = FlowSyncHandoffState.Failed(
                        HandoffAbortReason.PEER_DISCONNECTED,
                        it.message ?: "Ошибка отправки commit"
                    )
                    return
                }

            completeLocalTakeover(
                snapshot = snap,
                exactPositionMs = compensatedMs,
                shouldPlay = shouldPlay,
                transferHeadphones = outgoing.transferHeadphones,
                headphoneMode = outgoing.headphoneMode,
                headphoneMac = ready.headphoneMac ?: outgoing.headphoneMac,
                headphoneName = ready.headphoneName ?: outgoing.headphoneName,
                peerBluetoothReleased = ready.bluetoothReleased
            )
            return
        }

        // Push flow: Android -> Mac
        handoffTimeoutJob?.cancel()
        pendingOutgoingHandoff = null

        try {
            val exactPosMs = playbackController.localPositionMs()
            val wasPlaying = playbackController.isPlaying.value
            val peerName = _connectedPeer.value?.peerName ?: "Mac"
            val prePauseSnap = outgoing.prePauseSnapshot ?: buildCurrentLocalSnapshot(includeQueueWindow = true)

            playbackController.fadeOutAndPauseForHandoff(durationMs = 120L)

            var bluetoothReleased: Boolean? = null
            if (outgoing.transferHeadphones && outgoing.headphoneMode == HeadphoneMode.SINGLE_POINT_AUTO) {
                val outcome = bluetoothHandoffManager.disconnectHeadphonesCleanly(
                    targetMacAddress = outgoing.headphoneMac,
                    mode = outgoing.headphoneMode,
                    timeoutMs = 3_000L
                )
                bluetoothReleased = outcome.aclDisconnected
                if (!outcome.aclDisconnected &&
                    bluetoothHandoffManager.a2dpStatus.value == A2dpControlStatus.RESTRICTED_BY_FIRMWARE
                ) {
                    _nonFatalBannerMessage.value = "Прошивка заблокировала отключение наушников — отключите их вручную на телефоне"
                }
                rebuildSharedAudioPool()
                sendAudioPoolSnapshot()
                lastBtHandoffCompletedAtMs = elapsedRealtimeMsProvider()
            }

            _activeOwnerId.value = outgoing.targetPeerId
            stateRevision++
            revisionGuard.reset(0L)
            waveSessionController.cancelPendingWaveWork()
            playbackController.setRemoteControlled(true, ownerName = peerName)
            sessionModeObserver?.invoke(true, activeRemoteSyncPlayer)

            val remoteSnap = prePauseSnap.copy(
                activeOwnerId = outgoing.targetPeerId,
                positionMs = exactPosMs,
                isPlaying = wasPlaying,
                playbackRate = if (wasPlaying) 1.0 else 0.0
            )
            applyRemoteSnapshotWithClockCompensation(remoteSnap, peerName)

            val commit = HandoffCommitPayload(
                newOwnerId = outgoing.targetPeerId,
                exactPositionMs = exactPosMs,
                wasPlaying = wasPlaying,
                snapshot = null,
                bluetoothReleased = bluetoothReleased
            )
            runCatching { sendEnvelope(FlowSyncPayload.HandoffCommit(commit)) }
            _handoffState.value = FlowSyncHandoffState.Idle
            pendingMacAudioOutputAfterHandoff?.let { pendingCmd ->
                pendingMacAudioOutputAfterHandoff = null
                runCatching { sendEnvelope(FlowSyncPayload.Command(pendingCmd)) }
            }
        } finally {
            releaseHandoffWakeLock()
        }
    }

    private suspend fun handleIncomingHandoffCommit(commit: HandoffCommitPayload) {
        handoffTimeoutJob?.cancel()

        // Mac pushed playback to Android (`newOwnerId == localDeviceId`)
        if (commit.newOwnerId == localDeviceId) {
            val incoming = pendingIncomingHandoff
            pendingIncomingHandoff = null
            pendingOutgoingHandoff = null

            val effectiveSnapshot = commit.snapshot
                ?: incoming?.prepare?.snapshot
                ?: lastRemoteSnapshot
                ?: PlaybackStateSnapshot.empty(localDeviceId)

            val compensatedMs = computeCompensatedPositionMs(
                snapshotPositionMs = commit.exactPositionMs,
                durationMs = effectiveSnapshot.durationMs,
                isPlaying = commit.wasPlaying,
                rttMs = _rttMs.value
            )

            completeLocalTakeover(
                snapshot = effectiveSnapshot,
                exactPositionMs = compensatedMs,
                shouldPlay = commit.wasPlaying,
                transferHeadphones = incoming?.prepare?.transferHeadphones ?: false,
                headphoneMode = incoming?.prepare?.headphoneMode ?: latestSettings.flowSyncHeadphoneMode,
                headphoneMac = incoming?.prepare?.headphoneMac,
                headphoneName = incoming?.prepare?.headphoneName,
                peerBluetoothReleased = commit.bluetoothReleased
            )
            return
        }

        // Mac took ownership (`newOwnerId == macPeerId`)
        val outgoing = pendingOutgoingHandoff
        pendingOutgoingHandoff = null
        pendingIncomingHandoff = null
        val peerName = _connectedPeer.value?.peerName ?: "Mac"

        try {
            if (outgoing?.bluetoothAlreadyReleased != true) {
                playbackController.fadeOutAndPauseForHandoff(durationMs = 120L)
                if (outgoing?.transferHeadphones == true && outgoing.headphoneMode == HeadphoneMode.SINGLE_POINT_AUTO) {
                    bluetoothHandoffManager.disconnectHeadphonesCleanly(
                        targetMacAddress = outgoing.headphoneMac,
                        mode = outgoing.headphoneMode,
                        timeoutMs = 3_000L
                    )
                    rebuildSharedAudioPool()
                    sendAudioPoolSnapshot()
                }
            }
            if (outgoing?.transferHeadphones == true) {
                lastBtHandoffCompletedAtMs = elapsedRealtimeMsProvider()
            }

            _activeOwnerId.value = commit.newOwnerId
            stateRevision++
            revisionGuard.reset(0L)
            _handoffState.value = FlowSyncHandoffState.Idle
            pendingMacAudioOutputAfterHandoff?.let { pendingCmd ->
                pendingMacAudioOutputAfterHandoff = null
                runCatching { sendEnvelope(FlowSyncPayload.Command(pendingCmd)) }
            }
            waveSessionController.cancelPendingWaveWork()
            playbackController.setRemoteControlled(true, ownerName = peerName)
            sessionModeObserver?.invoke(true, activeRemoteSyncPlayer)

            commit.snapshot?.let { snap ->
                applyRemoteSnapshotWithClockCompensation(snap, peerName)
            }
        } finally {
            releaseHandoffWakeLock()
        }
    }

    private suspend fun completeLocalTakeover(
        snapshot: PlaybackStateSnapshot,
        exactPositionMs: Long,
        shouldPlay: Boolean,
        transferHeadphones: Boolean,
        headphoneMode: HeadphoneMode,
        headphoneMac: String?,
        headphoneName: String? = null,
        peerBluetoothReleased: Boolean? = null
    ) {
        try {
            if (transferHeadphones && headphoneMode == HeadphoneMode.SINGLE_POINT_AUTO) {
                val targetMac = headphoneMac ?: _selectedHeadphoneMac.value
                    ?: _sharedAudioPool.value.firstOrNull { it.transport == AudioTransportKindDTO.BLUETOOTH }?.bluetoothMac
                val targetName = headphoneName ?: _selectedHeadphoneName.value
                    ?: _sharedAudioPool.value.firstOrNull { it.transport == AudioTransportKindDTO.BLUETOOTH }?.name
                val releaseWaitMs = if (peerBluetoothReleased == true) 0L else 1_000L
                val connected = bluetoothHandoffManager.connectHeadphonesCleanly(
                    targetMacAddress = targetMac,
                    targetName = targetName,
                    mode = headphoneMode,
                    releaseWaitMs = releaseWaitMs
                )
                rebuildSharedAudioPool()
                sendAudioPoolSnapshot()
                lastBtHandoffCompletedAtMs = elapsedRealtimeMsProvider()
                if (!connected) {
                    val hasPerm = bluetoothHandoffManager.hasBluetoothConnectPermission()
                    val btOn = bluetoothHandoffManager.isBluetoothEnabled()
                    _nonFatalBannerMessage.value = when {
                        !hasPerm -> "Разрешите доступ к Bluetooth в настройках для переключения наушников"
                        !btOn -> "Включите Bluetooth для автоматического подключения наушников"
                        else -> "Подключите наушники к телефону"
                    }
                }
            }

            _activeOwnerId.value = localDeviceId
            stateRevision++
            revisionGuard.reset(stateRevision)
            lastPublishedQueueVersion = -1L
            lastPublishedQueueWindowRange = null
            lastPublishedQueueTotalCount = -1
            seekThrottleFlushJob?.cancel()
            seekThrottleFlushJob = null
            pendingThrottledSeekCommand = null
            volumeThrottleFlushJob?.cancel()
            volumeThrottleFlushJob = null
            pendingThrottledVolumeCommand = null
            stopInterpolationLoop()

            snapshot.rotorState?.let { rotorDto ->
                waveSessionController.applySyncDTO(rotorDto)
            }

            Log.i("FlowSync-BT", "[${elapsedRealtimeMsProvider()} ms] PLAYBACK_START | shouldPlay=$shouldPlay posMs=$exactPositionMs")
            playbackController.commitPreparedHandoff(
                snapshot = snapshot,
                exactPositionMs = exactPositionMs,
                shouldPlay = shouldPlay,
                fadeInMs = 150L
            )
            sessionModeObserver?.invoke(false, activeRemoteSyncPlayer)
            _handoffState.value = FlowSyncHandoffState.Idle
            broadcastStateIfOwner(includeQueueWindow = true)
        } finally {
            releaseHandoffWakeLock()
        }
    }

    private suspend fun handleIncomingHandoffAbort(abort: HandoffAbortPayload) {
        handoffTimeoutJob?.cancel()
        val hadEnteredRemote = isRemoteControlled && abort.restoreOwnerId == localDeviceId
        val outgoing = pendingOutgoingHandoff
        val fallbackSnap = lastRemoteSnapshot ?: outgoing?.prePauseSnapshot
        pendingOutgoingHandoff = null
        pendingIncomingHandoff = null
        playbackController.discardPreparedHandoff()

        if ((hadEnteredRemote || outgoing?.bluetoothAlreadyReleased == true) &&
            abort.restoreOwnerId == localDeviceId &&
            fallbackSnap != null
        ) {
            _activeOwnerId.value = localDeviceId
            stopInterpolationLoop()
            val posMs = if (hadEnteredRemote) remoteAnchorPositionMs else fallbackSnap.positionMs
            playbackController.commitPreparedHandoff(
                snapshot = fallbackSnap,
                exactPositionMs = posMs,
                shouldPlay = fallbackSnap.isPlaying
            )
            sessionModeObserver?.invoke(false, activeRemoteSyncPlayer)
        }

        releaseHandoffWakeLock()
        val msg = abort.message ?: abort.reason.userMessage()
        _handoffState.value = FlowSyncHandoffState.Failed(abort.reason, msg)
        _lastErrorMessage.value = msg
        _nonFatalBannerMessage.value = msg
    }

    private suspend fun abortIncomingHandoff(
        reason: HandoffAbortReason,
        restoreOwnerId: String,
        message: String,
        notifyPeer: Boolean
    ) {
        handoffTimeoutJob?.cancel()
        pendingIncomingHandoff = null
        pendingOutgoingHandoff = null
        playbackController.discardPreparedHandoff()
        releaseHandoffWakeLock()
        _handoffState.value = FlowSyncHandoffState.Failed(reason, message)
        _lastErrorMessage.value = message
        _nonFatalBannerMessage.value = message

        if (notifyPeer && _connectedPeer.value != null) {
            runCatching {
                sendEnvelope(
                    FlowSyncPayload.HandoffAbort(
                        HandoffAbortPayload(
                            reason = reason,
                            restoreOwnerId = restoreOwnerId,
                            message = message
                        )
                    )
                )
            }
        }
    }

    private fun scheduleHandoffTimeout(timeoutMs: Int, restoreOwnerId: String) {
        handoffTimeoutJob?.cancel()
        val safeMs = timeoutMs.coerceAtLeast(500).toLong()
        handoffTimeoutJob = scope.launch {
            delay(safeMs)
            if (!_handoffState.value.isInProgress) return@launch
            abortIncomingHandoff(
                reason = HandoffAbortReason.TIMEOUT,
                restoreOwnerId = restoreOwnerId,
                message = "Превышено время ожидания handoff ($safeMs мс)",
                notifyPeer = true
            )
        }
    }

    // MARK: - Heartbeat, Interpolation & Snapshot Builders

    private fun startHeartbeatLoop() {
        heartbeatJob?.cancel()
        if (config.heartbeatIntervalMs <= 0L) return
        heartbeatJob = scope.launch {
            while (isActive) {
                delay(config.heartbeatIntervalMs)
                if (isLocalOwner && playbackController.isPlaying.value && _connectedPeer.value != null) {
                    broadcastStateIfOwner(includeQueueWindow = false)
                }
            }
        }
    }

    private fun startInterpolationLoop() {
        if (interpolationJob?.isActive == true) return
        val interval = config.interpolationIntervalMs.coerceAtLeast(50L)
        interpolationJob = scope.launch {
            while (isActive) {
                delay(interval)
                if (!isRemoteControlled || remoteAnchorRate <= 0.0) break
                val now = elapsedRealtimeMsProvider()
                if (now < seekLockUntilElapsedMs) continue

                val posMs = currentInterpolatedPositionMs(now)
                playbackController.progressTracker.update(
                    currentTimeSec = posMs / 1000.0,
                    durationSec = remoteAnchorDurationMs / 1000.0
                )
            }
        }
    }

    private fun stopInterpolationLoop() {
        interpolationJob?.cancel()
        interpolationJob = null
    }

    private fun currentInterpolatedPositionMs(nowElapsedMs: Long = elapsedRealtimeMsProvider()): Long {
        val elapsed = (nowElapsedMs - remoteAnchorElapsedMs).coerceAtLeast(0L)
        return computeCompensatedPositionMs(
            snapshotPositionMs = remoteAnchorPositionMs,
            durationMs = remoteAnchorDurationMs,
            isPlaying = remoteAnchorRate > 0.0,
            rttMs = 0.0,
            elapsedSinceAnchorMs = elapsed,
            playbackRate = remoteAnchorRate
        )
    }

    private suspend fun buildCurrentLocalSnapshot(includeQueueWindow: Boolean): PlaybackStateSnapshot {
        val owner = _activeOwnerId.value.ifBlank { localDeviceId }
        val rotorDto = if (playbackController.isWaveMode.value) {
            waveSessionController.exportSyncDTO()
        } else {
            null
        }
        val queueCount = playbackController.queue.value.size
        val curIdx = if (queueCount > 0) playbackController.currentIndex.value.coerceIn(0, queueCount - 1) else 0
        val shiftedOutsideWindow = if (!playbackController.isRemoteControlled && queueCount > 0) {
            val range = lastPublishedQueueWindowRange
            if (range == null || lastPublishedQueueTotalCount != queueCount) {
                true
            } else {
                val nearStart = curIdx < range.first + 1 && range.first > 0
                val nearEnd = curIdx + 5 > range.last && range.last < queueCount - 1
                nearStart || nearEnd || curIdx !in range
            }
        } else {
            false
        }
        val shouldInclude = includeQueueWindow ||
            (playbackController.queueVersion != lastPublishedQueueVersion) ||
            shiftedOutsideWindow
        val snap = playbackController.buildPlaybackSnapshot(
            ownerId = owner,
            likedTrackIds = likesRepository.likedTrackIds.value,
            rotorState = rotorDto,
            includeQueueWindow = shouldInclude
        )
        if (shouldInclude) {
            lastPublishedQueueVersion = playbackController.queueVersion
            lastPublishedQueueTotalCount = snap.totalQueueCount
            val win = snap.queueWindow
            lastPublishedQueueWindowRange = if (!win.isNullOrEmpty()) {
                snap.queueWindowStart..(snap.queueWindowStart + win.size - 1)
            } else {
                null
            }
        }
        return snap
    }

    suspend fun broadcastStateIfOwner(includeQueueWindow: Boolean = false) {
        if (!isLocalOwner || _connectedPeer.value == null) return
        val snap = buildCurrentLocalSnapshot(includeQueueWindow)
        stateRevision++
        runCatching {
            sendEnvelope(FlowSyncPayload.StateSync(snap))
        }
    }

    private suspend fun sendEnvelope(
        payload: FlowSyncPayload,
        replyTo: String? = null
    ): String {
        val env = FlowSyncEnvelope.of(
            senderId = localDeviceId,
            stateRevision = stateRevision,
            replyTo = replyTo,
            sentAtMs = epochMsProvider(),
            payload = payload
        )
        (transport as? FlowSyncClient)?.updateKnownRevision(stateRevision)
        transport.send(env)
        return env.msgId
    }

    private suspend fun sendEnvelopeAndAwaitAck(
        payload: FlowSyncPayload,
        timeoutMs: Long = 4_000L
    ): AckPayload? {
        val deferred = CompletableDeferred<AckPayload>()
        val msgId = sendEnvelope(payload)
        pendingAckWaiters[msgId] = deferred
        return try {
            withTimeoutOrNull(timeoutMs) { deferred.await() }
        } finally {
            pendingAckWaiters.remove(msgId)
        }
    }

    private fun handleDisconnectedCleanup(restoreLocalIfRemote: Boolean) {
        disconnectGraceJob?.cancel()
        disconnectGraceJob = null
        seekThrottleFlushJob?.cancel()
        seekThrottleFlushJob = null
        pendingThrottledSeekCommand = null
        volumeThrottleFlushJob?.cancel()
        volumeThrottleFlushJob = null
        pendingThrottledVolumeCommand = null
        pendingMacAudioOutputAfterHandoff = null
        _connectedPeer.value = null
        remoteAudioDevices = emptyList()
        scope.launch { rebuildSharedAudioPool() }
        stopInterpolationLoop()
        if (_handoffState.value.isInProgress) {
            handoffTimeoutJob?.cancel()
            pendingOutgoingHandoff = null
            pendingIncomingHandoff = null
            playbackController.discardPreparedHandoff()
            _handoffState.value = FlowSyncHandoffState.Failed(
                HandoffAbortReason.PEER_DISCONNECTED,
                "Соединение с Mac потеряно"
            )
        }
        if (restoreLocalIfRemote && isRemoteControlled) {
            _activeOwnerId.value = localDeviceId
            playbackController.setRemoteControlled(false)
            sessionModeObserver?.invoke(false, activeRemoteSyncPlayer)
        }
    }

    // MARK: - Settings, Call Monitoring & Auth Lifecycle

    private fun observeSettings() {
        scope.launch {
            settingsDataStore.settingsFlow.collect { newSettings ->
                val prev = latestSettings
                latestSettings = newSettings

                if (newSettings.flowSyncPauseMacOnCall && !prev.flowSyncPauseMacOnCall) {
                    startCallMonitoringIfNeeded()
                } else if (!newSettings.flowSyncPauseMacOnCall && prev.flowSyncPauseMacOnCall) {
                    callStateMonitor.stopMonitoring()
                }

                if (!newSettings.flowSyncEnabled && prev.flowSyncEnabled) {
                    discoveryManager.stopDiscovery()
                    transport.disconnect("FLOWSYNC_DISABLED")
                    handleDisconnectedCleanup(restoreLocalIfRemote = true)
                }
            }
        }
    }

    private fun startCallMonitoringIfNeeded() {
        if (!latestSettings.flowSyncPauseMacOnCall) return
        callStateMonitor.startMonitoring(
            onCallStarted = {
                scope.launch {
                    if (isRemoteControlled && playbackController.isPlaying.value && _connectedPeer.value != null) {
                        pausedMacForCall = true
                        onRemoteCommand(CommandPayload.pause())
                    }
                }
            },
            onCallEnded = {
                scope.launch {
                    if (pausedMacForCall && _connectedPeer.value != null) {
                        pausedMacForCall = false
                        _showReturnMusicToMacPrompt.value = true
                        _nonFatalBannerMessage.value = "Звонок завершён — вернуть музыку на Mac?"
                    }
                }
            }
        )
    }

    override suspend fun onSessionAuthenticated(uid: String) {
        discoveryManager.updateLocalUid(uid)
        savedWavePresetStore.loadIfNeeded(uid)
        val settings = settingsDataStore.current()
        if (!settings.flowSyncEnabled) return
        if (settings.flowSyncPauseMacOnCall) {
            startCallMonitoringIfNeeded()
        }
        val preferredId = settings.flowSyncPreferredMacDeviceId
        val preferredHost = settings.flowSyncPreferredMacHost
        val preferredPort = settings.flowSyncPreferredMacPort
        if (!preferredId.isNullOrBlank() &&
            !preferredHost.isNullOrBlank() &&
            preferredPort > 0 &&
            keyStore.getPeer(preferredId) != null
        ) {
            val endpoint = FlowSyncEndpoint(
                deviceId = preferredId,
                displayName = settings.flowSyncPreferredMacName ?: "Mac",
                host = preferredHost,
                port = preferredPort,
                uidHash = FlowSyncCrypto.computeUidHash(uid),
                macAddress = settings.flowSyncPreferredMacAddress
            )
            lastConnectedEndpoint = endpoint
            runCatching { transport.connect(endpoint) }
        }
    }

    override suspend fun onSessionSignOut() {
        discoveryManager.stopDiscovery()
        discoveryManager.updateLocalUid(null)
        callStateMonitor.stopMonitoring()
        runCatching { transport.disconnect("SESSION_SIGN_OUT") }
        handleDisconnectedCleanup(restoreLocalIfRemote = true)
    }

    // MARK: - Saved Waves Sync & Shared Audio Device Pool

    suspend fun sendSavedWavesSnapshot(explicitUid: String? = null) {
        if (_connectedPeer.value == null) return
        val uid = explicitUid ?: authService.currentUserId()
        if (uid.isNullOrBlank()) return
        val payload = savedWavePresetStore.exportSyncPayload(uid)
        runCatching { sendEnvelope(FlowSyncPayload.SavedWavesSync(payload)) }
    }

    suspend fun sendAudioPoolSnapshot() {
        if (_connectedPeer.value == null) return
        val localDevices = buildLocalSharedAudioDevices()
        val payload = AudioPoolSyncPayload(
            devices = localDevices,
            selectedHeadphoneMac = _selectedHeadphoneMac.value,
            selectedHeadphoneName = _selectedHeadphoneName.value
        )
        runCatching { sendEnvelope(FlowSyncPayload.AudioPoolSync(payload)) }
    }

    private suspend fun handleIncomingAudioPoolSync(payload: AudioPoolSyncPayload) {
        remoteAudioDevices = payload.devices
        if (!payload.selectedHeadphoneMac.isNullOrBlank() && _selectedHeadphoneMac.value.isNullOrBlank()) {
            _selectedHeadphoneMac.value = payload.selectedHeadphoneMac
            _selectedHeadphoneName.value = payload.selectedHeadphoneName
        }
        rebuildSharedAudioPool()
    }

    private suspend fun buildLocalSharedAudioDevices(): List<SharedAudioDeviceDTO> {
        val result = ArrayList<SharedAudioDeviceDTO>()
        val bondedBt = bluetoothHandoffManager.getBondedAudioDevices()
        val activePrefMac = _selectedHeadphoneMac.value?.trim()?.uppercase()
        val seenMacs = HashSet<String>()

        for (bt in bondedBt) {
            val normMac = bt.macAddress.trim().uppercase()
            seenMacs.add(normMac)
            val selected = (activePrefMac != null && activePrefMac == normMac) ||
                (activePrefMac == null && bt.isConnected)
            result.add(
                SharedAudioDeviceDTO(
                    id = "bt:$normMac",
                    name = bt.name,
                    transport = AudioTransportKindDTO.BLUETOOTH,
                    hostPlatform = "android",
                    bluetoothMac = normMac,
                    systemDeviceId = normMac,
                    isConnectedOnMac = false,
                    isConnectedOnAndroid = bt.isConnected,
                    isSelected = selected
                )
            )
        }

        val prefId = audioDeviceManager.selectedDeviceId.value
        for (dev in audioDeviceManager.availableDevices.value) {
            if (dev.kind == AudioDeviceKind.BLUETOOTH) continue
            result.add(
                SharedAudioDeviceDTO(
                    id = "android:${dev.id}",
                    name = dev.name,
                    transport = AudioTransportKindDTO.fromAudioDeviceKind(dev.kind),
                    hostPlatform = "android",
                    bluetoothMac = null,
                    systemDeviceId = dev.id.toString(),
                    isConnectedOnMac = false,
                    isConnectedOnAndroid = (prefId == dev.id) || (prefId == null && dev.kind == AudioDeviceKind.SPEAKER),
                    isSelected = (prefId == dev.id)
                )
            )
        }
        return result
    }

    suspend fun rebuildSharedAudioPool() {
        val local = buildLocalSharedAudioDevices()
        val mergedBt = LinkedHashMap<String, SharedAudioDeviceDTO>()
        val nonBt = ArrayList<SharedAudioDeviceDTO>()
        val prefMac = _selectedHeadphoneMac.value?.trim()?.uppercase()

        fun mergeBt(item: SharedAudioDeviceDTO) {
            val key = item.bluetoothMac?.trim()?.uppercase() ?: item.name.lowercase()
            val existing = mergedBt[key]
            if (existing != null) {
                val mac = existing.bluetoothMac ?: item.bluetoothMac
                val isSelected = (prefMac != null && mac?.trim()?.uppercase() == prefMac) ||
                    existing.isSelected || item.isSelected
                mergedBt[key] = SharedAudioDeviceDTO(
                    id = if (mac != null) "bt:${mac.trim().uppercase()}" else existing.id,
                    name = if (existing.name.length >= item.name.length) existing.name else item.name,
                    transport = AudioTransportKindDTO.BLUETOOTH,
                    hostPlatform = "both",
                    bluetoothMac = mac,
                    systemDeviceId = existing.systemDeviceId ?: item.systemDeviceId,
                    isConnectedOnMac = existing.isConnectedOnMac || item.isConnectedOnMac,
                    isConnectedOnAndroid = existing.isConnectedOnAndroid || item.isConnectedOnAndroid,
                    isSelected = isSelected
                )
            } else {
                mergedBt[key] = item
            }
        }

        for (item in local) {
            if (item.transport == AudioTransportKindDTO.BLUETOOTH) mergeBt(item) else nonBt.add(item)
        }
        for (item in remoteAudioDevices) {
            if (item.transport == AudioTransportKindDTO.BLUETOOTH) mergeBt(item) else nonBt.add(item)
        }

        val sortedBt = mergedBt.values.sortedWith(
            compareByDescending<SharedAudioDeviceDTO> { it.isConnectedOnAndroid || it.isConnectedOnMac }
                .thenBy { it.name.lowercase() }
        )
        val sortedNonBt = nonBt.sortedWith(
            compareBy<SharedAudioDeviceDTO> { it.hostPlatform }
                .thenBy { it.name.lowercase() }
        )
        _sharedAudioPool.value = sortedBt + sortedNonBt
    }

    fun selectSharedAudioDevice(device: SharedAudioDeviceDTO) {
        scope.launch {
            if (device.transport == AudioTransportKindDTO.BLUETOOTH) {
                val mac = device.bluetoothMac
                val mode = latestSettings.flowSyncHeadphoneMode.let {
                    if (it == HeadphoneMode.SPEAKERS_ONLY) HeadphoneMode.SINGLE_POINT_AUTO else it
                }
                _selectedHeadphoneMac.value = mac
                _selectedHeadphoneName.value = device.name
                rebuildSharedAudioPool()

                if (_connectedPeer.value != null) {
                    val cmd = CommandPayload.selectAudioOutput(
                        deviceId = device.id,
                        headphoneMac = mac,
                        headphoneName = device.name,
                        targetPlatform = if (isLocalOwner) "android" else "macos"
                    )
                    if (isLocalOwner && mode == HeadphoneMode.SINGLE_POINT_AUTO && device.isConnectedOnMac) {
                        runCatching {
                            sendEnvelopeAndAwaitAck(FlowSyncPayload.Command(cmd), timeoutMs = 4_000L)
                        }
                    } else {
                        runCatching { sendEnvelope(FlowSyncPayload.Command(cmd)) }
                    }
                    sendAudioPoolSnapshot()
                }

                if (isLocalOwner) {
                    val ok = bluetoothHandoffManager.connectHeadphonesCleanly(
                        targetMacAddress = mac,
                        targetName = device.name,
                        mode = mode,
                        releaseWaitMs = 0L
                    )
                    lastBtHandoffCompletedAtMs = elapsedRealtimeMsProvider()
                    rebuildSharedAudioPool()
                    sendAudioPoolSnapshot()
                    if (!ok) {
                        _nonFatalBannerMessage.value = "Не удалось подключить ${device.name} к телефону"
                    } else {
                        broadcastStateIfOwner(includeQueueWindow = false)
                    }
                }
                return@launch
            }

            if (device.hostPlatform == "android") {
                val rawId = device.systemDeviceId?.toIntOrNull()
                if (rawId != null) {
                    settingsDataStore.setPreferredAudioDeviceId(rawId)
                    audioDeviceManager.configurePolicy(
                        preferredDeviceId = rawId,
                        bitPerfectEnabled = latestSettings.usbBitPerfectEnabled,
                        fixedVolumeEnabled = latestSettings.usbFixedVolumeEnabled
                    )
                }
                if (isRemoteControlled && _connectedPeer.value != null) {
                    initiateHandoffToLocal()
                } else {
                    rebuildSharedAudioPool()
                    sendAudioPoolSnapshot()
                    broadcastStateIfOwner(includeQueueWindow = false)
                }
                return@launch
            }

            if (device.hostPlatform == "macos") {
                val cmd = CommandPayload.selectAudioOutput(
                    deviceId = device.systemDeviceId ?: device.id,
                    headphoneMac = null,
                    headphoneName = device.name,
                    targetPlatform = "macos"
                )
                if (isLocalOwner && _connectedPeer.value != null) {
                    pendingMacAudioOutputAfterHandoff = cmd
                    initiateHandoffToMac(overrideHeadphoneMode = HeadphoneMode.SPEAKERS_ONLY)
                } else if (_connectedPeer.value != null) {
                    runCatching { sendEnvelope(FlowSyncPayload.Command(cmd)) }
                }
            }
        }
    }

    private suspend fun applyRemoteAudioOutputSelection(command: CommandPayload) {
        if (!command.headphoneMac.isNullOrBlank()) {
            _selectedHeadphoneMac.value = command.headphoneMac
            _selectedHeadphoneName.value = command.headphoneName
            rebuildSharedAudioPool()
            if (command.targetPlatform == "macos" && !isLocalOwner) {
                bluetoothHandoffManager.disconnectHeadphonesCleanly(
                    targetMacAddress = command.headphoneMac,
                    mode = latestSettings.flowSyncHeadphoneMode,
                    timeoutMs = 3_000L
                )
            } else if (isLocalOwner) {
                val mode = latestSettings.flowSyncHeadphoneMode.let {
                    if (it == HeadphoneMode.SPEAKERS_ONLY) HeadphoneMode.SINGLE_POINT_AUTO else it
                }
                bluetoothHandoffManager.connectHeadphonesCleanly(
                    targetMacAddress = command.headphoneMac,
                    targetName = command.headphoneName,
                    mode = mode,
                    releaseWaitMs = 0L
                )
            }
            rebuildSharedAudioPool()
            sendAudioPoolSnapshot()
            return
        }

        val devId = command.deviceId?.removePrefix("android:")?.toIntOrNull()
        if (isLocalOwner && command.targetPlatform == "android" && devId != null) {
            settingsDataStore.setPreferredAudioDeviceId(devId)
            audioDeviceManager.configurePolicy(
                preferredDeviceId = devId,
                bitPerfectEnabled = latestSettings.usbBitPerfectEnabled,
                fixedVolumeEnabled = latestSettings.usbFixedVolumeEnabled
            )
            rebuildSharedAudioPool()
            sendAudioPoolSnapshot()
        }
    }

    companion object {
        /**
         * Resolves ownership conflict on reconnect according to FlowSync v1 Last Active Play Wins.
         */
        fun resolveReconnectOwner(
            localSnapshot: PlaybackStateSnapshot,
            remoteSnapshot: PlaybackStateSnapshot,
            localDeviceId: String,
            remoteDeviceId: String
        ): String {
            if (localSnapshot.isPlaying && remoteSnapshot.isPlaying) {
                val localPlayAt = localSnapshot.lastPlayActionAtMs ?: 0L
                val remotePlayAt = remoteSnapshot.lastPlayActionAtMs ?: 0L
                return if (localPlayAt > remotePlayAt) localDeviceId else remoteDeviceId
            }
            if (remoteSnapshot.isPlaying && !localSnapshot.isPlaying) {
                return remoteDeviceId
            }
            if (localSnapshot.isPlaying && !remoteSnapshot.isPlaying) {
                return localDeviceId
            }
            val localPlayAt = localSnapshot.lastPlayActionAtMs ?: 0L
            val remotePlayAt = remoteSnapshot.lastPlayActionAtMs ?: 0L
            if (remotePlayAt > localPlayAt ||
                (remoteSnapshot.currentTrack != null && localSnapshot.currentTrack == null)
            ) {
                return remoteDeviceId
            }
            return localDeviceId
        }

        /**
         * Computes clock-skew-safe interpolated position using monotonic elapsed time + `rttMs / 2`.
         */
        fun computeCompensatedPositionMs(
            snapshotPositionMs: Long,
            durationMs: Long,
            isPlaying: Boolean,
            rttMs: Double,
            elapsedSinceAnchorMs: Long = 0L,
            playbackRate: Double = 1.0
        ): Long {
            val rttCompMs = if (isPlaying) (rttMs.coerceAtLeast(0.0) / 2.0).roundToLong() else 0L
            val elapsedCompMs = if (isPlaying) {
                (elapsedSinceAnchorMs.coerceAtLeast(0L).toDouble() * playbackRate.coerceAtLeast(0.0)).roundToLong()
            } else {
                0L
            }
            val raw = snapshotPositionMs + rttCompMs + elapsedCompMs
            return if (durationMs > 0L) {
                raw.coerceIn(0L, durationMs)
            } else {
                raw.coerceAtLeast(0L)
            }
        }
    }
}
