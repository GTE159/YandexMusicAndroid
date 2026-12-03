package com.flow.yandexmusic.sync

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Immutable
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import java.net.Inet4Address
import java.net.InetAddress
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import javax.inject.Inject
import javax.inject.Singleton

@Immutable
data class DiscoveredFlowSyncPeer(
    val serviceName: String,
    val deviceId: String,
    val displayName: String,
    val platform: String,
    val host: String,
    val port: Int,
    val uidHash: String,
    val macAddress: String? = null,
    val protocolVersion: Int = FlowSyncConstants.PROTOCOL_VERSION,
    val matchesAccount: Boolean = false,
    val accountMismatch: Boolean = false,
    val lastSeenAtMs: Long = System.currentTimeMillis(),
    val availableViaLan: Boolean = true,
    val availableViaBle: Boolean = false,
    val bleAddress: String? = null
) {
    fun toEndpoint(): FlowSyncEndpoint = FlowSyncEndpoint(
        deviceId = deviceId,
        displayName = displayName,
        host = host,
        port = port,
        uidHash = uidHash,
        macAddress = macAddress
    )
}

/**
 * Discovers FlowSync macOS instances (`_flowsync._tcp.`) via Android [NsdManager].
 * Acquires [WifiManager.MulticastLock] strictly for the duration of active discovery
 * and tags/filters discovered endpoints by `uidHash`.
 */
