package com.flow.yandexmusic.sync

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.compose.runtime.Immutable
import androidx.core.content.ContextCompat
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject
import javax.inject.Singleton

@Immutable
enum class A2dpControlStatus(val label: String) {
    UNKNOWN("Не проверялось (зависит от прошивки)"),
    AVAILABLE("Доступно (авто-переключение A2DP)"),
    PERMISSION_REQUIRED("Требуется разрешение Bluetooth"),
    RESTRICTED_BY_FIRMWARE("Ограничено прошивкой (рекомендуется Multipoint)")
}

data class ConnectedHeadphonesSnapshot(
    val macAddress: String?,
    val name: String?,
    val isA2dpConnected: Boolean
)

data class A2dpDisconnectOutcome(
    val disconnected: Boolean,
    val bestEffort: Boolean,
    val aclDisconnected: Boolean = false
)

data class BondedBluetoothAudioDevice(
    val macAddress: String,
    val name: String,
    val isConnected: Boolean
)

/**
 * Manages Bluetooth A2DP headphone state inspection and best-effort guarded-reflection
 * connect/disconnect across Android 8–15 (API 26–35) with explicit `BLUETOOTH_CONNECT` checks.
 */
@Singleton
class AndroidBluetoothHandoffManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val bluetoothManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager

    private val _a2dpStatus = MutableStateFlow(
        if (hasBluetoothConnectPermission()) A2dpControlStatus.UNKNOWN else A2dpControlStatus.PERMISSION_REQUIRED
    )
    val a2dpStatus: StateFlow<A2dpControlStatus> = _a2dpStatus.asStateFlow()

    private val _connectedHeadphones = MutableStateFlow<ConnectedHeadphonesSnapshot?>(null)
    val connectedHeadphones: StateFlow<ConnectedHeadphonesSnapshot?> = _connectedHeadphones.asStateFlow()

    private val _enableBluetoothRequests = MutableSharedFlow<Unit>(extraBufferCapacity = 2)
    val enableBluetoothRequests: SharedFlow<Unit> = _enableBluetoothRequests.asSharedFlow()

    @Volatile
    private var pendingEnableWaiter: CompletableDeferred<Boolean>? = null

    @Volatile
    private var cachedA2dpProxy: BluetoothA2dp? = null

    @Volatile
    private var cachedHeadsetProxy: BluetoothHeadset? = null

    @Volatile
    private var cachedLeAudioProxy: BluetoothProfile? = null

    private val btOperationMutex = Mutex()

    private fun logBt(phase: String, detail: String = "") {
        val ts = SystemClock.elapsedRealtime()
        if (detail.isEmpty()) {
            Log.i("FlowSync-BT", "[$ts ms] $phase")
        } else {
            Log.i("FlowSync-BT", "[$ts ms] $phase | $detail")
        }
    }

    fun hasBluetoothConnectPermission(): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun isBluetoothEnabled(): Boolean = runCatching {
        bluetoothManager?.adapter?.isEnabled == true
    }.getOrDefault(false)

    fun refreshPermissionStatus() {
        if (!hasBluetoothConnectPermission()) {
            _a2dpStatus.value = A2dpControlStatus.PERMISSION_REQUIRED
        } else if (_a2dpStatus.value == A2dpControlStatus.PERMISSION_REQUIRED) {
            _a2dpStatus.value = A2dpControlStatus.UNKNOWN
        }
    }

    fun onBluetoothEnablePromptResult(granted: Boolean) {
        pendingEnableWaiter?.complete(granted && isBluetoothEnabled())
        pendingEnableWaiter = null
    }

    @SuppressLint("MissingPermission")
    @Suppress("DEPRECATION")
    suspend fun ensureBluetoothEnabled(waitForUserPromptMs: Long = 6_000L): Boolean {
        val adapter = bluetoothManager?.adapter ?: return false
        if (adapter.isEnabled) return true
        if (!hasBluetoothConnectPermission()) {
            _a2dpStatus.value = A2dpControlStatus.PERMISSION_REQUIRED
            return false
        }

        // Silent enable works up to Android 12L (API 32); Android 13+ requires system dialog ACTION_REQUEST_ENABLE.
        val silentAttempted = if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) {
            runCatching { adapter.enable() }.getOrDefault(false)
        } else {
            false
        }
        if (silentAttempted) {
            val deadline = System.currentTimeMillis() + 1_500L
            while (System.currentTimeMillis() < deadline) {
                if (adapter.isEnabled) return true
                delay(100L)
            }
        }

        if (adapter.isEnabled) return true

        val deferred = CompletableDeferred<Boolean>()
        pendingEnableWaiter?.cancel()
        pendingEnableWaiter = deferred
        _enableBluetoothRequests.tryEmit(Unit)

        val result = withTimeoutOrNull(waitForUserPromptMs) { deferred.await() }
        if (result == true || adapter.isEnabled) {
            // Brief settle wait so A2DP proxy binds cleanly after radio powers on
            delay(350L)
            return true
        }
        return false
    }

    /**
     * Reads currently connected A2DP headphones (MAC + display name).
     * Falls back to AudioManager productName when BLUETOOTH_CONNECT is denied.
     */
    @SuppressLint("MissingPermission")
    suspend fun getConnectedHeadphones(): ConnectedHeadphonesSnapshot {
        if (!hasBluetoothConnectPermission()) {
            _a2dpStatus.value = A2dpControlStatus.PERMISSION_REQUIRED
            val fallbackName = readAudioManagerBluetoothName()
            val snap = ConnectedHeadphonesSnapshot(
                macAddress = null,
                name = fallbackName,
                isA2dpConnected = fallbackName != null
            )
            _connectedHeadphones.value = snap
            return snap
        }

        val proxy = getOrObtainA2dpProxy()
        val device = runCatching {
            proxy?.connectedDevices?.firstOrNull()
        }.getOrNull()

        val snap = if (device != null) {
            ConnectedHeadphonesSnapshot(
                macAddress = runCatching { device.address }.getOrNull(),
                name = runCatching { device.name }.getOrNull() ?: readAudioManagerBluetoothName(),
                isA2dpConnected = true
            )
        } else {
            val fallbackName = readAudioManagerBluetoothName()
            ConnectedHeadphonesSnapshot(
                macAddress = null,
                name = fallbackName,
                isA2dpConnected = fallbackName != null
            )
        }
        _connectedHeadphones.value = snap
        return snap
    }

    /**
     * Waits for active A2DP audio streaming (`AVDTP_STARTED` -> `AVDTP_SUSPEND`) to stop,
     * followed by a 250ms settle so AudioFlinger/BT stack flushes buffers cleanly.
     */
    @SuppressLint("MissingPermission")
    private suspend fun waitForA2dpStopped(proxy: BluetoothA2dp, device: BluetoothDevice) {
        val initialPlaying = runCatching { proxy.isA2dpPlaying(device) }.getOrDefault(false)
        logBt("AUDIO_DRAIN_START", "isA2dpPlaying=$initialPlaying mac=${device.address}")
        var stillPlaying = initialPlaying
        if (stillPlaying) {
            val deadline = SystemClock.elapsedRealtime() + 800L
            while (SystemClock.elapsedRealtime() < deadline) {
                delay(50L)
                stillPlaying = runCatching { proxy.isA2dpPlaying(device) }.getOrDefault(false)
                if (!stillPlaying) break
            }
        }
        delay(250L)
        logBt("AUDIO_DRAIN_DONE", "isA2dpPlaying=$stillPlaying mac=${device.address}")
    }

    /**
     * Clean deterministic Bluetooth teardown:
     * 1. Audio Drain (`waitForA2dpStopped` + 250ms settle)
     * 2. Register `ACTION_ACL_DISCONNECTED` receiver BEFORE calling `disconnect()`
     * 3. Disconnect A2DP + Headset (HFP) + LE Audio (if connected)
     * 4. Wait up to `timeoutMs` (3s) for all profiles disconnected AND physical ACL disconnected
     * 5. RF Guard Cooldown (800ms) after confirmed ACL disconnect
     */
    @SuppressLint("MissingPermission")
    suspend fun disconnectHeadphonesCleanly(
        targetMacAddress: String?,
        mode: HeadphoneMode,
        timeoutMs: Long = 3_000L
    ): A2dpDisconnectOutcome = btOperationMutex.withLock {
        if (mode != HeadphoneMode.SINGLE_POINT_AUTO) {
            return@withLock A2dpDisconnectOutcome(disconnected = false, bestEffort = true, aclDisconnected = false)
        }
        if (!hasBluetoothConnectPermission()) {
            _a2dpStatus.value = A2dpControlStatus.PERMISSION_REQUIRED
            return@withLock A2dpDisconnectOutcome(disconnected = false, bestEffort = true, aclDisconnected = false)
        }

        val a2dpProxy = getOrObtainA2dpProxy()
        val headsetProxy = getOrObtainHeadsetProxy()
        val leAudioProxy = getOrObtainLeAudioProxy()

        val a2dpConnected = a2dpProxy?.let { runCatching { it.connectedDevices }.getOrDefault(emptyList()) }.orEmpty()
        val headsetConnected = headsetProxy?.let { runCatching { it.connectedDevices }.getOrDefault(emptyList()) }.orEmpty()
        val leConnected = leAudioProxy?.let { runCatching { it.connectedDevices }.getOrDefault(emptyList()) }.orEmpty()
        val allConnected = (a2dpConnected + headsetConnected + leConnected).distinctBy { it.address }

        if (allConnected.isEmpty()) {
            logBt("BT_DISCONNECT_SKIP", "no connected BT audio profiles")
            return@withLock A2dpDisconnectOutcome(disconnected = true, bestEffort = false, aclDisconnected = true)
        }

        val targetDevice = pickMatchingDevice(allConnected, targetMacAddress) ?: allConnected.firstOrNull()
            ?: return@withLock A2dpDisconnectOutcome(disconnected = true, bestEffort = false, aclDisconnected = true)

        val targetMac = targetDevice.address?.trim()?.uppercase().orEmpty()

        if (a2dpProxy != null && a2dpConnected.any { it.address.equals(targetDevice.address, ignoreCase = true) }) {
            waitForA2dpStopped(a2dpProxy, targetDevice)
        }

        val aclDisconnectedSignal = AtomicBoolean(false)
        val aclReceiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                if (intent?.action != BluetoothDevice.ACTION_ACL_DISCONNECTED) return
                val dev: BluetoothDevice? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE, BluetoothDevice::class.java)
                } else {
                    @Suppress("DEPRECATION")
                    intent.getParcelableExtra(BluetoothDevice.EXTRA_DEVICE)
                }
                val devMac = dev?.address?.trim()?.uppercase()
                if (targetMac.isEmpty() || devMac == targetMac) {
                    aclDisconnectedSignal.set(true)
                }
            }
        }

        var receiverRegistered = false
        try {
            val filter = IntentFilter(BluetoothDevice.ACTION_ACL_DISCONNECTED)
            ContextCompat.registerReceiver(context, aclReceiver, filter, ContextCompat.RECEIVER_EXPORTED)
            receiverRegistered = true

            logBt("BT_DISCONNECT_START", "mac=$targetMac")

            val a2dpInvoked = if (a2dpProxy != null &&
                runCatching { a2dpProxy.getConnectionState(targetDevice) != BluetoothProfile.STATE_DISCONNECTED }.getOrDefault(false)
            ) {
                invokeHiddenProfileMethod(a2dpProxy, "disconnect", targetDevice)
            } else {
                true
            }

            if (headsetProxy != null &&
                runCatching { headsetProxy.getConnectionState(targetDevice) != BluetoothProfile.STATE_DISCONNECTED }.getOrDefault(false)
            ) {
                invokeHiddenProfileMethod(headsetProxy, "disconnect", targetDevice)
            }

            if (leAudioProxy != null &&
                runCatching { leAudioProxy.getConnectionState(targetDevice) != BluetoothProfile.STATE_DISCONNECTED }.getOrDefault(false)
            ) {
                invokeHiddenProfileMethod(leAudioProxy, "disconnect", targetDevice)
            }

            if (!a2dpInvoked) {
                _a2dpStatus.value = A2dpControlStatus.RESTRICTED_BY_FIRMWARE
                logBt("BT_DISCONNECT_RESTRICTED", "mac=$targetMac")
                return@withLock A2dpDisconnectOutcome(disconnected = false, bestEffort = true, aclDisconnected = false)
            }

            val deadline = SystemClock.elapsedRealtime() + timeoutMs.coerceAtLeast(500L)
            var profilesDown = false
            while (SystemClock.elapsedRealtime() < deadline) {
                val a2dpDown = a2dpProxy == null || runCatching {
                    a2dpProxy.getConnectionState(targetDevice) == BluetoothProfile.STATE_DISCONNECTED
                }.getOrDefault(true)
                val hfpDown = headsetProxy == null || runCatching {
                    headsetProxy.getConnectionState(targetDevice) == BluetoothProfile.STATE_DISCONNECTED
                }.getOrDefault(true)
                val leDown = leAudioProxy == null || runCatching {
                    leAudioProxy.getConnectionState(targetDevice) == BluetoothProfile.STATE_DISCONNECTED
                }.getOrDefault(true)
                profilesDown = a2dpDown && hfpDown && leDown

                if (profilesDown && aclDisconnectedSignal.get()) {
                    logBt("BT_ACL_DISCONNECTED", "mac=$targetMac")
                    delay(800L)
                    logBt("RF_COOLDOWN_DONE", "mac=$targetMac cooldown=800ms")
                    _a2dpStatus.value = A2dpControlStatus.AVAILABLE
                    return@withLock A2dpDisconnectOutcome(disconnected = true, bestEffort = false, aclDisconnected = true)
                }
                delay(80L)
            }

            logBt("BT_ACL_TIMEOUT", "mac=$targetMac profilesDown=$profilesDown acl=${aclDisconnectedSignal.get()}")
            return@withLock A2dpDisconnectOutcome(
                disconnected = profilesDown,
                bestEffort = true,
                aclDisconnected = false
            )
        } finally {
            if (receiverRegistered) {
                runCatching { context.unregisterReceiver(aclReceiver) }
            }
        }
    }

    /**
     * Best-effort wrapper delegating to `disconnectHeadphonesCleanly`.
     */
    @SuppressLint("MissingPermission")
    suspend fun disconnectHeadphonesBestEffort(
        targetMacAddress: String?,
        mode: HeadphoneMode,
        timeoutMs: Long = 3_000L
    ): A2dpDisconnectOutcome = disconnectHeadphonesCleanly(targetMacAddress, mode, timeoutMs)

    /**
     * Lists bonded Bluetooth audio headphones/speakers on Android for FlowSync's shared audio pool.
     */
    @SuppressLint("MissingPermission")
    suspend fun getBondedAudioDevices(): List<BondedBluetoothAudioDevice> {
        if (!hasBluetoothConnectPermission()) return emptyList()
        val adapter = bluetoothManager?.adapter ?: return emptyList()
        val proxy = if (adapter.isEnabled) getOrObtainA2dpProxy() else null
        val connectedSet = runCatching {
            proxy?.connectedDevices?.mapNotNull { it.address?.trim()?.uppercase() }?.toSet()
        }.getOrNull().orEmpty()
        val bonded = runCatching { adapter.bondedDevices.orEmpty() }.getOrDefault(emptySet())
        return bonded.filter { dev ->
            val major = runCatching { dev.bluetoothClass?.majorDeviceClass }.getOrNull()
            major == android.bluetooth.BluetoothClass.Device.Major.AUDIO_VIDEO ||
                connectedSet.contains(dev.address?.trim()?.uppercase())
        }.mapNotNull { dev ->
            val mac = dev.address?.trim()?.uppercase()?.takeIf { it.isNotEmpty() } ?: return@mapNotNull null
            val name = dev.name?.trim()?.takeIf { it.isNotEmpty() } ?: mac
            BondedBluetoothAudioDevice(
                macAddress = mac,
                name = name,
                isConnected = connectedSet.contains(mac)
            )
        }
    }

    /**
     * Clean single-attempt BT headphone connection:
     * - Serialized under `btOperationMutex`
     * - Never treats `STATE_CONNECTING` as success; waits strictly for `STATE_CONNECTED` (4.5s timeout)
     * - At most 1 retry after 1500ms if state explicitly drops back to `STATE_DISCONNECTED`
     * - Waits for BT audio sink in AudioManager + 350ms buffer stabilization
     */
    @SuppressLint("MissingPermission")
    suspend fun connectHeadphonesCleanly(
        targetMacAddress: String?,
        targetName: String? = null,
        mode: HeadphoneMode,
        releaseWaitMs: Long = 0L
    ): Boolean = btOperationMutex.withLock {
        if (mode != HeadphoneMode.SINGLE_POINT_AUTO) return@withLock true
        if (!hasBluetoothConnectPermission()) {
            _a2dpStatus.value = A2dpControlStatus.PERMISSION_REQUIRED
            return@withLock false
        }

        if (releaseWaitMs > 0L) {
            delay(releaseWaitMs)
        }

        val adapter = bluetoothManager?.adapter ?: return@withLock false
        if (!adapter.isEnabled) {
            val enabledNow = ensureBluetoothEnabled()
            if (!enabledNow) return@withLock false
        }

        val a2dpProxy = getOrObtainA2dpProxy() ?: return@withLock false
        val headsetProxy = getOrObtainHeadsetProxy()
        val bonded = runCatching { adapter.bondedDevices.orEmpty().toList() }.getOrDefault(emptyList())
        val targetDevice = pickMatchingDevice(bonded, targetMacAddress, targetName)
            ?: return@withLock false

        fun currentA2dpState(): Int = runCatching {
            a2dpProxy.getConnectionState(targetDevice)
        }.getOrDefault(BluetoothProfile.STATE_DISCONNECTED)

        if (currentA2dpState() == BluetoothProfile.STATE_CONNECTED) {
            waitForBluetoothAudioSinkReady()
            delay(350L)
            logBt("AUDIO_ROUTE_READY", "alreadyConnected mac=${targetDevice.address}")
            _a2dpStatus.value = A2dpControlStatus.AVAILABLE
            return@withLock true
        }

        // Ensure connection policy is allowed if the SDK/OEM supports it (API 30+ setConnectionPolicy = 100)
        setConnectionPolicyAllowed(a2dpProxy, targetDevice)
        if (headsetProxy != null) {
            setConnectionPolicyAllowed(headsetProxy, targetDevice)
        }

        suspend fun performSingleConnectAttempt(attempt: Int): Boolean {
            logBt("BT_CONNECT_START", "attempt=$attempt mac=${targetDevice.address}")
            val invoked = invokeHiddenProfileMethod(a2dpProxy, "connect", targetDevice)
            if (headsetProxy != null &&
                runCatching { headsetProxy.getConnectionState(targetDevice) == BluetoothProfile.STATE_DISCONNECTED }.getOrDefault(false)
            ) {
                invokeHiddenProfileMethod(headsetProxy, "connect", targetDevice)
            }
            if (!invoked) return false

            val attemptStart = SystemClock.elapsedRealtime()
            val deadline = attemptStart + 4_500L
            while (SystemClock.elapsedRealtime() < deadline) {
                val state = currentA2dpState()
                if (state == BluetoothProfile.STATE_CONNECTED) {
                    logBt("BT_CONNECTED", "attempt=$attempt mac=${targetDevice.address}")
                    return true
                }
                if (state == BluetoothProfile.STATE_DISCONNECTED &&
                    SystemClock.elapsedRealtime() - attemptStart >= 600L
                ) {
                    return false
                }
                delay(100L)
            }
            return currentA2dpState() == BluetoothProfile.STATE_CONNECTED
        }

        var connected = performSingleConnectAttempt(attempt = 1)
        if (!connected && currentA2dpState() == BluetoothProfile.STATE_DISCONNECTED) {
            delay(1_500L)
            if (currentA2dpState() == BluetoothProfile.STATE_CONNECTED) {
                connected = true
            } else if (currentA2dpState() == BluetoothProfile.STATE_DISCONNECTED) {
                connected = performSingleConnectAttempt(attempt = 2)
            }
        }

        return@withLock if (connected) {
            val sinkReady = waitForBluetoothAudioSinkReady()
            delay(350L)
            logBt("AUDIO_ROUTE_READY", "sinkReady=$sinkReady mac=${targetDevice.address}")
            _a2dpStatus.value = A2dpControlStatus.AVAILABLE
            true
        } else {
            _a2dpStatus.value = A2dpControlStatus.RESTRICTED_BY_FIRMWARE
            false
        }
    }

    suspend fun connectHeadphonesAfterHandoff(
        targetMacAddress: String?,
        targetName: String? = null,
        mode: HeadphoneMode,
        releaseWaitMs: Long = 0L
    ): Boolean = connectHeadphonesCleanly(targetMacAddress, targetName, mode, releaseWaitMs)

    private suspend fun waitForBluetoothAudioSinkReady(timeoutMs: Long = 2_000L): Boolean {
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        while (SystemClock.elapsedRealtime() < deadline) {
            if (hasBluetoothAudioSink()) return true
            delay(100L)
        }
        return hasBluetoothAudioSink()
    }

    private fun hasBluetoothAudioSink(): Boolean {
        val manager = audioManager ?: return false
        val outputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return false
        return outputs.any {
            it.isSink && (
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                )
        }
    }

    private fun setConnectionPolicyAllowed(proxy: BluetoothProfile, device: BluetoothDevice) {
        runCatching {
            val policyMethod = proxy.javaClass.getMethod(
                "setConnectionPolicy",
                BluetoothDevice::class.java,
                Int::class.javaPrimitiveType
            )
            policyMethod.invoke(proxy, device, 100)
        }
    }

    private fun invokeHiddenProfileMethod(
        proxy: BluetoothProfile,
        methodName: String,
        device: BluetoothDevice
    ): Boolean {
        return runCatching {
            val method = runCatching {
                proxy.javaClass.getMethod(methodName, BluetoothDevice::class.java)
            }.getOrElse {
                proxy.javaClass.getDeclaredMethod(methodName, BluetoothDevice::class.java)
            }
            method.isAccessible = true
            val result = method.invoke(proxy, device)
            (result as? Boolean) ?: true
        }.getOrElse {
            false
        }
    }

    @SuppressLint("MissingPermission")
    private fun pickMatchingDevice(
        devices: List<BluetoothDevice>,
        targetMac: String?,
        targetName: String? = null
    ): BluetoothDevice? {
        if (devices.isEmpty()) return null
        if (!targetMac.isNullOrBlank()) {
            val normalizedTarget = targetMac.trim().lowercase()
            devices.firstOrNull {
                runCatching { it.address?.trim()?.lowercase() == normalizedTarget }.getOrDefault(false)
            }?.let { return it }
        }
        if (!targetName.isNullOrBlank()) {
            val normalizedName = targetName.trim()
            devices.firstOrNull {
                runCatching {
                    val devName = it.name?.trim().orEmpty()
                    devName.equals(normalizedName, ignoreCase = true) ||
                        devName.contains(normalizedName, ignoreCase = true) ||
                        normalizedName.contains(devName, ignoreCase = true)
                }.getOrDefault(false)
            }?.let { return it }
        }
        // Only fall back to audio devices (never pick HID gamepads/keyboards/watches)
        val audioDevices = devices.filter {
            runCatching {
                it.bluetoothClass?.majorDeviceClass == android.bluetooth.BluetoothClass.Device.Major.AUDIO_VIDEO
            }.getOrDefault(false)
        }
        return audioDevices.firstOrNull()
    }

    @SuppressLint("MissingPermission")
    private suspend fun getOrObtainA2dpProxy(): BluetoothA2dp? {
        cachedA2dpProxy?.let { return it }
        val adapter: BluetoothAdapter = bluetoothManager?.adapter ?: return null
        if (!adapter.isEnabled) return null

        val deferred = CompletableDeferred<BluetoothA2dp?>()
        val ok = runCatching {
            adapter.getProfileProxy(
                context,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile == BluetoothProfile.A2DP && proxy is BluetoothA2dp) {
                            cachedA2dpProxy = proxy
                            deferred.complete(proxy)
                        } else if (!deferred.isCompleted) {
                            deferred.complete(null)
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        if (profile == BluetoothProfile.A2DP) {
                            cachedA2dpProxy = null
                        }
                    }
                },
                BluetoothProfile.A2DP
            )
        }.getOrDefault(false)

        if (!ok) return null
        return withTimeoutOrNull(1_500L) { deferred.await() }
    }

    @SuppressLint("MissingPermission")
    private suspend fun getOrObtainHeadsetProxy(): BluetoothHeadset? {
        cachedHeadsetProxy?.let { return it }
        val adapter: BluetoothAdapter = bluetoothManager?.adapter ?: return null
        if (!adapter.isEnabled) return null

        val deferred = CompletableDeferred<BluetoothHeadset?>()
        val ok = runCatching {
            adapter.getProfileProxy(
                context,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile == BluetoothProfile.HEADSET && proxy is BluetoothHeadset) {
                            cachedHeadsetProxy = proxy
                            deferred.complete(proxy)
                        } else if (!deferred.isCompleted) {
                            deferred.complete(null)
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        if (profile == BluetoothProfile.HEADSET) {
                            cachedHeadsetProxy = null
                        }
                    }
                },
                BluetoothProfile.HEADSET
            )
        }.getOrDefault(false)

        if (!ok) return null
        return withTimeoutOrNull(1_200L) { deferred.await() }
    }

    @SuppressLint("MissingPermission")
    private suspend fun getOrObtainLeAudioProxy(): BluetoothProfile? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return null
        cachedLeAudioProxy?.let { return it }
        val adapter: BluetoothAdapter = bluetoothManager?.adapter ?: return null
        if (!adapter.isEnabled) return null

        val leAudioProfileId = BluetoothProfile.LE_AUDIO
        val deferred = CompletableDeferred<BluetoothProfile?>()
        val ok = runCatching {
            adapter.getProfileProxy(
                context,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile) {
                        if (profile == leAudioProfileId) {
                            cachedLeAudioProxy = proxy
                            deferred.complete(proxy)
                        } else if (!deferred.isCompleted) {
                            deferred.complete(null)
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {
                        if (profile == leAudioProfileId) {
                            cachedLeAudioProxy = null
                        }
                    }
                },
                leAudioProfileId
            )
        }.getOrDefault(false)

        if (!ok) return null
        return withTimeoutOrNull(800L) { deferred.await() }
    }

    private fun readAudioManagerBluetoothName(): String? {
        val manager = audioManager ?: return null
        val outputs = runCatching { manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS) }.getOrNull()
            ?: return null
        val bt = outputs.firstOrNull {
            it.isSink && (
                it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP ||
                    it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER
                )
        } ?: return null
        return bt.productName?.toString()?.trim()?.takeIf { it.isNotEmpty() }
    }
}
