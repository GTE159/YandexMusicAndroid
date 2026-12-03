package com.flow.yandexmusic.sync

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Hybrid [FlowSyncTransport] combining LAN WebSocket ([FlowSyncClient]) and BLE GATT ([FlowSyncBleClient]).
 * Handles AUTO failover (Wi-Fi -> BLE in 0ms without Wi-Fi or 3.5s on LAN failure),
 * seamless BLE <-> LAN switching without dropping FlowSyncCoordinator sessions,
 * and 128-entry `msgId` deduplication.
 */
@Singleton
class HybridFlowSyncTransport internal constructor(
    private val context: Context?,
    private val lanClient: FlowSyncTransport,
    private val bleClient: FlowSyncTransport,
    private val wifiAvailableProvider: () -> Boolean,
    private val lanFailoverDelayMs: Long = 3_500L,
    private val lanDisconnectGraceMs: Long = 2_500L,
    private val bleUpgradeCloseDelayMs: Long = 500L
) : FlowSyncTransport {

    @Inject
    constructor(
        @ApplicationContext context: Context,
        lanClient: FlowSyncClient,
        bleClient: FlowSyncBleClient
    ) : this(
        context = context,
        lanClient = lanClient,
        bleClient = bleClient,
        wifiAvailableProvider = { isWifiConnected(context) }
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val _state = MutableStateFlow<FlowSyncTransportState>(FlowSyncTransportState.Stopped)
    override val state: StateFlow<FlowSyncTransportState> = _state.asStateFlow()

    private val _activeChannel = MutableStateFlow(FlowSyncChannelKind.NONE)
    val activeChannel: StateFlow<FlowSyncChannelKind> = _activeChannel.asStateFlow()

    val lanState: StateFlow<FlowSyncTransportState> get() = lanClient.state
    val bleState: StateFlow<FlowSyncTransportState> get() = bleClient.state

    @Volatile
    var onWifiAvailableForUpgrade: (() -> Unit)? = null

    private val _events = MutableSharedFlow<FlowSyncTransportEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<FlowSyncTransportEvent> = _events.asSharedFlow()

    private val lock = Any()
    private val recentMsgIdQueue = ArrayDeque<String>()
    private val recentMsgIdSet = HashSet<String>()

    @Volatile
    private var transportMode: FlowSyncTransportMode = FlowSyncTransportMode.AUTO

    @Volatile
    private var currentEndpoint: FlowSyncEndpoint? = null

    @Volatile
    private var currentBleAddress: String? = null

    @Volatile
    private var lanConnected: Boolean = false

    @Volatile
    private var bleConnected: Boolean = false

    @Volatile
    private var shouldAutoReconnect: Boolean = false

    private var failoverJob: Job? = null
    private var graceDisconnectJob: Job? = null
    private var bleCloseAfterUpgradeJob: Job? = null
    private var wifiCallbackRegistered: Boolean = false

    private val connectivityManager: ConnectivityManager? =
        context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val wifiCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handleWifiAvailable()
        }

        override fun onLost(network: Network) {
            scope.launch {
                delay(150L)
                handleWifiLost()
            }
        }
    }

    internal fun handleWifiAvailable() {
        if (!shouldAutoReconnect || transportMode == FlowSyncTransportMode.BLE_ONLY) return
        if (lanConnected) return
        onWifiAvailableForUpgrade?.invoke()
        val endpoint = currentEndpoint ?: return
        if (endpoint.host.isNotBlank() && endpoint.port > 0) {
            scope.launch {
                runCatching { lanClient.connect(endpoint) }
            }
        }
    }

    internal suspend fun handleWifiLost() {
        if (wifiAvailableProvider()) return
        val endpoint = currentEndpoint ?: return
        if (!shouldAutoReconnect || transportMode != FlowSyncTransportMode.AUTO) return
        (lanClient as? FlowSyncClient)?.suspendForWifiLoss()
        lanConnected = false
        ensureBleConnectStarted(endpoint)
    }

    init {
        observeChildEvents(lanClient, FlowSyncChannelKind.LAN)
        observeChildEvents(bleClient, FlowSyncChannelKind.BLE)
    }

    fun setTransportMode(mode: FlowSyncTransportMode) {
        val prev = transportMode
        if (prev == mode) return
        transportMode = mode
        val endpoint = currentEndpoint ?: return
        if (!shouldAutoReconnect) return

        scope.launch {
            when (mode) {
                FlowSyncTransportMode.AUTO -> {
                    connect(endpoint)
                }
                FlowSyncTransportMode.LAN_ONLY -> {
                    bleClient.disconnect("MODE_LAN_ONLY")
                    if (endpoint.host.isNotBlank() && endpoint.port > 0) {
                        lanClient.connect(endpoint)
                    }
                }
                FlowSyncTransportMode.BLE_ONLY -> {
                    lanClient.disconnect("MODE_BLE_ONLY")
                    connectBle(endpoint, currentBleAddress)
                }
            }
        }
    }

    override suspend fun connect(endpoint: FlowSyncEndpoint) {
        connectWithOptionalBleAddress(endpoint, bleAddress = null)
    }

    suspend fun connectWithOptionalBleAddress(endpoint: FlowSyncEndpoint, bleAddress: String?) {
        synchronized(lock) {
            failoverJob?.cancel()
            failoverJob = null
            graceDisconnectJob?.cancel()
            graceDisconnectJob = null
            bleCloseAfterUpgradeJob?.cancel()
            bleCloseAfterUpgradeJob = null
            currentEndpoint = endpoint
            if (!bleAddress.isNullOrBlank()) {
                currentBleAddress = bleAddress
            }
            shouldAutoReconnect = true
        }
        registerWifiCallbackIfNeeded()

        when (transportMode) {
            FlowSyncTransportMode.LAN_ONLY -> {
                bleClient.disconnect("LAN_ONLY")
                lanClient.connect(endpoint)
            }
            FlowSyncTransportMode.BLE_ONLY -> {
                lanClient.disconnect("BLE_ONLY")
                connectBle(endpoint, currentBleAddress)
            }
            FlowSyncTransportMode.AUTO -> {
                val hasWifi = wifiAvailableProvider()
                val hasLanEndpoint = endpoint.host.isNotBlank() && endpoint.port > 0
                if (hasWifi && hasLanEndpoint) {
                    lanClient.connect(endpoint)
                    failoverJob = scope.launch {
                        delay(lanFailoverDelayMs)
                        if (!lanConnected && !bleConnected && shouldAutoReconnect && transportMode == FlowSyncTransportMode.AUTO) {
                            ensureBleConnectStarted(currentEndpoint ?: endpoint)
                        }
                    }
                } else {
                    connectBle(endpoint, currentBleAddress)
                }
            }
        }
    }

    override suspend fun pair(endpoint: FlowSyncEndpoint, pin: String) {
        pairWithOptionalBleAddress(endpoint, pin, bleAddress = null)
    }

    suspend fun pairWithOptionalBleAddress(endpoint: FlowSyncEndpoint, pin: String, bleAddress: String?) {
        synchronized(lock) {
            failoverJob?.cancel()
            failoverJob = null
            graceDisconnectJob?.cancel()
            graceDisconnectJob = null
            currentEndpoint = endpoint
            if (!bleAddress.isNullOrBlank()) {
                currentBleAddress = bleAddress
            }
            shouldAutoReconnect = false
        }
        val useBle = transportMode == FlowSyncTransportMode.BLE_ONLY ||
            endpoint.host.isBlank() || endpoint.port <= 0 || !wifiAvailableProvider()
        if (useBle) {
            lanClient.disconnect("PAIR_OVER_BLE")
            val ble = bleClient as? FlowSyncBleClient
            if (ble != null) {
                ble.pairWithBleAddress(endpoint, pin, bleAddress)
            } else {
                bleClient.pair(endpoint, pin)
            }
        } else {
            bleClient.disconnect("PAIR_OVER_LAN")
            lanClient.pair(endpoint, pin)
        }
    }

    override suspend fun disconnect(reason: String?) {
        synchronized(lock) {
            shouldAutoReconnect = false
            failoverJob?.cancel()
            failoverJob = null
            graceDisconnectJob?.cancel()
            graceDisconnectJob = null
            bleCloseAfterUpgradeJob?.cancel()
            bleCloseAfterUpgradeJob = null
            lanConnected = false
            bleConnected = false
        }
        unregisterWifiCallback()
        lanClient.disconnect(reason)
        bleClient.disconnect(reason)
        setActiveChannel(currentEndpoint?.deviceId, FlowSyncChannelKind.NONE)
        updateState(FlowSyncTransportState.Stopped)
    }

    override suspend fun send(envelope: FlowSyncEnvelope) {
        val channel = _activeChannel.value
        if ((channel == FlowSyncChannelKind.LAN || lanConnected) && transportMode != FlowSyncTransportMode.BLE_ONLY) {
            runCatching {
                lanClient.send(envelope)
                return
            }.onFailure { err ->
                if (bleConnected && transportMode == FlowSyncTransportMode.AUTO) {
                    bleClient.send(envelope)
                    return
                }
                throw err
            }
        }
        if ((channel == FlowSyncChannelKind.BLE || bleConnected) && transportMode != FlowSyncTransportMode.LAN_ONLY) {
            bleClient.send(envelope)
            return
        }
        throw IllegalStateException("FlowSync HybridTransport is not connected")
    }

    fun updateKnownRevision(revision: Long) {
        (lanClient as? FlowSyncClient)?.updateKnownRevision(revision)
        (bleClient as? FlowSyncBleClient)?.updateKnownRevision(revision)
    }

    fun currentTargetEndpoint(): FlowSyncEndpoint? = currentEndpoint

    fun currentBleAddress(): String? = currentBleAddress ?: (bleClient as? FlowSyncBleClient)?.currentBleAddress

    fun updateEndpointAndReconnectIfNeeded(endpoint: FlowSyncEndpoint) {
        val prev = currentEndpoint
        currentEndpoint = endpoint
        if (transportMode != FlowSyncTransportMode.BLE_ONLY && endpoint.host.isNotBlank() && endpoint.port > 0) {
            (lanClient as? FlowSyncClient)?.updateEndpointAndReconnectIfNeeded(endpoint)
            val hostOrPortChanged = prev == null || prev.host != endpoint.host || prev.port != endpoint.port
            if (!lanConnected && shouldAutoReconnect && wifiAvailableProvider()) {
                val lanSt = lanClient.state.value
                if (hostOrPortChanged || (lanSt !is FlowSyncTransportState.Connecting && lanSt !is FlowSyncTransportState.Connected)) {
                    scope.launch {
                        runCatching { lanClient.connect(endpoint) }
                    }
                }
            }
        }
    }

    suspend fun forceSwitchChannel(target: FlowSyncChannelKind) {
        val endpoint = currentEndpoint ?: return
        when (target) {
            FlowSyncChannelKind.LAN -> {
                if (endpoint.host.isNotBlank() && endpoint.port > 0 && wifiAvailableProvider()) {
                    lanClient.connect(endpoint)
                }
            }
            FlowSyncChannelKind.BLE -> {
                connectBle(endpoint, currentBleAddress)
            }
            FlowSyncChannelKind.NONE -> Unit
        }
    }

    fun probeOrReconnectNow() {
        when (_activeChannel.value) {
            FlowSyncChannelKind.LAN -> (lanClient as? FlowSyncClient)?.probeOrReconnectNow()
            FlowSyncChannelKind.BLE -> (bleClient as? FlowSyncBleClient)?.probeOrReconnectNow()
            FlowSyncChannelKind.NONE -> {
                val endpoint = currentEndpoint ?: return
                if (!shouldAutoReconnect) return
                when (transportMode) {
                    FlowSyncTransportMode.LAN_ONLY -> (lanClient as? FlowSyncClient)?.probeOrReconnectNow()
                    FlowSyncTransportMode.BLE_ONLY -> (bleClient as? FlowSyncBleClient)?.probeOrReconnectNow()
                    FlowSyncTransportMode.AUTO -> {
                        if (wifiAvailableProvider() && endpoint.host.isNotBlank() && endpoint.port > 0) {
                            (lanClient as? FlowSyncClient)?.probeOrReconnectNow()
                        } else {
                            (bleClient as? FlowSyncBleClient)?.probeOrReconnectNow()
                        }
                    }
                }
            }
        }
    }

    fun boostBlePriorityIfNeeded(durationMs: Long = 6_000L) {
        if (_activeChannel.value == FlowSyncChannelKind.BLE) {
            (bleClient as? FlowSyncBleClient)?.boostConnectionPriorityTemporarily(durationMs)
        }
    }

    val canUseL2cap: Boolean
        get() = _activeChannel.value == FlowSyncChannelKind.BLE &&
            (bleClient as? FlowSyncBleClient)?.canUseL2cap == true

    suspend fun ensureL2capReady(): Boolean {
        if (_activeChannel.value != FlowSyncChannelKind.BLE) return false
        return (bleClient as? FlowSyncBleClient)?.ensureL2capReady() == true
    }

    suspend fun sendAssetViaL2cap(meta: L2capAssetMeta, rawBytes: ByteArray): Boolean {
        if (_activeChannel.value != FlowSyncChannelKind.BLE) return false
        return (bleClient as? FlowSyncBleClient)?.sendAssetViaL2cap(meta, rawBytes) == true
    }

    fun closeL2capForHandoff() {
        (bleClient as? FlowSyncBleClient)?.closeL2capForHandoff()
    }

    private suspend fun ensureBleConnectStarted(endpoint: FlowSyncEndpoint) {
        if (transportMode == FlowSyncTransportMode.LAN_ONLY || !shouldAutoReconnect) return
        if (bleConnected) return
        val bleSt = bleClient.state.value
        if (bleSt is FlowSyncTransportState.Connecting ||
            bleSt is FlowSyncTransportState.Pairing ||
            bleSt is FlowSyncTransportState.Connected
        ) {
            return
        }
        connectBle(endpoint, currentBleAddress)
    }

    private suspend fun connectBle(endpoint: FlowSyncEndpoint, bleAddress: String?) {
        val ble = bleClient as? FlowSyncBleClient
        if (ble != null) {
            ble.connectWithBleAddress(endpoint, bleAddress)
        } else {
            bleClient.connect(endpoint)
        }
    }

    private fun observeChildEvents(transport: FlowSyncTransport, channel: FlowSyncChannelKind) {
        scope.launch {
            transport.events.collect { event ->
                handleChildEvent(event, channel)
            }
        }
    }

    private suspend fun handleChildEvent(event: FlowSyncTransportEvent, channel: FlowSyncChannelKind) {
        when (event) {
            is FlowSyncTransportEvent.StateChanged -> {
                val st = event.state
                if (channel == FlowSyncChannelKind.LAN &&
                    st is FlowSyncTransportState.Reconnecting &&
                    !wifiAvailableProvider()
                ) {
                    scope.launch {
                        (lanClient as? FlowSyncClient)?.suspendForWifiLoss()
                    }
                }
                if (channel == FlowSyncChannelKind.LAN &&
                    (st is FlowSyncTransportState.Reconnecting || st is FlowSyncTransportState.Failed) &&
                    transportMode == FlowSyncTransportMode.AUTO &&
                    !bleConnected &&
                    shouldAutoReconnect
                ) {
                    val endpoint = currentEndpoint
                    if (endpoint != null) {
                        scope.launch { ensureBleConnectStarted(endpoint) }
                    }
                }
                val isPrimaryForState = (_activeChannel.value == channel) ||
                    (_activeChannel.value == FlowSyncChannelKind.NONE &&
                        ((channel == FlowSyncChannelKind.LAN && transportMode != FlowSyncTransportMode.BLE_ONLY) ||
                            (channel == FlowSyncChannelKind.BLE && (!wifiAvailableProvider() || transportMode == FlowSyncTransportMode.BLE_ONLY))))
                if (isPrimaryForState) {
                    updateState(st)
                }
            }

            is FlowSyncTransportEvent.PeerConnected -> {
                graceDisconnectJob?.cancel()
                graceDisconnectJob = null

                val wasAnyConnected = lanConnected || bleConnected
                if (channel == FlowSyncChannelKind.LAN) {
                    lanConnected = true
                    failoverJob?.cancel()
                    failoverJob = null
                    setActiveChannel(event.peerId, FlowSyncChannelKind.LAN)
                    updateState(FlowSyncTransportState.Connected(event.peerId, event.peerName))

                    if (bleConnected && transportMode == FlowSyncTransportMode.AUTO) {
                        bleCloseAfterUpgradeJob?.cancel()
                        bleCloseAfterUpgradeJob = scope.launch {
                            delay(bleUpgradeCloseDelayMs)
                            if (lanConnected) {
                                bleClient.disconnect("UPGRADED_TO_LAN")
                            }
                        }
                    }
                } else {
                    bleConnected = true
                    (bleClient as? FlowSyncBleClient)?.lastDiscoveredLanPort?.let { port ->
                        if (port > 0) {
                            currentEndpoint = currentEndpoint?.copy(port = port)
                        }
                    }
                    if (!lanConnected) {
                        setActiveChannel(event.peerId, FlowSyncChannelKind.BLE)
                        updateState(FlowSyncTransportState.Connected(event.peerId, event.peerName))
                    }
                }

                if (!wasAnyConnected) {
                    _events.tryEmit(event)
                }
            }

            is FlowSyncTransportEvent.PeerDisconnected -> {
                if (channel == FlowSyncChannelKind.LAN) {
                    lanConnected = false
                    if (bleConnected) {
                        setActiveChannel(event.peerId, FlowSyncChannelKind.BLE)
                        return
                    }
                    if (transportMode == FlowSyncTransportMode.AUTO && shouldAutoReconnect) {
                        val endpoint = currentEndpoint
                        if (endpoint != null) {
                            graceDisconnectJob?.cancel()
                            graceDisconnectJob = scope.launch {
                                ensureBleConnectStarted(endpoint)
                                delay(lanDisconnectGraceMs)
                                if (!lanConnected && !bleConnected) {
                                    setActiveChannel(event.peerId, FlowSyncChannelKind.NONE)
                                    _events.tryEmit(event)
                                }
                            }
                            return
                        }
                    }
                    setActiveChannel(event.peerId, FlowSyncChannelKind.NONE)
                    _events.tryEmit(event)
                } else {
                    bleConnected = false
                    if (lanConnected) {
                        // Suppressed because LAN is already active (seamless upgrade)
                        return
                    }
                    setActiveChannel(event.peerId, FlowSyncChannelKind.NONE)
                    _events.tryEmit(event)
                }
            }

            is FlowSyncTransportEvent.MessageReceived -> {
                if (isDuplicateMsgId(event.envelope.msgId)) return
                _events.tryEmit(event)
            }

            is FlowSyncTransportEvent.RttUpdated -> {
                if (_activeChannel.value == channel || _activeChannel.value == FlowSyncChannelKind.NONE) {
                    _events.tryEmit(event)
                }
            }

            is FlowSyncTransportEvent.PeerPaired -> {
                shouldAutoReconnect = true
                _events.tryEmit(event)
            }

            is FlowSyncTransportEvent.PairingFailed,
            is FlowSyncTransportEvent.AuthenticationRejected,
            is FlowSyncTransportEvent.ActiveChannelChanged,
            is FlowSyncTransportEvent.L2capAssetReceived,
            is FlowSyncTransportEvent.L2capAssetFailed -> {
                _events.tryEmit(event)
            }
        }
    }

    private fun setActiveChannel(peerId: String?, channel: FlowSyncChannelKind) {
        if (_activeChannel.value != channel) {
            _activeChannel.value = channel
            _events.tryEmit(FlowSyncTransportEvent.ActiveChannelChanged(peerId, channel))
        }
    }

    private fun isDuplicateMsgId(msgId: String): Boolean {
        synchronized(lock) {
            if (recentMsgIdSet.contains(msgId)) return true
            recentMsgIdSet.add(msgId)
            recentMsgIdQueue.addLast(msgId)
            if (recentMsgIdQueue.size > MAX_DEDUPE_HISTORY) {
                val evicted = recentMsgIdQueue.removeFirst()
                recentMsgIdSet.remove(evicted)
            }
            return false
        }
    }

    private fun registerWifiCallbackIfNeeded() {
        val cm = connectivityManager ?: return
        if (wifiCallbackRegistered) return
        runCatching {
            val req = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(req, wifiCallback)
            wifiCallbackRegistered = true
        }
    }

    private fun unregisterWifiCallback() {
        val cm = connectivityManager ?: return
        if (!wifiCallbackRegistered) return
        runCatching { cm.unregisterNetworkCallback(wifiCallback) }
        wifiCallbackRegistered = false
    }

    private fun updateState(newState: FlowSyncTransportState) {
        _state.value = newState
        _events.tryEmit(FlowSyncTransportEvent.StateChanged(newState))
    }

    companion object {
        private const val MAX_DEDUPE_HISTORY = 128

        fun isWifiConnected(context: Context): Boolean {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
            val network = cm.activeNetwork ?: return false
            val caps = cm.getNetworkCapabilities(network) ?: return false
            return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
        }
    }
}