@Singleton
class MdnsDiscoveryManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
    private val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val resolveExecutor = Executors.newSingleThreadExecutor()

    private val _isDiscovering = MutableStateFlow(false)
    val isDiscovering: StateFlow<Boolean> = _isDiscovering.asStateFlow()

    private val _discoveredPeers = MutableStateFlow<List<DiscoveredFlowSyncPeer>>(emptyList())
    val discoveredPeers: StateFlow<List<DiscoveredFlowSyncPeer>> = _discoveredPeers.asStateFlow()

    private val _discoveryError = MutableStateFlow<String?>(null)
    val discoveryError: StateFlow<String?> = _discoveryError.asStateFlow()

    private val peersByServiceName = ConcurrentHashMap<String, DiscoveredFlowSyncPeer>()
    private val pendingResolveQueue = ArrayDeque<NsdServiceInfo>()
    private val api34Callbacks = ConcurrentHashMap<String, NsdManager.ServiceInfoCallback>()

    @Volatile
    private var localUidHash: String = ""

    @Volatile
    private var isResolvingLegacy: Boolean = false

    private var activeDiscoveryListener: NsdManager.DiscoveryListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var timeoutJob: Job? = null

    fun updateLocalUid(ownerUid: String?) {
        localUidHash = FlowSyncCrypto.computeUidHash(ownerUid)
        recomputeAccountMatches()
    }

    @Synchronized
    fun startDiscovery(ownerUid: String? = null, autoStopAfterMs: Long = DEFAULT_DISCOVERY_TIMEOUT_MS) {
        if (ownerUid != null) {
            localUidHash = FlowSyncCrypto.computeUidHash(ownerUid)
        }
        val manager = nsdManager
        if (manager == null) {
            _discoveryError.value = "NsdManager недоступен на этом устройстве"
            return
        }

        if (activeDiscoveryListener != null) {
            recomputeAccountMatches()
            scheduleAutoStop(autoStopAfterMs)
            return
        }

        _discoveryError.value = null
        acquireMulticastLock()

        val listener = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(regType: String) {
                _isDiscovering.value = true
            }

            override fun onServiceFound(serviceInfo: NsdServiceInfo) {
                if (!serviceInfo.serviceType.contains(FlowSyncConstants.SERVICE_TYPE_NO_TRAILING_DOT)) {
                    return
                }
                enqueueResolve(serviceInfo)
            }

            override fun onServiceLost(serviceInfo: NsdServiceInfo) {
                unregisterApi34Callback(serviceInfo.serviceName)
                peersByServiceName.remove(serviceInfo.serviceName)
                publishPeers()
            }

            override fun onDiscoveryStopped(serviceType: String) {
                _isDiscovering.value = false
                releaseMulticastLock()
            }

            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isDiscovering.value = false
                _discoveryError.value = "Ошибка поиска устройств mDNS ($errorCode)"
                activeDiscoveryListener = null
                releaseMulticastLock()
            }

            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
                _isDiscovering.value = false
                activeDiscoveryListener = null
                releaseMulticastLock()
            }
        }

        activeDiscoveryListener = listener
        runCatching {
            manager.discoverServices(
                FlowSyncConstants.SERVICE_TYPE,
                NsdManager.PROTOCOL_DNS_SD,
                listener
            )
            scheduleAutoStop(autoStopAfterMs)
        }.onFailure { err ->
            activeDiscoveryListener = null
            _isDiscovering.value = false
            _discoveryError.value = err.message ?: "Не удалось запустить mDNS-поиск"
            releaseMulticastLock()
        }
    }

    @Synchronized
    fun stopDiscovery() {
        timeoutJob?.cancel()
        timeoutJob = null
        pendingResolveQueue.clear()
        isResolvingLegacy = false

        val manager = nsdManager
        if (manager != null) {
            api34Callbacks.values.forEach { cb ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                    runCatching { manager.unregisterServiceInfoCallback(cb) }
                }
            }
            api34Callbacks.clear()

            activeDiscoveryListener?.let { listener ->
                runCatching { manager.stopServiceDiscovery(listener) }
            }
        }
        activeDiscoveryListener = null
        _isDiscovering.value = false
        releaseMulticastLock()
    }

    fun clearDiscovered() {
        peersByServiceName.clear()
        _discoveredPeers.value = emptyList()
    }

    /**
     * Returns only peers whose `uidHash` matches the signed-in Yandex account.
     */
    fun compatiblePeers(): List<DiscoveredFlowSyncPeer> =
        _discoveredPeers.value.filter { it.matchesAccount }

    private fun scheduleAutoStop(timeoutMs: Long) {
        timeoutJob?.cancel()
        if (timeoutMs <= 0L) return
        timeoutJob = scope.launch {
            delay(timeoutMs)
            stopDiscovery()
        }
    }

    @Synchronized
    private fun enqueueResolve(serviceInfo: NsdServiceInfo) {
        val manager = nsdManager ?: return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerApi34Callback(manager, serviceInfo)
            return
        }
        pendingResolveQueue.addLast(serviceInfo)
        drainLegacyResolveQueue()
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerApi34Callback(manager: NsdManager, serviceInfo: NsdServiceInfo) {
        val key = serviceInfo.serviceName
        if (api34Callbacks.containsKey(key)) return

        val callback = object : NsdManager.ServiceInfoCallback {
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
                api34Callbacks.remove(key)
            }

            override fun onServiceUpdated(updatedInfo: NsdServiceInfo) {
                val hostAddr = pickBestAddress(updatedInfo.hostAddresses) ?: return
                val hostString = hostAddr.hostAddress ?: return
                val peer = parseDiscoveredPeer(
                    serviceName = updatedInfo.serviceName,
                    host = hostString,
                    port = updatedInfo.port,
                    attributes = updatedInfo.attributes,
                    localUidHash = localUidHash
                ) ?: return
                peersByServiceName[updatedInfo.serviceName] = peer
                publishPeers()
            }

            override fun onServiceLost() {
                peersByServiceName.remove(key)
                publishPeers()
            }

            override fun onServiceInfoCallbackUnregistered() {
                api34Callbacks.remove(key)
            }
        }

        api34Callbacks[key] = callback
        runCatching {
            manager.registerServiceInfoCallback(serviceInfo, resolveExecutor, callback)
        }.onFailure {
            api34Callbacks.remove(key)
        }
    }

    private fun unregisterApi34Callback(serviceName: String) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return
        val manager = nsdManager ?: return
        val cb = api34Callbacks.remove(serviceName) ?: return
        runCatching { manager.unregisterServiceInfoCallback(cb) }
    }

    @Synchronized
    @Suppress("DEPRECATION")
    private fun drainLegacyResolveQueue() {
        if (isResolvingLegacy) return
        val next = pendingResolveQueue.removeFirstOrNull() ?: return
        val manager = nsdManager ?: return
        isResolvingLegacy = true

        manager.resolveService(next, object : NsdManager.ResolveListener {
            override fun onResolveFailed(serviceInfo: NsdServiceInfo, errorCode: Int) {
                synchronized(this@MdnsDiscoveryManager) {
                    isResolvingLegacy = false
                    drainLegacyResolveQueue()
                }
            }

            override fun onServiceResolved(resolved: NsdServiceInfo) {
                val hostString = resolved.host?.hostAddress
                if (!hostString.isNullOrBlank() && resolved.port > 0) {
                    val peer = parseDiscoveredPeer(
                        serviceName = resolved.serviceName,
                        host = hostString,
                        port = resolved.port,
                        attributes = resolved.attributes,
                        localUidHash = localUidHash
                    )
                    if (peer != null) {
                        peersByServiceName[resolved.serviceName] = peer
                        publishPeers()
                    }
                }
                synchronized(this@MdnsDiscoveryManager) {
                    isResolvingLegacy = false
                    drainLegacyResolveQueue()
                }
            }
        })
    }

    private fun recomputeAccountMatches() {
        val currentHash = localUidHash
        for ((key, existing) in peersByServiceName.entries) {
            val (matches, mismatch) = evaluateAccountMatch(existing.uidHash, currentHash)
            peersByServiceName[key] = existing.copy(
                matchesAccount = matches,
                accountMismatch = mismatch
            )
        }
        publishPeers()
    }

    private fun publishPeers() {
        _discoveredPeers.value = peersByServiceName.values
            .sortedWith(compareByDescending<DiscoveredFlowSyncPeer> { it.matchesAccount }.thenBy { it.displayName })
    }

    private fun acquireMulticastLock() {
        runCatching {
            val lock = multicastLock ?: wifiManager?.createMulticastLock("flowsync_mdns")?.apply {
                setReferenceCounted(false)
            }?.also { multicastLock = it }
            if (lock != null && !lock.isHeld) {
                lock.acquire()
            }
        }
    }

    private fun releaseMulticastLock() {
        runCatching {
            multicastLock?.let { lock ->
                if (lock.isHeld) {
                    lock.release()
                }
            }
        }
    }

    companion object {
        const val DEFAULT_DISCOVERY_TIMEOUT_MS: Long = 45_000L

        internal fun pickBestAddress(addresses: List<InetAddress>): InetAddress? {
            if (addresses.isEmpty()) return null
            return addresses.firstOrNull { it is Inet4Address && !it.isLoopbackAddress }
                ?: addresses.firstOrNull { !it.isLoopbackAddress && !it.isLinkLocalAddress }
                ?: addresses.firstOrNull()
        }

        internal fun evaluateAccountMatch(peerUidHash: String, localUidHash: String): Pair<Boolean, Boolean> {
            val cleanPeer = peerUidHash.trim().lowercase()
            val cleanLocal = localUidHash.trim().lowercase()
            if (cleanLocal.isEmpty() || cleanPeer.isEmpty()) {
                return false to (cleanPeer.isNotEmpty() && cleanLocal.isNotEmpty())
            }
            val matches = cleanPeer == cleanLocal
            return matches to !matches
        }

        internal fun parseDiscoveredPeer(
            serviceName: String,
            host: String,
            port: Int,
            attributes: Map<String, ByteArray?>,
            localUidHash: String
        ): DiscoveredFlowSyncPeer? {
            if (port <= 0 || host.isBlank()) return null

            fun attr(key: String): String? =
                attributes[key]?.toString(Charsets.UTF_8)?.trim()?.takeIf { it.isNotEmpty() }

            val deviceId = attr("id") ?: return null
            val displayName = attr("name") ?: serviceName
            val platform = attr("platform") ?: "macos"
            val uidHash = attr("uidHash") ?: ""
            val macAddress = attr("mac")
            val version = attr("v")?.toIntOrNull() ?: FlowSyncConstants.PROTOCOL_VERSION
            val (matches, mismatch) = evaluateAccountMatch(uidHash, localUidHash)

            return DiscoveredFlowSyncPeer(
                serviceName = serviceName,
                deviceId = deviceId,
                displayName = displayName,
                platform = platform,
                host = host,
                port = port,
                uidHash = uidHash,
                macAddress = macAddress,
                protocolVersion = version,
                matchesAccount = matches,
                accountMismatch = mismatch
            )
        }
    }
}
