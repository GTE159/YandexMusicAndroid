package com.flow.yandexmusic.sync

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.flow.yandexmusic.data.auth.CurrentUserIdProvider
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
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.inject.Inject
import javax.inject.Singleton

/**
 * OkHttp WebSocket client implementing [FlowSyncTransport] for LAN communication with `flow~` macOS.
 * Handles 6-digit PIN pairing, HMAC-SHA256 challenge-response, close codes 4001/4002,
 * ping/pong RTT measurement, exponential backoff reconnect (`1s->2s->4s->8s->15s`),
 * and immediate reconnect when Wi-Fi becomes available.
 */
@Singleton
class FlowSyncClient @Inject constructor(
    @ApplicationContext private val context: Context?,
    private val keyStore: FlowSyncKeyStore,
    private val userIdProvider: CurrentUserIdProvider
) : FlowSyncTransport {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val wsOkHttpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(10, TimeUnit.SECONDS)
        .pingInterval(0, TimeUnit.SECONDS)
        .build()

    private val _state = MutableStateFlow<FlowSyncTransportState>(FlowSyncTransportState.Stopped)
    override val state: StateFlow<FlowSyncTransportState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<FlowSyncTransportEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<FlowSyncTransportEvent> = _events.asSharedFlow()

    private val lock = Any()
    private val pendingPings = ConcurrentHashMap<String, Long>()

    @Volatile
    private var activeWebSocket: WebSocket? = null

    @Volatile
    private var currentEndpoint: FlowSyncEndpoint? = null

    @Volatile
    private var pendingPairingPin: String? = null

    @Volatile
    private var isAuthenticated: Boolean = false

    @Volatile
    private var shouldAutoReconnect: Boolean = false

    @Volatile
    private var reconnectAttempt: Int = 0

    @Volatile
    private var lastStateRevision: Long = 0L

    private var connectionGeneration: Long = 0L
    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var probeJob: Job? = null
    private var networkCallbackRegistered: Boolean = false
    private var screenReceiverRegistered: Boolean = false
    private var wifiLock: WifiManager.WifiLock? = null
    private val connectivityManager: ConnectivityManager? =
        context?.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager

    private val screenWakeReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val action = intent?.action ?: return
            if (action == Intent.ACTION_SCREEN_ON || action == Intent.ACTION_USER_PRESENT) {
                if (shouldAutoReconnect) {
                    probeOrReconnectNow()
                }
            }
        }
    }

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            val endpoint = currentEndpoint ?: return
            if (!shouldAutoReconnect) return
            if (activeWebSocket != null && isAuthenticated) return
            scope.launch {
                reconnectJob?.cancel()
                reconnectAttempt = 0
                openWebSocketInternal(endpoint, pairingPin = null, skipWifiCheck = true)
            }
        }
    }

    override suspend fun connect(endpoint: FlowSyncEndpoint) {
        synchronized(lock) {
            reconnectJob?.cancel()
            reconnectJob = null
            currentEndpoint = endpoint
            pendingPairingPin = null
            shouldAutoReconnect = true
            reconnectAttempt = 0
            isAuthenticated = false
        }
        registerWifiCallbackIfNeeded()
        registerScreenWakeReceiverIfNeeded()
        acquireWifiLockIfNeeded()
        openWebSocketInternal(endpoint, pairingPin = null)
    }

    fun probeOrReconnectNow() {
        val targetEndpoint: FlowSyncEndpoint?
        val ws: WebSocket?
        val gen: Long
        val authed: Boolean
        val autoReconnect: Boolean
        val currentState = _state.value

        synchronized(lock) {
            targetEndpoint = currentEndpoint
            ws = activeWebSocket
            gen = connectionGeneration
            authed = isAuthenticated
            autoReconnect = shouldAutoReconnect
        }
        val endpoint = targetEndpoint ?: return

        if (ws != null && authed) {
            if (probeJob?.isActive == true) return
            probeJob = scope.launch {
                val pingId = sendPingEnvelope(ws)
                if (pingId == null) {
                    ws.cancel()
                    synchronized(lock) {
                        if (connectionGeneration == gen && autoReconnect) {
                            reconnectJob?.cancel()
                            reconnectJob = null
                            reconnectAttempt = 0
                        }
                    }
                    if (shouldAutoReconnect) {
                        openWebSocketInternal(endpoint, pairingPin = null)
                    }
                    return@launch
                }
                delay(PROBE_PONG_DEADLINE_MS)
                val stillWaiting = pendingPings.containsKey(pingId)
                val sameActiveSocket = synchronized(lock) {
                    connectionGeneration == gen && activeWebSocket === ws && isAuthenticated
                }
                if (stillWaiting && sameActiveSocket && shouldAutoReconnect) {
                    ws.cancel()
                    synchronized(lock) {
                        reconnectJob?.cancel()
                        reconnectJob = null
                        reconnectAttempt = 0
                    }
                    openWebSocketInternal(endpoint, pairingPin = null)
                }
            }
            return
        }

        if (autoReconnect && (
                reconnectJob != null ||
                    currentState is FlowSyncTransportState.Reconnecting ||
                    currentState is FlowSyncTransportState.Failed ||
                    currentState is FlowSyncTransportState.Stopped
                )
        ) {
            synchronized(lock) {
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectAttempt = 0
            }
            openWebSocketInternal(endpoint, pairingPin = null)
        }
    }

    fun updateEndpointAndReconnectIfNeeded(endpoint: FlowSyncEndpoint) {
        val shouldReconnectNow: Boolean
        synchronized(lock) {
            val prev = currentEndpoint
            val hostOrPortChanged = prev == null || prev.host != endpoint.host || prev.port != endpoint.port
            if (!hostOrPortChanged && isAuthenticated) {
                return
            }
            currentEndpoint = endpoint
            shouldReconnectNow = shouldAutoReconnect && (
                hostOrPortChanged ||
                    (!isAuthenticated && (_state.value is FlowSyncTransportState.Reconnecting || _state.value is FlowSyncTransportState.Stopped))
            )
            if (shouldReconnectNow) {
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectAttempt = 0
            }
        }
        if (shouldReconnectNow) {
            openWebSocketInternal(endpoint, pairingPin = null)
        }
    }

    override suspend fun pair(endpoint: FlowSyncEndpoint, pin: String) {
        val cleanPin = pin.trim()
        synchronized(lock) {
            reconnectJob?.cancel()
            reconnectJob = null
            currentEndpoint = endpoint
            pendingPairingPin = cleanPin
            shouldAutoReconnect = false
            reconnectAttempt = 0
            isAuthenticated = false
        }
        updateState(FlowSyncTransportState.Pairing(endpoint.deviceId, endpoint.displayName))
        openWebSocketInternal(endpoint, pairingPin = cleanPin)
    }

    override suspend fun disconnect(reason: String?) {
        val wsToClose: WebSocket?
        val prevPeerId = currentEndpoint?.deviceId
        val wasConnected = isAuthenticated
        synchronized(lock) {
            shouldAutoReconnect = false
            pendingPairingPin = null
            connectionGeneration += 1L
            reconnectJob?.cancel()
            reconnectJob = null
            pingJob?.cancel()
            pingJob = null
            probeJob?.cancel()
            probeJob = null
            pendingPings.clear()
            isAuthenticated = false
            wsToClose = activeWebSocket
            activeWebSocket = null
        }
        unregisterWifiCallback()
        unregisterScreenWakeReceiver()
        releaseWifiLock()
        wsToClose?.close(1000, reason ?: "USER_DISCONNECT")
        updateState(FlowSyncTransportState.Stopped)
        if (wasConnected) {
            _events.tryEmit(FlowSyncTransportEvent.PeerDisconnected(prevPeerId, reason, 1000))
        }
    }

    override suspend fun send(envelope: FlowSyncEnvelope) {
        val ws = activeWebSocket
        if (ws == null) {
            throw IllegalStateException("FlowSync WebSocket is not connected")
        }
        lastStateRevision = maxOf(lastStateRevision, envelope.stateRevision)
        val encoded = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), envelope)
        val ok = ws.send(encoded)
        if (!ok) {
            throw IllegalStateException("Failed to enqueue FlowSync WebSocket message")
        }
    }

    fun updateKnownRevision(revision: Long) {
        lastStateRevision = maxOf(lastStateRevision, revision)
    }

    /**
     * Pauses the LAN WebSocket when Wi-Fi is lost without disabling `shouldAutoReconnect`
     * or unregistering `networkCallback`, so LAN resumes automatically when Wi-Fi returns.
     */
    suspend fun suspendForWifiLoss() {
        val wsToClose: WebSocket?
        val prevPeerId = currentEndpoint?.deviceId
        val wasAuthed: Boolean
        synchronized(lock) {
            connectionGeneration += 1L
            reconnectJob?.cancel()
            reconnectJob = null
            pingJob?.cancel()
            pingJob = null
            probeJob?.cancel()
            probeJob = null
            pendingPings.clear()
            wasAuthed = isAuthenticated
            isAuthenticated = false
            reconnectAttempt = 0
            wsToClose = activeWebSocket
            activeWebSocket = null
        }
        releaseWifiLock()
        wsToClose?.cancel()
        updateState(FlowSyncTransportState.Reconnecting(attempt = 0, reason = "Ожидание Wi-Fi"))
        if (wasAuthed) {
            _events.tryEmit(FlowSyncTransportEvent.PeerDisconnected(prevPeerId, "WIFI_LOST", null))
        }
    }

    private fun openWebSocketInternal(
        endpoint: FlowSyncEndpoint,
        pairingPin: String?,
        skipWifiCheck: Boolean = false
    ) {
        if (pairingPin == null && !skipWifiCheck && context != null && !HybridFlowSyncTransport.isWifiConnected(context)) {
            synchronized(lock) {
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectAttempt = 0
            }
            updateState(FlowSyncTransportState.Reconnecting(attempt = 0, reason = "Ожидание Wi-Fi"))
            return
        }
        if (!isLocalLanAddress(endpoint.host)) {
            val msg = "Отклонено небезопасное подключение вне локальной сети (${endpoint.host})"
            updateState(FlowSyncTransportState.Failed(msg))
            return
        }

        val previousWs: WebSocket?
        val gen: Long
        synchronized(lock) {
            previousWs = activeWebSocket
            activeWebSocket = null
            isAuthenticated = false
            pendingPings.clear()
            connectionGeneration += 1L
            gen = connectionGeneration
        }
        previousWs?.cancel()

        if (pairingPin == null) {
            updateState(FlowSyncTransportState.Connecting)
        }

        val formattedHost = if (endpoint.host.contains(':') && !endpoint.host.startsWith("[")) {
            "[${endpoint.host}]"
        } else {
            endpoint.host
        }
        val url = "ws://$formattedHost:${endpoint.port}/"
        val request = Request.Builder().url(url).build()

        val ws = wsOkHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                synchronized(lock) {
                    if (connectionGeneration != gen) {
                        webSocket.cancel()
                        return
                    }
                    if (activeWebSocket == null) {
                        activeWebSocket = webSocket
                    }
                }
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                synchronized(lock) {
                    if (connectionGeneration != gen) return
                    if (activeWebSocket == null) activeWebSocket = webSocket
                }
                handleRawMessage(webSocket, endpoint, text)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                synchronized(lock) {
                    if (connectionGeneration != gen) return
                    if (activeWebSocket == null) activeWebSocket = webSocket
                }
                handleRawMessage(webSocket, endpoint, bytes.utf8())
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                synchronized(lock) {
                    if (connectionGeneration != gen) return
                }
                handleSocketClosed(endpoint, code, reason)
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                synchronized(lock) {
                    if (connectionGeneration != gen) return
                }
                handleSocketFailure(endpoint, t)
            }
        })

        synchronized(lock) {
            if (connectionGeneration == gen) {
                activeWebSocket = ws
            } else {
                ws.cancel()
            }
        }
    }

    private fun handleRawMessage(webSocket: WebSocket, endpoint: FlowSyncEndpoint, rawJson: String) {
        val envelope = runCatching {
            FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), rawJson)
        }.getOrNull() ?: return

        when (val payload = envelope.payload) {
            is FlowSyncPayload.AuthChallenge -> {
                handleAuthChallenge(webSocket, endpoint, payload.value)
            }

            is FlowSyncPayload.PairConfirm -> {
                handlePairConfirm(webSocket, endpoint, payload.value)
            }

            is FlowSyncPayload.AuthOk -> {
                handleAuthOk(endpoint, payload.value)
            }

            is FlowSyncPayload.Ping -> {
                sendPong(webSocket, envelope.msgId, payload.value.clientTimeMs)
            }

            is FlowSyncPayload.Pong -> {
                val replyTo = envelope.replyTo
                if (replyTo != null) {
                    val sentAt = pendingPings.remove(replyTo)
                    if (sentAt != null) {
                        val rttMs = (SystemClock.elapsedRealtime() - sentAt).coerceAtLeast(0L).toDouble()
                        _events.tryEmit(FlowSyncTransportEvent.RttUpdated(endpoint.deviceId, rttMs))
                    }
                }
            }

            else -> {
                if (isAuthenticated) {
                    _events.tryEmit(FlowSyncTransportEvent.MessageReceived(endpoint.deviceId, envelope))
                }
            }
        }
    }

    private fun handleAuthChallenge(
        webSocket: WebSocket,
        endpoint: FlowSyncEndpoint,
        challenge: AuthChallengePayload
    ) {
        val localDeviceId = keyStore.localDeviceId()
        val localDeviceName = keyStore.localDeviceName()
        val uidHash = FlowSyncCrypto.computeUidHash(userIdProvider.currentUserId())
        val pin = pendingPairingPin

        if (pin != null) {
            val req = PairRequestPayload(
                deviceId = localDeviceId,
                deviceName = localDeviceName,
                uidHash = uidHash,
                macAddress = null,
                pin = pin
            )
            val env = FlowSyncEnvelope.of(
                senderId = localDeviceId,
                stateRevision = lastStateRevision,
                payload = FlowSyncPayload.PairRequest(req)
            )
            webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env))
            return
        }

        val targetPeerId = challenge.serverDeviceId.ifBlank { endpoint.deviceId }
        val peer = keyStore.getPeer(targetPeerId) ?: keyStore.getPeer(endpoint.deviceId)
        val hmac = peer?.let {
            FlowSyncCrypto.computeAuthHMAC(
                sharedSecretBase64 = it.sharedSecret,
                nonce = challenge.nonce,
                deviceId = localDeviceId,
                uidHash = uidHash
            )
        }

        if (hmac == null) {
            shouldAutoReconnect = false
            updateState(FlowSyncTransportState.Failed("Устройство не сопряжено. Выполните подключение по PIN.", FlowSyncConstants.CLOSE_CODE_UNAUTHORIZED))
            _events.tryEmit(FlowSyncTransportEvent.AuthenticationRejected(FlowSyncConstants.CLOSE_CODE_UNAUTHORIZED, "UNKNOWN_PEER"))
            webSocket.close(1000, "UNPAIRED")
            return
        }

        val authResponse = AuthResponsePayload(
            deviceId = localDeviceId,
            deviceName = localDeviceName,
            uidHash = uidHash,
            macAddress = null,
            hmac = hmac
        )
        val env = FlowSyncEnvelope.of(
            senderId = localDeviceId,
            stateRevision = lastStateRevision,
            payload = FlowSyncPayload.AuthResponse(authResponse)
        )
        webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env))
    }

    private fun handlePairConfirm(
        webSocket: WebSocket,
        endpoint: FlowSyncEndpoint,
        confirm: PairConfirmPayload
    ) {
        pendingPairingPin = null
        if (!confirm.accepted || confirm.sharedSecret.isNullOrBlank()) {
            shouldAutoReconnect = false
            val reason = confirm.reason ?: "INVALID_OR_EXPIRED_PIN"
            val closeCode = if (reason == "ACCOUNT_MISMATCH") {
                FlowSyncConstants.CLOSE_CODE_ACCOUNT_MISMATCH
            } else {
                FlowSyncConstants.CLOSE_CODE_UNAUTHORIZED
            }
            updateState(FlowSyncTransportState.Failed(mapAuthErrorReason(reason), closeCode))
            _events.tryEmit(FlowSyncTransportEvent.PairingFailed(reason, closeCode))
            webSocket.close(1000, reason)
            return
        }

        val peerRecord = PairedPeerRecord(
            peerDeviceId = confirm.serverDeviceId ?: endpoint.deviceId,
            peerName = confirm.serverName ?: endpoint.displayName,
            sharedSecret = confirm.sharedSecret,
            peerMacAddress = confirm.serverMacAddress ?: endpoint.macAddress
        )
        keyStore.savePeer(peerRecord)
        currentEndpoint = endpoint.copy(
            deviceId = peerRecord.peerDeviceId,
            displayName = peerRecord.peerName,
            macAddress = peerRecord.peerMacAddress ?: endpoint.macAddress
        )
        shouldAutoReconnect = true
        registerWifiCallbackIfNeeded()
        registerScreenWakeReceiverIfNeeded()
        acquireWifiLockIfNeeded()
        _events.tryEmit(FlowSyncTransportEvent.PeerPaired(peerRecord))
    }

    private fun handleAuthOk(endpoint: FlowSyncEndpoint, authOk: AuthOkPayload) {
        val resolvedEndpoint = currentEndpoint ?: endpoint
        synchronized(lock) {
            isAuthenticated = true
            reconnectAttempt = 0
            shouldAutoReconnect = true
        }
        acquireWifiLockIfNeeded()
        startPingLoop()
        updateState(FlowSyncTransportState.Connected(resolvedEndpoint.deviceId, resolvedEndpoint.displayName))
        _events.tryEmit(
            FlowSyncTransportEvent.PeerConnected(
                peerId = resolvedEndpoint.deviceId,
                peerName = resolvedEndpoint.displayName,
                initialSnapshot = authOk.stateSnapshot,
                capabilities = authOk.capabilities
            )
        )
    }

    private fun handleSocketClosed(endpoint: FlowSyncEndpoint, code: Int, reason: String) {
        val wasAuthed = isAuthenticated
        synchronized(lock) {
            activeWebSocket = null
            isAuthenticated = false
            pingJob?.cancel()
            pingJob = null
            pendingPings.clear()
        }

        if (wasAuthed) {
            _events.tryEmit(FlowSyncTransportEvent.PeerDisconnected(endpoint.deviceId, reason, code))
        }

        val isTransientAuthTimeout = code == FlowSyncConstants.CLOSE_CODE_AUTH_TIMEOUT ||
            (code == FlowSyncConstants.CLOSE_CODE_UNAUTHORIZED && reason == "AUTH_TIMEOUT")

        if (!isTransientAuthTimeout && (
                code == FlowSyncConstants.CLOSE_CODE_UNAUTHORIZED ||
                    code == FlowSyncConstants.CLOSE_CODE_ACCOUNT_MISMATCH
            )
        ) {
            shouldAutoReconnect = false
            pendingPairingPin = null
            val message = if (code == FlowSyncConstants.CLOSE_CODE_ACCOUNT_MISMATCH) {
                "Аккаунт Яндекс Музыки на Mac не совпадает с аккаунтом на телефоне"
            } else {
                "Ошибка авторизации FlowSync ($reason)"
            }
            updateState(FlowSyncTransportState.Failed(message, code))
            _events.tryEmit(FlowSyncTransportEvent.AuthenticationRejected(code, reason))
            return
        }

        if (shouldAutoReconnect) {
            scheduleReconnect(endpoint, reason.ifBlank { "Соединение закрыто" })
        } else if (_state.value !is FlowSyncTransportState.Failed) {
            updateState(FlowSyncTransportState.Stopped)
        }
    }

    private fun handleSocketFailure(endpoint: FlowSyncEndpoint, throwable: Throwable) {
        val wasAuthed = isAuthenticated
        val wasPairing = pendingPairingPin != null
        synchronized(lock) {
            activeWebSocket = null
            isAuthenticated = false
            pingJob?.cancel()
            pingJob = null
            pendingPings.clear()
        }

        if (wasAuthed) {
            _events.tryEmit(FlowSyncTransportEvent.PeerDisconnected(endpoint.deviceId, throwable.message, null))
        }

        if (wasPairing) {
            pendingPairingPin = null
            val msg = throwable.message ?: "Не удалось подключиться к Mac"
            updateState(FlowSyncTransportState.Failed(msg))
            _events.tryEmit(FlowSyncTransportEvent.PairingFailed(msg))
            return
        }

        if (shouldAutoReconnect) {
            scheduleReconnect(endpoint, throwable.message)
        } else {
            updateState(FlowSyncTransportState.Failed(throwable.message ?: "Ошибка сети"))
        }
    }

    private fun scheduleReconnect(endpoint: FlowSyncEndpoint, reason: String?) {
        reconnectJob?.cancel()
        if (context != null && !HybridFlowSyncTransport.isWifiConnected(context)) {
            reconnectJob = null
            reconnectAttempt = 0
            updateState(FlowSyncTransportState.Reconnecting(attempt = 0, reason = "Ожидание Wi-Fi"))
            return
        }
        val attempt = (++reconnectAttempt)
        val delayMs = backoffDelayMs(attempt)
        updateState(FlowSyncTransportState.Reconnecting(attempt = attempt, reason = reason))
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!isActive || !shouldAutoReconnect) return@launch
            val target = currentEndpoint ?: endpoint
            openWebSocketInternal(target, pairingPin = null)
        }
    }

    private fun startPingLoop() {
        pingJob?.cancel()
        pingJob = scope.launch {
            while (isActive && isAuthenticated) {
                val prevElapsed = SystemClock.elapsedRealtime()
                val prevUptime = SystemClock.uptimeMillis()
                delay(PING_INTERVAL_MS)
                if (!isActive || !isAuthenticated) break
                val ws = activeWebSocket ?: break
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowUptime = SystemClock.uptimeMillis()
                val sleptMs = (nowElapsed - prevElapsed) - (nowUptime - prevUptime)

                if (sleptMs > DOZE_SLEEP_THRESHOLD_MS) {
                    // CPU slept during Doze: clear stale timestamps and send a fresh Ping with 6s deadline.
                    pendingPings.clear()
                    val freshId = sendPingEnvelope(ws)
                    if (freshId == null) {
                        ws.cancel()
                        handleSocketFailure(currentEndpoint ?: return@launch, IllegalStateException("FlowSync ping send failed after Doze"))
                        break
                    }
                    delay(POST_DOZE_PONG_DEADLINE_MS)
                    if (!isActive || !isAuthenticated || activeWebSocket !== ws) break
                    if (pendingPings.containsKey(freshId)) {
                        ws.cancel()
                        handleSocketFailure(currentEndpoint ?: return@launch, IllegalStateException("FlowSync ping timeout after Doze"))
                        break
                    }
                    continue
                }

                val oldestUnansweredMs = pendingPings.values.minOrNull()?.let { nowElapsed - it } ?: 0L
                if (oldestUnansweredMs > PING_TIMEOUT_MS) {
                    ws.cancel()
                    handleSocketFailure(currentEndpoint ?: return@launch, IllegalStateException("FlowSync ping timeout"))
                    break
                }
                if (sendPingEnvelope(ws) == null) {
                    ws.cancel()
                    handleSocketFailure(currentEndpoint ?: return@launch, IllegalStateException("FlowSync ping send failed"))
                    break
                }
            }
        }
    }

    private fun sendPingEnvelope(ws: WebSocket): String? {
        val nowElapsed = SystemClock.elapsedRealtime()
        val env = FlowSyncEnvelope.of(
            senderId = keyStore.localDeviceId(),
            stateRevision = lastStateRevision,
            payload = FlowSyncPayload.Ping(PingPayload(System.currentTimeMillis()))
        )
        pendingPings[env.msgId] = nowElapsed
        if (pendingPings.size > 16) {
            val oldest = pendingPings.entries.minByOrNull { it.value }?.key
            if (oldest != null) pendingPings.remove(oldest)
        }
        val encoded = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env)
        return if (ws.send(encoded)) {
            env.msgId
        } else {
            pendingPings.remove(env.msgId)
            null
        }
    }

    private fun sendPong(webSocket: WebSocket, replyToMsgId: String, clientTimeMs: Long) {
        val env = FlowSyncEnvelope.of(
            senderId = keyStore.localDeviceId(),
            stateRevision = lastStateRevision,
            replyTo = replyToMsgId,
            payload = FlowSyncPayload.Pong(
                PongPayload(
                    clientTimeMs = clientTimeMs,
                    serverTimeMs = System.currentTimeMillis()
                )
            )
        )
        webSocket.send(FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env))
    }

    private fun registerWifiCallbackIfNeeded() {
        val cm = connectivityManager ?: return
        if (networkCallbackRegistered) return
        runCatching {
            val request = NetworkRequest.Builder()
                .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .build()
            cm.registerNetworkCallback(request, networkCallback)
            networkCallbackRegistered = true
        }
    }

    private fun unregisterWifiCallback() {
        val cm = connectivityManager ?: return
        if (!networkCallbackRegistered) return
        runCatching {
            cm.unregisterNetworkCallback(networkCallback)
        }
        networkCallbackRegistered = false
    }

    private fun registerScreenWakeReceiverIfNeeded() {
        val appContext = context?.applicationContext ?: return
        if (screenReceiverRegistered) return
        runCatching {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_USER_PRESENT)
            }
            ContextCompat.registerReceiver(
                appContext,
                screenWakeReceiver,
                filter,
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
            screenReceiverRegistered = true
        }
    }

    private fun unregisterScreenWakeReceiver() {
        val appContext = context?.applicationContext ?: return
        if (!screenReceiverRegistered) return
        runCatching {
            appContext.unregisterReceiver(screenWakeReceiver)
        }
        screenReceiverRegistered = false
    }

    private fun acquireWifiLockIfNeeded() {
        val appContext = context?.applicationContext ?: return
        runCatching {
            if (wifiLock == null) {
                val wm = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager ?: return
                val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    WifiManager.WIFI_MODE_FULL_LOW_LATENCY
                } else {
                    @Suppress("DEPRECATION")
                    WifiManager.WIFI_MODE_FULL_HIGH_PERF
                }
                wifiLock = wm.createWifiLock(mode, "FlowSync:LanSocket").apply {
                    setReferenceCounted(false)
                }
            }
            wifiLock?.takeIf { !it.isHeld }?.acquire()
        }
    }

    private fun releaseWifiLock() {
        runCatching {
            wifiLock?.takeIf { it.isHeld }?.release()
        }
    }

    private fun updateState(newState: FlowSyncTransportState) {
        _state.value = newState
        _events.tryEmit(FlowSyncTransportEvent.StateChanged(newState))
    }

    companion object {
        const val PING_INTERVAL_MS = 15_000L
        const val PING_TIMEOUT_MS = 35_000L
        private const val DOZE_SLEEP_THRESHOLD_MS = 3_000L
        private const val POST_DOZE_PONG_DEADLINE_MS = 6_000L
        private const val PROBE_PONG_DEADLINE_MS = 2_500L
        private val BACKOFF_STEPS_MS = longArrayOf(1_000L, 2_000L, 4_000L, 8_000L, 15_000L)

        fun backoffDelayMs(attempt: Int): Long {
            val idx = (attempt - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
            return BACKOFF_STEPS_MS[idx]
        }

        fun isLocalLanAddress(host: String): Boolean {
            val clean = host.trim()
            if (clean.isEmpty()) return false
            if (clean.equals("localhost", ignoreCase = true)) return true
            return runCatching {
                val addr = InetAddress.getByName(clean)
                addr.isSiteLocalAddress || addr.isLinkLocalAddress || addr.isLoopbackAddress
            }.getOrDefault(false)
        }

        private fun mapAuthErrorReason(reason: String): String = when (reason) {
            "ACCOUNT_MISMATCH" -> "Аккаунты Яндекс Музыки на устройствах не совпадают"
            "INVALID_OR_EXPIRED_PIN" -> "Неверный или просроченный PIN-код"
            else -> reason
        }
    }
}
