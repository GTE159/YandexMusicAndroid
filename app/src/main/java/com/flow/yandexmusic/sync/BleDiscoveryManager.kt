package com.flow.yandexmusic.sync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.ParcelUuid
import androidx.core.content.ContextCompat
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
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class FlowSyncBleInfoPayload(
    val v: Int = 2,
    val id: String,
    val name: String,
    val uidHash: String = "",
    val mac: String? = null,
    val lanPort: Int = 47821,
    val l2capPsm: Int? = null
)

data class DiscoveredBleDevice(
    val device: BluetoothDevice,
    val address: String,
    val advName: String?,
    val info: FlowSyncBleInfoPayload?
)

/**
 * Discovers FlowSync v2 macOS peripherals via BLE GATT Service UUID (`F1050001-...`),
 * handles macOS 15-minute RPA rotation via targeted scans, and reads `bleInfoCharacteristicUUID`
 * for pairing-screen discovery without Wi-Fi.
 */
@Singleton
class BleDiscoveryManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val bluetoothAdapter: BluetoothAdapter? get() = bluetoothManager?.adapter

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<DiscoveredFlowSyncPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DiscoveredFlowSyncPeer>> = _discoveredPeers.asStateFlow()

    private val _hasBlePermissions = MutableStateFlow(checkBlePermissions())
    val hasBlePermissions: StateFlow<Boolean> = _hasBlePermissions.asStateFlow()

    private val peersByDeviceId = ConcurrentHashMap<String, DiscoveredFlowSyncPeer>()
    private val devicesByDeviceId = ConcurrentHashMap<String, BluetoothDevice>()
    private val devicesByAddress = ConcurrentHashMap<String, BluetoothDevice>()
    private val inspectedAddresses = ConcurrentHashMap<String, Long>()
    private val infoReadMutex = Mutex()

    @Volatile
    private var localUidHash: String = ""

    private var activeScanCallback: ScanCallback? = null
    private var autoStopJob: Job? = null

    fun refreshPermissionStatus(): Boolean {
        val granted = checkBlePermissions()
        _hasBlePermissions.value = granted
        return granted
    }

    fun checkBlePermissions(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_SCAN) ==
                PackageManager.PERMISSION_GRANTED &&
                ContextCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) ==
                PackageManager.PERMISSION_GRANTED
        } else {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        }
    }

    fun isBluetoothReady(): Boolean {
        if (!refreshPermissionStatus()) return false
        return runCatching { bluetoothAdapter?.isEnabled == true }.getOrDefault(false)
    }

    fun updateLocalUid(ownerUid: String?) {
        localUidHash = FlowSyncCrypto.computeUidHash(ownerUid)
        recomputeAccountMatches()
    }

    @SuppressLint("MissingPermission")
    fun startDiscovery(ownerUid: String? = null, autoStopAfterMs: Long = DEFAULT_SCAN_TIMEOUT_MS) {
        if (ownerUid != null) {
            localUidHash = FlowSyncCrypto.computeUidHash(ownerUid)
        }
        if (!isBluetoothReady()) {
            _isDiscovering.value = false
            return
        }
        val scanner = runCatching { bluetoothAdapter?.bluetoothLeScanner }.getOrNull() ?: return
        if (activeScanCallback != null) {
            scheduleAutoStop(autoStopAfterMs)
            return
        }

        val serviceFilter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(FlowSyncConstants.BLE_SERVICE_UUID)))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val callback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                handleScanResult(result)
            }

            override fun onBatchScanResults(results: MutableList<ScanResult>) {
                results.forEach(::handleScanResult)
            }

            override fun onScanFailed(errorCode: Int) {
                activeScanCallback = null
                _isDiscovering.value = false
            }
        }

        activeScanCallback = callback
        runCatching {
            scanner.startScan(listOf(serviceFilter), settings, callback)
            _isDiscovering.value = true
            scheduleAutoStop(autoStopAfterMs)
        }.onFailure {
            activeScanCallback = null
            _isDiscovering.value = false
        }
    }

    @SuppressLint("MissingPermission")
    fun stopDiscovery() {
        autoStopJob?.cancel()
        autoStopJob = null
        val cb = activeScanCallback ?: run {
            _isDiscovering.value = false
            return
        }
        activeScanCallback = null
        _isDiscovering.value = false
        if (!checkBlePermissions()) return
        runCatching {
            bluetoothAdapter?.bluetoothLeScanner?.stopScan(cb)
        }
    }

    fun clearDiscovered() {
        peersByDeviceId.clear()
        devicesByDeviceId.clear()
        devicesByAddress.clear()
        inspectedAddresses.clear()
        _discoveredPeers.value = emptyList()
    }

    /**
     * Waits until any in-flight `readBleInfoOnce` GATT inspection finishes closing,
     * avoiding concurrent `connectGatt` collisions (GATT_ERROR 133).
     */
    suspend fun awaitInfoReadIdle() {
        infoReadMutex.withLock { }
    }

    fun getCachedDevice(deviceId: String? = null, bleAddress: String? = null): BluetoothDevice? {
        if (!deviceId.isNullOrBlank()) {
            devicesByDeviceId[deviceId]?.let { return it }
        }
        if (!bleAddress.isNullOrBlank()) {
            devicesByAddress[bleAddress]?.let { return it }
        }
        return null
    }

    /**
     * Targeted scan to resolve a paired Mac's current RPA address when reconnecting over BLE.
     */
    @SuppressLint("MissingPermission")
    suspend fun findPairedMacDevice(
        expectedUidHash: String,
        expectedDeviceId: String? = null,
        timeoutMs: Long = 6_000L,
        allowFastPrefixMatch: Boolean = true,
        useCachedFirst: Boolean = true
    ): DiscoveredBleDevice? {
        if (!isBluetoothReady()) return null
        // Stop continuous UI discovery first so Android doesn't reject/throttle dual identical scans
        // or open concurrent `readBleInfoOnce` GATT connections to the Mac.
        stopDiscovery()
        awaitInfoReadIdle()

        if (useCachedFirst && !expectedDeviceId.isNullOrBlank()) {
            val cachedPeer = peersByDeviceId[expectedDeviceId]
            val cachedDevice = devicesByDeviceId[expectedDeviceId]
            val ageMs = cachedPeer?.let { System.currentTimeMillis() - it.lastSeenAtMs } ?: Long.MAX_VALUE
            if (cachedPeer != null && cachedDevice != null && ageMs < 30_000L) {
                return DiscoveredBleDevice(cachedDevice, cachedPeer.bleAddress ?: cachedDevice.address, cachedPeer.displayName, null)
            }
        }

        val scanner = runCatching { bluetoothAdapter?.bluetoothLeScanner }.getOrNull() ?: return null
        val expectedPrefix = expectedUidHash.trim().lowercase().take(6)
        val resultDeferred = CompletableDeferred<DiscoveredBleDevice?>()

        val serviceFilter = ScanFilter.Builder()
            .setServiceUuid(ParcelUuid(UUID.fromString(FlowSyncConstants.BLE_SERVICE_UUID)))
            .build()
        val settings = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .build()

        val seenAddresses = ConcurrentHashMap.newKeySet<String>()
        val scanCallback = object : ScanCallback() {
            override fun onScanResult(callbackType: Int, result: ScanResult) {
                if (resultDeferred.isCompleted) return
                val device = result.device ?: return
                val address = device.address ?: return
                if (!seenAddresses.add(address)) return

                val advName = runCatching { result.scanRecord?.deviceName ?: device.name }.getOrNull()
                val namePrefix = parseFlwPrefix(advName)
                if (namePrefix != null && !flwPrefixMatches(namePrefix, expectedUidHash)) {
                    return
                }

                if (namePrefix != null && flwPrefixMatches(namePrefix, expectedUidHash) && allowFastPrefixMatch) {
                    resultDeferred.complete(DiscoveredBleDevice(device, address, advName, null))
                    return
                }

                scope.launch {
                    val info = readBleInfoOnce(device)
                    if (info != null) {
                        val idMatch = expectedDeviceId.isNullOrBlank() || info.id == expectedDeviceId
                        val uidMatch = expectedPrefix.isEmpty() || info.uidHash.lowercase().startsWith(expectedPrefix)
                        if (idMatch && uidMatch) {
                            resultDeferred.complete(DiscoveredBleDevice(device, address, advName, info))
                        }
                    } else if (namePrefix != null && flwPrefixMatches(namePrefix, expectedUidHash)) {
                        resultDeferred.complete(DiscoveredBleDevice(device, address, advName, null))
                    }
                }
            }

            override fun onScanFailed(errorCode: Int) {
                if (!resultDeferred.isCompleted) {
                    resultDeferred.complete(null)
                }
            }
        }

        val started = runCatching {
            scanner.startScan(listOf(serviceFilter), settings, scanCallback)
            true
        }.getOrDefault(false)
        if (!started) return null

        return try {
            withTimeoutOrNull(timeoutMs) {
                resultDeferred.await()
            }
        } finally {
            runCatching {
                if (checkBlePermissions()) {
                    scanner.stopScan(scanCallback)
                }
            }
        }
    }

    @SuppressLint("MissingPermission")
    private fun handleScanResult(result: ScanResult) {
        val device = result.device ?: return
        val address = device.address ?: return
        devicesByAddress[address] = device
        val advName = runCatching { result.scanRecord?.deviceName ?: device.name }.getOrNull()
        val advPrefix = parseFlwPrefix(advName)

        if (advPrefix != null && !flwPrefixMatches(advPrefix, localUidHash)) {
            return
        }

        val now = System.currentTimeMillis()
        val lastInspected = inspectedAddresses[address] ?: 0L
        if (now - lastInspected < 10_000L) return
        inspectedAddresses[address] = now

        scope.launch {
            val info = readBleInfoOnce(device) ?: return@launch
            val (matches, mismatch) = MdnsDiscoveryManager.evaluateAccountMatch(info.uidHash, localUidHash)
            val peer = DiscoveredFlowSyncPeer(
                serviceName = "ble:${info.id}",
                deviceId = info.id,
                displayName = info.name,
                platform = "macos",
                host = "",
                port = info.lanPort,
                uidHash = info.uidHash,
                macAddress = info.mac,
                protocolVersion = info.v,
                matchesAccount = matches,
                accountMismatch = mismatch,
                lastSeenAtMs = System.currentTimeMillis(),
                availableViaLan = false,
                availableViaBle = true,
                bleAddress = address
            )
            devicesByDeviceId[info.id] = device
            devicesByAddress[address] = device
            peersByDeviceId[info.id] = peer
            publishPeers()
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun readBleInfoOnce(device: BluetoothDevice): FlowSyncBleInfoPayload? = infoReadMutex.withLock {
        if (!isBluetoothReady()) return@withLock null
        val deferred = CompletableDeferred<FlowSyncBleInfoPayload?>()
        var gattRef: BluetoothGatt? = null

        val callback = object : BluetoothGattCallback() {
            override fun onConnectionStateChange(gatt: BluetoothGatt, status: Int, newState: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS || newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (!deferred.isCompleted) deferred.complete(null)
                    return
                }
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    scope.launch {
                        delay(120L)
                        runCatching { gatt.discoverServices() }.onFailure {
                            if (!deferred.isCompleted) deferred.complete(null)
                        }
                    }
                }
            }

            override fun onServicesDiscovered(gatt: BluetoothGatt, status: Int) {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    if (!deferred.isCompleted) deferred.complete(null)
                    return
                }
                val service = gatt.getService(UUID.fromString(FlowSyncConstants.BLE_SERVICE_UUID))
                val infoChar = service?.getCharacteristic(UUID.fromString(FlowSyncConstants.BLE_INFO_CHARACTERISTIC_UUID))
                if (infoChar == null) {
                    if (!deferred.isCompleted) deferred.complete(null)
                    return
                }
                val ok = runCatching { gatt.readCharacteristic(infoChar) }.getOrDefault(false)
                if (!ok && !deferred.isCompleted) {
                    deferred.complete(null)
                }
            }

            @Deprecated("Deprecated in API 33")
            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                status: Int
            ) {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) return
                val bytes = @Suppress("DEPRECATION") characteristic.value
                handleInfoRead(characteristic.uuid, status, bytes)
            }

            override fun onCharacteristicRead(
                gatt: BluetoothGatt,
                characteristic: BluetoothGattCharacteristic,
                value: ByteArray,
                status: Int
            ) {
                handleInfoRead(characteristic.uuid, status, value)
            }

            private fun handleInfoRead(uuid: UUID, status: Int, value: ByteArray?) {
                if (uuid != UUID.fromString(FlowSyncConstants.BLE_INFO_CHARACTERISTIC_UUID)) return
                if (status != BluetoothGatt.GATT_SUCCESS || value == null) {
                    if (!deferred.isCompleted) deferred.complete(null)
                    return
                }
                val parsed = runCatching {
                    FlowSyncJson.decodeFromString(FlowSyncBleInfoPayload.serializer(), value.decodeToString())
                }.getOrNull()
                if (!deferred.isCompleted) deferred.complete(parsed)
            }
        }

        return@withLock try {
            gattRef = runCatching {
                device.connectGatt(context, false, callback, BluetoothDevice.TRANSPORT_LE)
            }.getOrNull()
            if (gattRef == null) null else withTimeoutOrNull(2_500L) { deferred.await() }
        } finally {
            runCatching { gattRef?.disconnect() }
            runCatching { gattRef?.close() }
            delay(250L)
        }
    }

    private fun scheduleAutoStop(timeoutMs: Long) {
        autoStopJob?.cancel()
        if (timeoutMs <= 0L) return
        autoStopJob = scope.launch {
            delay(timeoutMs)
            stopDiscovery()
        }
    }

    private fun recomputeAccountMatches() {
        val currentHash = localUidHash
        for ((key, existing) in peersByDeviceId.entries) {
            val (matches, mismatch) = MdnsDiscoveryManager.evaluateAccountMatch(existing.uidHash, currentHash)
            peersByDeviceId[key] = existing.copy(
                matchesAccount = matches,
                accountMismatch = mismatch
            )
        }
        publishPeers()
    }

    private fun publishPeers() {
        _discoveredPeers.value = peersByDeviceId.values
            .sortedWith(compareByDescending<DiscoveredFlowSyncPeer> { it.matchesAccount }.thenBy { it.displayName })
    }

    companion object {
        const val DEFAULT_SCAN_TIMEOUT_MS: Long = 18_000L

        internal fun parseFlwPrefix(deviceName: String?): String? {
            val trimmed = deviceName?.trim().orEmpty()
            if (!trimmed.startsWith("FLW:", ignoreCase = false)) return null
            val prefix = trimmed.removePrefix("FLW:").trim().lowercase()
            return prefix.takeIf { it.isNotEmpty() }
        }

        internal fun flwPrefixMatches(advPrefix: String?, expectedUidHash: String): Boolean {
            val adv = advPrefix?.trim()?.lowercase().orEmpty()
            val exp = expectedUidHash.trim().lowercase()
            if (adv.isEmpty() || exp.isEmpty()) return true
            val cmpLen = minOf(adv.length, exp.length, 6)
            return cmpLen >= 4 && adv.take(cmpLen) == exp.take(cmpLen)
        }
    }
}
