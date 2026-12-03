package com.flow.yandexmusic.sync

import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.Context
import android.os.Build
import android.os.SystemClock
import com.flow.yandexmusic.data.auth.CurrentUserIdProvider
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android BLE GATT Central client implementing [FlowSyncTransport].
 * Features serialized GATT operations, API 33+ compatibility, RPA rotation recovery,
 * Raw DEFLATE + AES-256-GCM framing, priority TX queue with state_sync coalescing,
 * and Doze-aware 30s heartbeat.
 */
@Singleton
class FlowSyncBleClient @Inject constructor(
    @ApplicationContext private val context: Context,
    private val keyStore: FlowSyncKeyStore,
    private val userIdProvider: CurrentUserIdProvider,
    private val bleDiscoveryManager: BleDiscoveryManager
) : FlowSyncTransport {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _state = MutableStateFlow<FlowSyncTransportState>(FlowSyncTransportState.Stopped)
    override val state: StateFlow<FlowSyncTransportState> = _state.asStateFlow()

    private val _events = MutableSharedFlow<FlowSyncTransportEvent>(
        replay = 0,
        extraBufferCapacity = 64,
        onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    override val events: Flow<FlowSyncTransportEvent> = _events.asSharedFlow()

    private val lock = Any()
    private val gattQueue = BleGattQueue()
    private val reassembler = FlowSyncBleReassembler()
    private val pendingPings = ConcurrentHashMap<String, Long>()
    private val txMsgSeq = AtomicInteger(0)

    private data class OutgoingBleMessage(
        val type: FlowSyncMessageType,
        val stateRevision: Long,
        val hasQueueWindow: Boolean,
        val highPriority: Boolean,
        val data: ByteArray
    )

    private val highPriorityTxQueue = ArrayDeque<OutgoingBleMessage>()
    private val normalPriorityTxQueue = ArrayDeque<OutgoingBleMessage>()

    @Volatile
    private var activeGatt: BluetoothGatt? = null

    @Volatile
    private var rxCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var txCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var infoCharacteristic: BluetoothGattCharacteristic? = null

    @Volatile
    private var negotiatedMtu: Int = 23

    @Volatile
    private var bleCrypto: FlowSyncBleCrypto? = null

    @Volatile
    private var currentEndpoint: FlowSyncEndpoint? = null

    @Volatile
    private var lastKnownBleAddress: String? = null

    val currentBleAddress: String? get() = lastKnownBleAddress

    @Volatile
    private var lastOpenUsedScan: Boolean = false

    private val txWakeSignal = Channel<Unit>(Channel.CONFLATED)

    @Volatile
    var lastDiscoveredLanPort: Int? = null
        private set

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

    @Volatile
    private var lastChallengeNonce: String? = null

    @Volatile
    private var activeBluetoothDevice: BluetoothDevice? = null

    @Volatile
    private var peerL2capPsm: Int = 0

    @Volatile
    private var activePeerSecret: String? = null

    private val l2capClient = FlowSyncBleL2capClient { bleDiscoveryManager.checkBlePermissions() }

    val canUseL2cap: Boolean
        get() = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
            isAuthenticated &&
            peerL2capPsm > 0 &&
            activeBluetoothDevice != null &&
            !activePeerSecret.isNullOrBlank() &&
            !lastChallengeNonce.isNullOrBlank()

    private var connectionGeneration: Long = 0L
    private var txPumpJob: Job? = null
    private var reconnectJob: Job? = null
    private var pingJob: Job? = null
    private var priorityBoostJob: Job? = null
    private var lastConnectWatchdogJob: Job? = null

    override suspend fun connect(endpoint: FlowSyncEndpoint) {
        connectInternal(endpoint, bleAddress = null, pairingPin = null)
    }

    suspend fun connectWithBleAddress(endpoint: FlowSyncEndpoint, bleAddress: String?) {
        connectInternal(endpoint, bleAddress = bleAddress, pairingPin = null)
    }

    override suspend fun pair(endpoint: FlowSyncEndpoint, pin: String) {
        connectInternal(endpoint, bleAddress = null, pairingPin = pin.trim())
    }

    suspend fun pairWithBleAddress(endpoint: FlowSyncEndpoint, pin: String, bleAddress: String?) {
        connectInternal(endpoint, bleAddress = bleAddress, pairingPin = pin.trim())
    }

    private fun connectInternal(endpoint: FlowSyncEndpoint, bleAddress: String?, pairingPin: String?) {
        val isPairing = pairingPin != null
        synchronized(lock) {
            connectionGeneration += 1L
            reconnectJob?.cancel()
            reconnectJob = null
            lastConnectWatchdogJob?.cancel()
            lastConnectWatchdogJob = null
            currentEndpoint = endpoint
            if (!bleAddress.isNullOrBlank()) {
                lastKnownBleAddress = bleAddress
            }
            pendingPairingPin = pairingPin
            shouldAutoReconnect = !isPairing
            reconnectAttempt = 0
            isAuthenticated = false
            clearTxQueuesLocked()
        }
        if (isPairing) {
            updateState(FlowSyncTransportState.Pairing(endpoint.deviceId, endpoint.displayName))
        } else {
            updateState(FlowSyncTransportState.Connecting)
        }
        scope.launch {
            openBleConnection(endpoint, forceScan = bleAddress.isNullOrBlank() && lastKnownBleAddress.isNullOrBlank())
        }
    }

    override suspend fun disconnect(reason: String?) {
        l2capClient.close(reason ?: "BLE_DISCONNECT")
        val gattToClose: BluetoothGatt?
        val prevPeerId = currentEndpoint?.deviceId
        val wasAuthed = isAuthenticated
        synchronized(lock) {
            shouldAutoReconnect = false
            pendingPairingPin = null
            connectionGeneration += 1L
            reconnectJob?.cancel()
            reconnectJob = null
            pingJob?.cancel()
            pingJob = null
            txPumpJob?.cancel()
            txPumpJob = null
            priorityBoostJob?.cancel()
            priorityBoostJob = null
            lastConnectWatchdogJob?.cancel()
            lastConnectWatchdogJob = null
            pendingPings.clear()
            isAuthenticated = false
            bleCrypto = null
            reassembler.reset()
            clearTxQueuesLocked()
            rxCharacteristic = null
            txCharacteristic = null
            infoCharacteristic = null
            gattToClose = activeGatt
            activeGatt = null
        }
        gattQueue.cancelPending()
        closeGattSafely(gattToClose)
        updateState(FlowSyncTransportState.Stopped)
        if (wasAuthed) {
            _events.tryEmit(FlowSyncTransportEvent.PeerDisconnected(prevPeerId, reason, 1000))
        }
    }

    override suspend fun send(envelope: FlowSyncEnvelope) {
        if (!isAuthenticated || activeGatt == null || rxCharacteristic == null) {
            throw IllegalStateException("FlowSync BLE GATT is not connected")
        }
        lastStateRevision = maxOf(lastStateRevision, envelope.stateRevision)
        val jsonBytes = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), envelope).toByteArray(Charsets.UTF_8)
        enqueueOutgoingMessage(
            type = envelope.type,
            stateRevision = envelope.stateRevision,
            hasQueueWindow = (envelope.payload as? FlowSyncPayload.StateSync)?.value?.queueWindow != null,
            highPriority = isHighPriority(envelope.type),
            data = jsonBytes
        )
    }

    fun updateKnownRevision(revision: Long) {
        lastStateRevision = maxOf(lastStateRevision, revision)
    }

    suspend fun ensureL2capReady(): Boolean {
        val device = activeBluetoothDevice ?: return false
        val psm = peerL2capPsm
        val secret = activePeerSecret ?: return false
        val nonce = lastChallengeNonce ?: return false
        val peerId = currentEndpoint?.deviceId.orEmpty()
        if (!canUseL2cap || peerId.isBlank()) return false
        return l2capClient.ensureConnected(
            device = device,
            psm = psm,
            sharedSecret = secret,
            gattNonce = nonce,
            localDeviceId = keyStore.localDeviceId(),
            onAssetReceived = { meta, data ->
                _events.tryEmit(FlowSyncTransportEvent.L2capAssetReceived(peerId, meta, data))
            },
            onAssetError = { requestId, reason ->
                _events.tryEmit(FlowSyncTransportEvent.L2capAssetFailed(peerId, requestId, reason))
            }
        )
    }

    suspend fun sendAssetViaL2cap(meta: L2capAssetMeta, rawBytes: ByteArray): Boolean {
        if (!ensureL2capReady()) return false
        return l2capClient.sendAsset(meta, rawBytes)
    }

    fun closeL2capForHandoff() {
        l2capClient.close("HANDOFF")
    }

    fun probeOrReconnectNow() {
        val endpoint = currentEndpoint ?: return
        if (isAuthenticated && activeGatt != null) {
            scope.launch {
                val pingId = sendPingEnvelope()
                if (pingId == null) {
                    handleBleDisconnected(endpoint, "BLE ping send failed")
                    return@launch
                }
                delay(3_500L)
                if (pendingPings.containsKey(pingId) && isAuthenticated) {
                    handleBleDisconnected(endpoint, "BLE ping probe timeout")
                }
            }
            return
        }
        if (shouldAutoReconnect) {
            synchronized(lock) {
                reconnectJob?.cancel()
                reconnectJob = null
                reconnectAttempt = 0
            }
            scope.launch {
                openBleConnection(endpoint, forceScan = true)
            }
        }
    }

    @SuppressLint("MissingPermission")
    fun boostConnectionPriorityTemporarily(durationMs: Long = 6_000L) {
        val gatt = activeGatt ?: return
        if (!bleDiscoveryManager.checkBlePermissions()) return
        priorityBoostJob?.cancel()
        runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }
        priorityBoostJob = scope.launch {
            delay(durationMs)
            if (activeGatt === gatt && isAuthenticated && bleDiscoveryManager.checkBlePermissions()) {
                runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun openBleConnection(endpoint: FlowSyncEndpoint, forceScan: Boolean) {
        if (!bleDiscoveryManager.isBluetoothReady()) {
            val msg = "Bluetooth выключен или нет разрешений BLE"
            if (shouldAutoReconnect) {
                scheduleReconnect(endpoint, msg)
            } else {
                updateState(FlowSyncTransportState.Failed(msg))
            }
            return
        }

        val gen: Long
        val prevGatt: BluetoothGatt?
        synchronized(lock) {
            prevGatt = activeGatt
            activeGatt = null
            isAuthenticated = false
            bleCrypto = null
            reassembler.reset()
            pendingPings.clear()
            clearTxQueuesLocked()
            rxCharacteristic = null
            txCharacteristic = null
            infoCharacteristic = null
            negotiatedMtu = 23
            connectionGeneration += 1L
            gen = connectionGeneration
        }
        gattQueue.cancelPending()
        closeGattSafely(prevGatt)
        bleDiscoveryManager.stopDiscovery()
        bleDiscoveryManager.awaitInfoReadIdle()
        if (prevGatt != null) {
            delay(200L)
        }

        val uidHash = endpoint.uidHash.ifBlank { FlowSyncCrypto.computeUidHash(userIdProvider.currentUserId()) }
        var targetDevice: BluetoothDevice? = null

        if (!forceScan && !lastKnownBleAddress.isNullOrBlank()) {
            targetDevice = bleDiscoveryManager.getCachedDevice(endpoint.deviceId, lastKnownBleAddress)
                ?: runCatching { bluetoothAdapter?.getRemoteDevice(lastKnownBleAddress) }.getOrNull()
        }
        lastOpenUsedScan = (targetDevice == null)

        if (targetDevice == null) {
            val discovered = bleDiscoveryManager.findPairedMacDevice(
                expectedUidHash = uidHash,
                expectedDeviceId = endpoint.deviceId.takeIf { it.isNotBlank() },
                timeoutMs = 6_000L,
                useCachedFirst = !forceScan
            )
            if (discovered != null) {
                targetDevice = discovered.device
                lastKnownBleAddress = discovered.address
                discovered.info?.lanPort?.let { port ->
                    if (port > 0) lastDiscoveredLanPort = port
                }
            }
        }

        if (synchronized(lock) { connectionGeneration != gen }) return

        if (targetDevice == null) {
            if (pendingPairingPin != null) {
                val msg = "Mac не найден по Bluetooth LE"
                pendingPairingPin = null
                updateState(FlowSyncTransportState.Failed(msg))
                _events.tryEmit(FlowSyncTransportEvent.PairingFailed(msg))
            } else if (shouldAutoReconnect) {
                scheduleReconnect(endpoint, "Mac не найден по BLE")
            } else {
                updateState(FlowSyncTransportState.Failed("Mac не найден по BLE"))
            }
            return
        }

        connectGattToDevice(targetDevice, endpoint, gen, allowServiceRefreshRetry = true)
    }

    @SuppressLint("MissingPermission")
    private fun connectGattToDevice(
        device: BluetoothDevice,
        endpoint: FlowSyncEndpoint,
        gen: Long,
        allowServiceRefreshRetry: Boolean
    ) {
        if (!bleDiscoveryManager.checkBlePermissions()) return

        lastConnectWatchdogJob?.cancel()
        lastConnectWatchdogJob = scope.launch {
            delay(4_500L)
            val stillConnecting = synchronized(lock) {
                connectionGeneration == gen && !isAuthenticated && rxCharacteristic == null
            }
            if (stillConnecting) {
                lastKnownBleAddress = null
                handleBleDisconnected(endpoint, "BLE connect timeout")
            }
        }

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (synchronized(lock) { connectionGeneration != gen }) {
                    closeGattSafely(gatt)
                    return
                }
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    lastConnectWatchdogJob?.cancel()
                    closeGattSafely(gatt)
                    if (status == 133) {
                        lastKnownBleAddress = null
                    }
                    handleBleDisconnected(endpoint, "BLE GATT status=$status")
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    lastConnectWatchdogJob?.cancel()
                    scope.launch {
                        runConnectionSetup(gatt, device, endpoint, gen, allowServiceRefreshRetry)
                    }
                }
            }

            override fun onMtuChanged(gatt: BluetoothGatt, mtu: Int, status: Int) {
                if (status == BluetoothGatt.GATT_SUCCESS && mtu >= 23) {
                    negotiatedMtu = mtu
                }
                gattQueue.completeCurrent(status)
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                gattQueue.completeCurrent(status)
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
                val bytes = @Suppress("DEPRECATION") characteristic.value
                handleCharacteristicRead(characteristic.uuid, status, bytes)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                handleCharacteristicRead(characteristic.uuid, status, value)
            }

            private fun handleCharacteristicRead(uuid: UUID, status: Int, value: ByteArray?) {
                if (status == BluetoothGatt.GATT_SUCCESS &&
                    uuid == UUID.fromString(FlowSyncConstants.BLE_INFO_CHARACTERISTIC_UUID) &&
                    value != null
                ) {
                    val info = runCatching {
                        FlowSyncJson.decodeFromString(FlowSyncBleInfoPayload.serializer(), value.decodeToString())
                    }.getOrNull()
                    if (info != null) {
                        if (info.lanPort > 0) lastDiscoveredLanPort = info.lanPort
                        info.l2capPsm?.let { if (it > 0) peerL2capPsm = it }
                        currentEndpoint = (currentEndpoint ?: endpoint).copy(
                            deviceId = info.id,
                            displayName = info.name,
                            uidHash = info.uidHash.ifBlank { endpoint.uidHash },
                            macAddress = info.mac ?: endpoint.macAddress,
                            port = if (info.lanPort > 0) info.lanPort else endpoint.port
                        )
                    }
                }
                gattQueue.completeCurrent(status)
            }

            override fun onDescriptorWrite(gatt: BluetoothGatt, descriptor: BluetoothGattDescriptor, status: Int) {
                gattQueue.completeCurrent(status)
            }

            override fun onCharacteristicWrite(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                gattQueue.completeCurrent(status)
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
                val bytes = @Suppress("DEPRECATION") characteristic.value ?: return
                handleIncomingChunk(bytes, gen)
            }

            override fun onCharacteristicChanged(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray
            ) {
                handleIncomingChunk(value, gen)
            }
        }

        val gatt = runCatching {
            device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
        }.getOrNull()

        if (gatt == null) {
            lastConnectWatchdogJob?.cancel()
            handleBleDisconnected(endpoint, "connectGatt failed")
            return
        }

        synchronized(lock) {
            if (connectionGeneration == gen) {
                activeGatt = gatt
                activeBluetoothDevice = device
            } else {
                closeGattSafely(gatt)
            }
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun runConnectionSetup(
        gatt: BluetoothGatt,
        device: BluetoothDevice,
        endpoint: FlowSyncEndpoint,
        gen: Long,
        allowServiceRefreshRetry: Boolean
    ) {
        if (!bleDiscoveryManager.checkBlePermissions()) return
        delay(150L)
        if (synchronized(lock) { connectionGeneration != gen }) return

        runCatching { gatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH) }

        val mtuStatus = gattQueue.enqueue {
            runCatching { gatt.requestMtu(517) }.getOrDefault(false)
        }
        if (mtuStatus != BluetoothGatt.GATT_SUCCESS) {
            negotiatedMtu = 23
        }
        if (synchronized(lock) { connectionGeneration != gen }) return

        val discoverStatus = gattQueue.enqueue {
            runCatching { gatt.discoverServices() }.getOrDefault(false)
        }
        if (discoverStatus != BluetoothGatt.GATT_SUCCESS) {
            closeGattSafely(gatt)
            handleBleDisconnected(endpoint, "BLE service discovery failed ($discoverStatus)")
            return
        }

        val service = gatt.getService(UUID.fromString(FlowSyncConstants.BLE_SERVICE_UUID))
        val rx = service?.getCharacteristic(UUID.fromString(FlowSyncConstants.BLE_RX_CHARACTERISTIC_UUID))
        val tx = service?.getCharacteristic(UUID.fromString(FlowSyncConstants.BLE_TX_CHARACTERISTIC_UUID))
        val info = service?.getCharacteristic(UUID.fromString(FlowSyncConstants.BLE_INFO_CHARACTERISTIC_UUID))

        if (service == null || rx == null || tx == null) {
            if (allowServiceRefreshRetry) {
                refreshGattCache(gatt)
                closeGattSafely(gatt)
                delay(600L)
                if (synchronized(lock) { connectionGeneration == gen }) {
                    connectGattToDevice(device, endpoint, gen, allowServiceRefreshRetry = false)
                }
                return
            }
            closeGattSafely(gatt)
            handleBleDisconnected(endpoint, "FlowSync BLE GATT service not found")
            return
        }

        rxCharacteristic = rx
        txCharacteristic = tx
        infoCharacteristic = info

        if (info != null) {
            gattQueue.enqueue {
                runCatching { gatt.readCharacteristic(info) }.getOrDefault(false)
            }
        }
        if (synchronized(lock) { connectionGeneration != gen }) return

        runCatching { gatt.setCharacteristicNotification(tx, true) }
        val cccd = tx.getDescriptor(UUID.fromString(FlowSyncConstants.BLE_CCCD_UUID))
        if (cccd != null) {
            val cccdStatus = gattQueue.enqueue {
                writeDescriptorCompat(gatt, cccd, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE)
            }
            if (cccdStatus != BluetoothGatt.GATT_SUCCESS) {
                closeGattSafely(gatt)
                handleBleDisconnected(endpoint, "BLE CCCD subscribe failed ($cccdStatus)")
                return
            }
        }

        startTxPump(gen)
    }

    private fun handleIncomingChunk(chunk: ByteArray, gen: Long) {
        if (synchronized(lock) { connectionGeneration != gen }) return
        val crypto = if (isAuthenticated) bleCrypto else null
        val jsonBytes = runCatching { reassembler.feed(chunk, crypto) }.getOrElse {
            handleBleDisconnected(currentEndpoint ?: return, "BLE decode/decrypt error")
            return
        } ?: return

        val envelope = runCatching {
            FlowSyncJson.decodeFromString(FlowSyncEnvelope.serializer(), jsonBytes.decodeToString())
        }.getOrNull() ?: return

        val endpoint = currentEndpoint ?: return

        when (val payload = envelope.payload) {
            is FlowSyncPayload.AuthChallenge -> handleAuthChallenge(endpoint, payload.value)
            is FlowSyncPayload.PairConfirm -> handlePairConfirm(endpoint, payload.value)
            is FlowSyncPayload.AuthOk -> handleAuthOk(endpoint, payload.value)
            is FlowSyncPayload.Ping -> sendPong(envelope.msgId, payload.value.clientTimeMs)
            is FlowSyncPayload.Pong -> {
                val replyTo = envelope.replyTo ?: return
                val sentAt = pendingPings.remove(replyTo) ?: return
                val rttMs = (SystemClock.elapsedRealtime() - sentAt).coerceAtLeast(0L).toDouble()
                _events.tryEmit(FlowSyncTransportEvent.RttUpdated(endpoint.deviceId, rttMs))
            }
            else -> {
                if (isAuthenticated) {
                    _events.tryEmit(FlowSyncTransportEvent.MessageReceived(endpoint.deviceId, envelope))
                }
            }
        }
    }

    private fun handleAuthChallenge(endpoint: FlowSyncEndpoint, challenge: AuthChallengePayload) {
        lastChallengeNonce = challenge.nonce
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
            enqueueEnvelopePreAuth(env)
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
            scope.launch { disconnect("UNPAIRED") }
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
        enqueueEnvelopePreAuth(env)
    }

    private fun handlePairConfirm(endpoint: FlowSyncEndpoint, confirm: PairConfirmPayload) {
        pendingPairingPin = null
        if (!confirm.accepted || confirm.sharedSecret.isNullOrBlank()) {
            shouldAutoReconnect = false
            val reason = confirm.reason ?: "INVALID_OR_EXPIRED_PIN"
            val closeCode = if (reason == "ACCOUNT_MISMATCH") {
                FlowSyncConstants.CLOSE_CODE_ACCOUNT_MISMATCH
            } else {
                FlowSyncConstants.CLOSE_CODE_UNAUTHORIZED
            }
            updateState(FlowSyncTransportState.Failed(reason, closeCode))
            _events.tryEmit(FlowSyncTransportEvent.PairingFailed(reason, closeCode))
            scope.launch { disconnect(reason) }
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
        _events.tryEmit(FlowSyncTransportEvent.PeerPaired(peerRecord))
    }

    @SuppressLint("MissingPermission")
    private fun handleAuthOk(endpoint: FlowSyncEndpoint, authOk: AuthOkPayload) {
        val resolvedEndpoint = currentEndpoint ?: endpoint
        val nonce = lastChallengeNonce.orEmpty()
        val peer = keyStore.getPeer(resolvedEndpoint.deviceId)
        val crypto = if (peer != null && nonce.isNotEmpty()) {
            runCatching { FlowSyncBleCrypto(peer.sharedSecret, nonce, isServer = false) }.getOrNull()
        } else {
            null
        }

        authOk.capabilities.bleL2capPsm?.let { if (it > 0) peerL2capPsm = it }
        synchronized(lock) {
            bleCrypto = crypto
            activePeerSecret = peer?.sharedSecret
            isAuthenticated = true
            reconnectAttempt = 0
            shouldAutoReconnect = true
        }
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

        val gatt = activeGatt
        scope.launch {
            delay(3_000L)
            if (activeGatt === gatt && isAuthenticated && bleDiscoveryManager.checkBlePermissions()) {
                runCatching { gatt?.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_BALANCED) }
            }
        }
    }

    private fun handleBleDisconnected(endpoint: FlowSyncEndpoint, reason: String) {
        l2capClient.close(reason)
        activeBluetoothDevice = null
        peerL2capPsm = 0
        activePeerSecret = null
        val wasAuthed = isAuthenticated
        val wasPairing = pendingPairingPin != null
        l2capClient.close(reason ?: "BLE_DISCONNECT")
        val gattToClose: BluetoothGatt?
        synchronized(lock) {
            gattToClose = activeGatt
            activeGatt = null
            rxCharacteristic = null
            txCharacteristic = null
            infoCharacteristic = null
            isAuthenticated = false
            bleCrypto = null
            reassembler.reset()
            pingJob?.cancel()
            pingJob = null
            txPumpJob?.cancel()
            txPumpJob = null
            priorityBoostJob?.cancel()
            priorityBoostJob = null
            lastConnectWatchdogJob?.cancel()
            lastConnectWatchdogJob = null
            pendingPings.clear()
            clearTxQueuesLocked()
        }
        gattQueue.cancelPending()
        closeGattSafely(gattToClose)

        if (wasAuthed) {
            _events.tryEmit(FlowSyncTransportEvent.PeerDisconnected(endpoint.deviceId, reason, null))
        }

        if (wasPairing) {
            pendingPairingPin = null
            updateState(FlowSyncTransportState.Failed(reason))
            _events.tryEmit(FlowSyncTransportEvent.PairingFailed(reason))
            return
        }

        if (shouldAutoReconnect) {
            if (!wasAuthed && !lastOpenUsedScan) {
                lastOpenUsedScan = true
                reconnectJob?.cancel()
                updateState(FlowSyncTransportState.Reconnecting(attempt = 1, reason = reason))
                reconnectJob = scope.launch {
                    delay(300L)
                    if (!isActive || !shouldAutoReconnect) return@launch
                    openBleConnection(currentEndpoint ?: endpoint, forceScan = true)
                }
            } else {
                scheduleReconnect(endpoint, reason)
            }
        } else if (_state.value !is FlowSyncTransportState.Failed) {
            updateState(FlowSyncTransportState.Stopped)
        }
    }

    private fun scheduleReconnect(endpoint: FlowSyncEndpoint, reason: String?) {
        reconnectJob?.cancel()
        val attempt = ++reconnectAttempt
        val delayMs = backoffDelayMs(attempt)
        updateState(FlowSyncTransportState.Reconnecting(attempt = attempt, reason = reason))
        reconnectJob = scope.launch {
            delay(delayMs)
            if (!isActive || !shouldAutoReconnect) return@launch
            val target = currentEndpoint ?: endpoint
            // From attempt 2+ (or if address cleared on 133/timeout), force fresh RPA scan
            openBleConnection(target, forceScan = attempt >= 2 || lastKnownBleAddress.isNullOrBlank())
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
                val nowElapsed = SystemClock.elapsedRealtime()
                val nowUptime = SystemClock.uptimeMillis()
                val sleptMs = (nowElapsed - prevElapsed) - (nowUptime - prevUptime)

                if (sleptMs > DOZE_SLEEP_THRESHOLD_MS) {
                    pendingPings.clear()
                    val freshId = sendPingEnvelope()
                    if (freshId == null) {
                        handleBleDisconnected(currentEndpoint ?: return@launch, "BLE ping send failed after Doze")
                        break
                    }
                    delay(POST_DOZE_PONG_DEADLINE_MS)
                    if (!isActive || !isAuthenticated) break
                    if (pendingPings.containsKey(freshId)) {
                        handleBleDisconnected(currentEndpoint ?: return@launch, "BLE ping timeout after Doze")
                        break
                    }
                    continue
                }

                val oldestUnansweredMs = pendingPings.values.minOrNull()?.let { nowElapsed - it } ?: 0L
                if (oldestUnansweredMs > PING_TIMEOUT_MS) {
                    handleBleDisconnected(currentEndpoint ?: return@launch, "BLE ping timeout")
                    break
                }
                if (sendPingEnvelope() == null) {
                    handleBleDisconnected(currentEndpoint ?: return@launch, "BLE ping send failed")
                    break
                }
            }
        }
    }

    private fun sendPingEnvelope(): String? {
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
        val bytes = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env).toByteArray(Charsets.UTF_8)
        enqueueOutgoingMessage(
            type = FlowSyncMessageType.PING,
            stateRevision = env.stateRevision,
            hasQueueWindow = false,
            highPriority = true,
            data = bytes
        )
        return env.msgId
    }

    private fun sendPong(replyToMsgId: String, clientTimeMs: Long) {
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
        val bytes = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), env).toByteArray(Charsets.UTF_8)
        enqueueOutgoingMessage(
            type = FlowSyncMessageType.PONG,
            stateRevision = env.stateRevision,
            hasQueueWindow = false,
            highPriority = true,
            data = bytes
        )
    }

    private fun enqueueEnvelopePreAuth(envelope: FlowSyncEnvelope) {
        val bytes = FlowSyncJson.encodeToString(FlowSyncEnvelope.serializer(), envelope).toByteArray(Charsets.UTF_8)
        enqueueOutgoingMessage(
            type = envelope.type,
            stateRevision = envelope.stateRevision,
            hasQueueWindow = false,
            highPriority = true,
            data = bytes
        )
    }

    private fun enqueueOutgoingMessage(
        type: FlowSyncMessageType,
        stateRevision: Long,
        hasQueueWindow: Boolean,
        highPriority: Boolean,
        data: ByteArray
    ) {
        val msg = OutgoingBleMessage(
            type = type,
            stateRevision = stateRevision,
            hasQueueWindow = hasQueueWindow,
            highPriority = highPriority,
            data = data
        )
        synchronized(lock) {
            if (highPriority) {
                highPriorityTxQueue.addLast(msg)
            } else {
                if (type == FlowSyncMessageType.STATE_SYNC) {
                    val idx = normalPriorityTxQueue.indexOfFirst {
                        it.type == FlowSyncMessageType.STATE_SYNC &&
                            it.stateRevision <= stateRevision &&
                            !(it.hasQueueWindow && !hasQueueWindow)
                    }
                    if (idx >= 0) {
                        normalPriorityTxQueue[idx] = msg
                        return@synchronized
                    }
                }
                normalPriorityTxQueue.addLast(msg)
            }
        }
        txWakeSignal.trySend(Unit)
    }

    private fun clearTxQueuesLocked() {
        highPriorityTxQueue.clear()
        normalPriorityTxQueue.clear()
    }

    private fun startTxPump(gen: Long) {
        txPumpJob?.cancel()
        txPumpJob = scope.launch {
            while (isActive && synchronized(lock) { connectionGeneration == gen }) {
                val nextMsg: OutgoingBleMessage? = synchronized(lock) {
                    if (highPriorityTxQueue.isNotEmpty()) {
                        highPriorityTxQueue.removeFirst()
                    } else if (normalPriorityTxQueue.isNotEmpty()) {
                        normalPriorityTxQueue.removeFirst()
                    } else {
                        null
                    }
                }
                if (nextMsg == null) {
                    txWakeSignal.receive()
                    continue
                }

                val gatt = activeGatt ?: break
                val rx = rxCharacteristic ?: break
                val crypto = if (isAuthenticated) bleCrypto else null
                val chunks = runCatching {
                    FlowSyncBleFraming.encode(
                        envelopeData = nextMsg.data,
                        highPriority = nextMsg.highPriority,
                        msgSeq = txMsgSeq.incrementAndGet() and 0xFFFF,
                        negotiatedMtu = negotiatedMtu,
                        crypto = crypto
                    )
                }.getOrNull() ?: continue

                for (chunk in chunks) {
                    if (synchronized(lock) { connectionGeneration != gen }) break
                    val status = gattQueue.enqueue {
                        writeCharacteristicCompat(gatt, rx, chunk)
                    }
                    if (status != BluetoothGatt.GATT_SUCCESS) {
                        handleBleDisconnected(currentEndpoint ?: break, "BLE write failed ($status)")
                        return@launch
                    }
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeCharacteristicCompat(
        gatt: BluetoothGatt,
        characteristic: BluetoothGattCharacteristic,
        value: ByteArray
    ): Boolean {
        if (!bleDiscoveryManager.checkBlePermissions()) return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeCharacteristic(characteristic, value, BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT) ==
                    BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                characteristic.value = value
                @Suppress("DEPRECATION")
                characteristic.writeType = BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT
                @Suppress("DEPRECATION")
                gatt.writeCharacteristic(characteristic)
            }
        }.getOrDefault(false)
    }

    @SuppressLint("MissingPermission")
    private fun writeDescriptorCompat(
        gatt: BluetoothGatt,
        descriptor: BluetoothGattDescriptor,
        value: ByteArray
    ): Boolean {
        if (!bleDiscoveryManager.checkBlePermissions()) return false
        return runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                gatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS
            } else {
                @Suppress("DEPRECATION")
                descriptor.value = value
                @Suppress("DEPRECATION")
                gatt.writeDescriptor(descriptor)
            }
        }.getOrDefault(false)
    }

    private fun refreshGattCache(gatt: BluetoothGatt) {
        runCatching {
            val refreshMethod = BluetoothGatt::class.java.getMethod("refresh")
            refreshMethod.invoke(gatt)
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGattSafely(gatt: BluetoothGatt?) {
        if (gatt == null) return
        runCatching {
            if (bleDiscoveryManager.checkBlePermissions()) {
                gatt.disconnect()
            }
        }
        runCatching { gatt.close() }
    }

    private fun updateState(newState: FlowSyncTransportState) {
        _state.value = newState
        _events.tryEmit(FlowSyncTransportEvent.StateChanged(newState))
    }

    private class BleGattQueue {
        private val mutex = Mutex()
        private val opLock = Any()
        private var pendingDeferred: CompletableDeferred<Int>? = null

        suspend fun enqueue(timeoutMs: Long = 3_000L, initiate: () -> Boolean): Int = mutex.withLock {
            val deferred = CompletableDeferred<Int>()
            synchronized(opLock) {
                pendingDeferred = deferred
            }
            val started = runCatching { initiate() }.getOrDefault(false)
            if (!started) {
                synchronized(opLock) {
                    if (pendingDeferred === deferred) pendingDeferred = null
                }
                return@withLock BluetoothGatt.GATT_FAILURE
            }
            val result = withTimeoutOrNull(timeoutMs) { deferred.await() }
            synchronized(opLock) {
                if (pendingDeferred === deferred) pendingDeferred = null
            }
            result ?: BluetoothGatt.GATT_FAILURE
        }

        fun completeCurrent(status: Int) {
            val deferred = synchronized(opLock) {
                val d = pendingDeferred
                pendingDeferred = null
                d
            }
            deferred?.complete(status)
        }

        fun cancelPending() {
            val deferred = synchronized(opLock) {
                val d = pendingDeferred
                pendingDeferred = null
                d
            }
            deferred?.complete(BluetoothGatt.GATT_FAILURE)
        }
    }

    companion object {
        const val PING_INTERVAL_MS = 30_000L
        const val PING_TIMEOUT_MS = 65_000L
        private const val DOZE_SLEEP_THRESHOLD_MS = 3_000L
        private const val POST_DOZE_PONG_DEADLINE_MS = 6_000L
        private val BACKOFF_STEPS_MS = longArrayOf(1_500L, 3_000L, 6_000L, 12_000L, 20_000L)

        fun backoffDelayMs(attempt: Int): Long {
            val idx = (attempt - 1).coerceIn(0, BACKOFF_STEPS_MS.lastIndex)
            return BACKOFF_STEPS_MS[idx]
        }

        internal fun isHighPriority(type: FlowSyncMessageType): Boolean = when (type) {
            FlowSyncMessageType.COMMAND,
            FlowSyncMessageType.ACK,
            FlowSyncMessageType.HANDOFF_PREPARE,
            FlowSyncMessageType.HANDOFF_READY,
            FlowSyncMessageType.HANDOFF_COMMIT,
            FlowSyncMessageType.HANDOFF_ABORT,
            FlowSyncMessageType.PING,
            FlowSyncMessageType.PONG,
            FlowSyncMessageType.AUTH_CHALLENGE,
            FlowSyncMessageType.AUTH_RESPONSE,
            FlowSyncMessageType.AUTH_OK,
            FlowSyncMessageType.PAIR_REQUEST,
            FlowSyncMessageType.PAIR_CONFIRM,
            FlowSyncMessageType.ERROR -> true
            FlowSyncMessageType.STATE_SYNC,
            FlowSyncMessageType.SAVED_WAVES_SYNC,
            FlowSyncMessageType.AUDIO_POOL_SYNC,
            FlowSyncMessageType.ASSET_REQUEST,
            FlowSyncMessageType.ASSET_RESPONSE -> false
        }
    }
}
