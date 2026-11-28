package com.flow.yandexmusic.sync

import android.os.Build
import com.flow.yandexmusic.data.local.SecureVault
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.security.MessageDigest
import java.util.Base64
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class PairedPeerRecord(
    val peerDeviceId: String,
    val peerName: String,
    val sharedSecret: String,
    val peerMacAddress: String? = null,
    val pairedAtMs: Long = System.currentTimeMillis()
)

/**
 * Pure cryptographic primitives for FlowSync v1 (byte-for-byte identical to macOS FlowSyncSecurity).
 */
object FlowSyncCrypto {
    private const val HMAC_ALGORITHM = "HmacSHA256"

    /**
     * Returns the first 12 lowercase hex characters of `SHA256(ownerUid.trim())`,
     * or empty string if blank.
     */
    fun computeUidHash(ownerUid: String?): String {
        val trimmed = ownerUid?.trim().orEmpty()
        if (trimmed.isEmpty()) return ""
        val digest = MessageDigest.getInstance("SHA-256").digest(trimmed.toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { b -> "%02x".format(b) }
        return hex.take(12)
    }

    /**
     * Computes `Base64(HMAC_SHA256(key: Base64Decode(sharedSecret), data: UTF8(nonce + deviceId + uidHash)))`.
     */
    fun computeAuthHMAC(
        sharedSecretBase64: String,
        nonce: String,
        deviceId: String,
        uidHash: String
    ): String? {
        val secretBytes = decodeBase64(sharedSecretBase64) ?: return null
        if (secretBytes.isEmpty()) return null
        val message = (nonce + deviceId + uidHash).toByteArray(Charsets.UTF_8)
        val mac = Mac.getInstance(HMAC_ALGORITHM).apply {
            init(SecretKeySpec(secretBytes, HMAC_ALGORITHM))
        }
        val code = mac.doFinal(message)
        return Base64.getEncoder().encodeToString(code)
    }

    fun verifyAuthHMAC(
        sharedSecretBase64: String,
        nonce: String,
        deviceId: String,
        uidHash: String,
        candidateHmacBase64: String
    ): Boolean {
        val expected = computeAuthHMAC(sharedSecretBase64, nonce, deviceId, uidHash) ?: return false
        val expectedBytes = decodeBase64(expected) ?: return false
        val candidateBytes = decodeBase64(candidateHmacBase64) ?: return false
        if (expectedBytes.isEmpty() || candidateBytes.isEmpty()) return false
        return MessageDigest.isEqual(expectedBytes, candidateBytes)
    }

    fun constantTimeEquals(lhs: String, rhs: String): Boolean {
        val lhsBytes = lhs.toByteArray(Charsets.UTF_8)
        val rhsBytes = rhs.toByteArray(Charsets.UTF_8)
        return MessageDigest.isEqual(lhsBytes, rhsBytes)
    }

    private fun decodeBase64(raw: String): ByteArray? = runCatching {
        Base64.getDecoder().decode(raw.trim())
    }.getOrNull()
}

interface FlowSyncVaultStorage {
    fun getOrCreateFlowSyncDeviceId(): String
    fun getFlowSyncPairedPeersJson(): String?
    fun saveFlowSyncPairedPeersJson(json: String)
    fun clearFlowSyncPairedPeers()
}

@Singleton
class SecureVaultFlowSyncStorage @Inject constructor(
    private val secureVault: SecureVault
) : FlowSyncVaultStorage {
    override fun getOrCreateFlowSyncDeviceId(): String = secureVault.getOrCreateFlowSyncDeviceId()
    override fun getFlowSyncPairedPeersJson(): String? = secureVault.getFlowSyncPairedPeersJson()
    override fun saveFlowSyncPairedPeersJson(json: String) = secureVault.saveFlowSyncPairedPeersJson(json)
    override fun clearFlowSyncPairedPeers() = secureVault.clearFlowSyncPairedPeers()
}

/**
 * Persists FlowSync paired peers and local device identity inside [SecureVault]
 * (Android Keystore AES-256-GCM, without EncryptedSharedPreferences).
 */
@Singleton
class FlowSyncKeyStore @Inject constructor(
    private val storage: FlowSyncVaultStorage
) {
    private val lock = Any()
    private val _pairedPeers = MutableStateFlow<List<PairedPeerRecord>>(loadPeersInternal())
    val pairedPeers: StateFlow<List<PairedPeerRecord>> = _pairedPeers.asStateFlow()

    fun localDeviceId(): String = storage.getOrCreateFlowSyncDeviceId()

    fun localDeviceName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        val manufacturer = Build.MANUFACTURER?.trim().orEmpty()
        return when {
            model.isNotEmpty() && manufacturer.isNotEmpty() &&
                !model.startsWith(manufacturer, ignoreCase = true) -> "$manufacturer $model"
            model.isNotEmpty() -> model
            else -> "Android"
        }
    }

    fun getPairedPeers(): List<PairedPeerRecord> = _pairedPeers.value

    fun getPeer(deviceId: String): PairedPeerRecord? =
        _pairedPeers.value.firstOrNull { it.peerDeviceId == deviceId }

    fun savePeer(peer: PairedPeerRecord) {
        synchronized(lock) {
            val updated = _pairedPeers.value
                .filterNot { it.peerDeviceId == peer.peerDeviceId } + peer
            persistPeers(updated)
            _pairedPeers.value = updated
        }
    }

    fun removePeer(deviceId: String) {
        synchronized(lock) {
            val updated = _pairedPeers.value.filterNot { it.peerDeviceId == deviceId }
            persistPeers(updated)
            _pairedPeers.value = updated
        }
    }

    fun clearAllPeers() {
        synchronized(lock) {
            storage.clearFlowSyncPairedPeers()
            _pairedPeers.value = emptyList()
        }
    }

    private fun loadPeersInternal(): List<PairedPeerRecord> {
        val raw = storage.getFlowSyncPairedPeersJson() ?: return emptyList()
        return runCatching {
            FlowSyncJson.decodeFromString(ListSerializer(PairedPeerRecord.serializer()), raw)
        }.getOrDefault(emptyList())
    }

    private fun persistPeers(peers: List<PairedPeerRecord>) {
        if (peers.isEmpty()) {
            storage.clearFlowSyncPairedPeers()
            return
        }
        val encoded = FlowSyncJson.encodeToString(ListSerializer(PairedPeerRecord.serializer()), peers)
        storage.saveFlowSyncPairedPeersJson(encoded)
    }
}
