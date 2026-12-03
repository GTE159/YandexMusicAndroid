package com.flow.yandexmusic.sync

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/**
 * Transport state for FlowSync v1 (Wi-Fi LAN WebSocket) and future v2 transports (BLE GATT / Ynison).
 */
@Immutable
sealed interface FlowSyncTransportState {
    data object Stopped : FlowSyncTransportState
    data object Connecting : FlowSyncTransportState
    data class Pairing(val peerId: String, val peerName: String) : FlowSyncTransportState
    data class Connected(val peerId: String, val peerName: String) : FlowSyncTransportState
    data class Reconnecting(val attempt: Int, val reason: String? = null) : FlowSyncTransportState
    data class Failed(val reason: String, val closeCode: Int? = null) : FlowSyncTransportState
}

@Immutable
data class FlowSyncEndpoint(
    val deviceId: String,
    val displayName: String,
    val host: String,
    val port: Int,
    val uidHash: String,
    val macAddress: String? = null
)

sealed interface FlowSyncTransportEvent {
    data class StateChanged(val state: FlowSyncTransportState) : FlowSyncTransportEvent
    data class ActiveChannelChanged(val peerId: String?, val channel: FlowSyncChannelKind) : FlowSyncTransportEvent
    data class PeerConnected(
        val peerId: String,
        val peerName: String,
        val initialSnapshot: PlaybackStateSnapshot,
        val capabilities: FlowSyncCapabilities
    ) : FlowSyncTransportEvent
    data class PeerPaired(val peer: PairedPeerRecord) : FlowSyncTransportEvent
    data class PeerDisconnected(val peerId: String?, val reason: String?, val closeCode: Int? = null) : FlowSyncTransportEvent
    data class MessageReceived(val peerId: String, val envelope: FlowSyncEnvelope) : FlowSyncTransportEvent
    data class RttUpdated(val peerId: String, val rttMs: Double) : FlowSyncTransportEvent
    data class PairingFailed(val reason: String, val closeCode: Int? = null) : FlowSyncTransportEvent
    data class AuthenticationRejected(val closeCode: Int, val reason: String) : FlowSyncTransportEvent
    data class L2capAssetReceived(val peerId: String, val meta: L2capAssetMeta, val data: ByteArray) : FlowSyncTransportEvent
    data class L2capAssetFailed(val peerId: String, val requestId: String, val reason: String) : FlowSyncTransportEvent
}

/**
 * Transport abstraction enabling Wi-Fi LAN WebSocket in v1 and BLE GATT / Ynison in v2
 * without altering FlowSyncCoordinator or PlaybackController.
 */
interface FlowSyncTransport {
    val state: StateFlow<FlowSyncTransportState>
    val events: Flow<FlowSyncTransportEvent>

    suspend fun connect(endpoint: FlowSyncEndpoint)
    suspend fun pair(endpoint: FlowSyncEndpoint, pin: String)
    suspend fun disconnect(reason: String? = null)
    suspend fun send(envelope: FlowSyncEnvelope)
}
