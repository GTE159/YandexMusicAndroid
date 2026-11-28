package com.flow.yandexmusic.data.local

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import dagger.hilt.android.qualifiers.ApplicationContext
import java.security.KeyStore
import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Android Keystore-backed encrypted credential & key vault.
 * Uses Keystore AES-256-GCM master key (without deprecated EncryptedSharedPreferences)
 * to seal OAuth token, userId, entitlement snapshot, and 256-bit offline container keys.
 */
@Singleton
class SecureVault @Inject constructor(
    @ApplicationContext context: Context
) {
    private val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
    private val lock = Any()
    private val secureRandom = SecureRandom()

    @Volatile
    private var cachedAudioKey: SecretKey? = null

    @Volatile
    private var cachedMetaKey: SecretKey? = null

    fun saveToken(token: String) {
        if (token.isBlank()) return
        putEncryptedString(KEY_OAUTH_TOKEN, token)
    }

    fun getToken(): String? = getEncryptedString(KEY_OAUTH_TOKEN)

    fun saveUserId(userId: String) {
        if (userId.isBlank()) return
        putEncryptedString(KEY_USER_ID, userId)
    }

    fun getUserId(): String? = getEncryptedString(KEY_USER_ID)

    fun saveEntitlementJson(json: String) {
        putEncryptedString(KEY_OFFLINE_ENTITLEMENT, json)
    }

    fun getEntitlementJson(): String? = getEncryptedString(KEY_OFFLINE_ENTITLEMENT)

    fun clearEntitlement() {
        synchronized(lock) {
            prefs.edit().remove(KEY_OFFLINE_ENTITLEMENT).apply()
        }
    }

    fun saveRotorDiagnosticsJson(json: String) {
        putEncryptedString(KEY_ROTOR_DIAGNOSTICS, json)
    }

    fun getRotorDiagnosticsJson(): String? = getEncryptedString(KEY_ROTOR_DIAGNOSTICS)

    /**
     * Persistent lowercase UUID identifying this Android device in FlowSync v1.
     */
    fun getOrCreateFlowSyncDeviceId(): String {
        synchronized(lock) {
            val existing = getEncryptedString(KEY_FLOWSYNC_DEVICE_ID)
            if (!existing.isNullOrBlank()) {
                return existing
            }
            val generated = java.util.UUID.randomUUID().toString().lowercase()
            putEncryptedString(KEY_FLOWSYNC_DEVICE_ID, generated)
            return generated
        }
    }

    fun saveFlowSyncPairedPeersJson(json: String) {
        putEncryptedString(KEY_FLOWSYNC_PAIRED_PEERS, json)
    }

    fun getFlowSyncPairedPeersJson(): String? = getEncryptedString(KEY_FLOWSYNC_PAIRED_PEERS)

    fun clearFlowSyncPairedPeers() {
        synchronized(lock) {
            prefs.edit().remove(KEY_FLOWSYNC_PAIRED_PEERS).apply()
        }
    }

    /**
     * Persistent 16-char alphanumeric device identifier for OAuth Device Flow ("flow~").
     */
    fun getOrCreateDeviceId(): String {
        synchronized(lock) {
            val existing = getEncryptedString(KEY_DEVICE_ID)
            if (!existing.isNullOrEmpty() && existing.length >= 10) {
                return existing
            }
            val alphabet = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789"
            val generated = buildString(16) {
                repeat(16) {
                    append(alphabet[secureRandom.nextInt(alphabet.length)])
                }
            }
            putEncryptedString(KEY_DEVICE_ID, generated)
            return generated
        }
    }

    /**
     * Returns the persistent 256-bit AES key used for .ymo chunked offline audio containers,
     * unwrapped once via the Android Keystore master key and cached in memory.
     */
    fun getOrCreateOfflineAudioKey(): SecretKey {
        cachedAudioKey?.let { return it }
        synchronized(lock) {
            cachedAudioKey?.let { return it }
            val key = loadOrGenerateRawAesKey(KEY_OFFLINE_AUDIO_RAW)
            cachedAudioKey = key
            return key
        }
    }

    /**
     * Returns the persistent 256-bit AES key used for encrypted offline lyrics and entitlement blobs.
     */
    fun getOrCreateOfflineMetaKey(): SecretKey {
        cachedMetaKey?.let { return it }
        synchronized(lock) {
            cachedMetaKey?.let { return it }
            val key = loadOrGenerateRawAesKey(KEY_OFFLINE_META_RAW)
            cachedMetaKey = key
            return key
        }
    }

    /**
     * Clears auth session secrets (token, userId, entitlement, diagnostics).
     * Intentionally preserves offline encryption keys unless wiped explicitly so existing
     * owner-scoped offline tracks remain readable if the same account signs back in.
     */
    fun clearSessionSecrets() {
        synchronized(lock) {
            prefs.edit()
                .remove(KEY_OAUTH_TOKEN)
                .remove(KEY_USER_ID)
                .remove(KEY_OFFLINE_ENTITLEMENT)
                .remove(KEY_ROTOR_DIAGNOSTICS)
                .apply()
        }
    }

    fun clearAll() {
        synchronized(lock) {
            cachedAudioKey = null
            cachedMetaKey = null
            prefs.edit().clear().apply()
        }
    }

    private fun loadOrGenerateRawAesKey(prefKey: String): SecretKey {
        val existing = getEncryptedBytes(prefKey)
        if (existing != null && existing.size == 32) {
            return SecretKeySpec(existing, "AES")
        }
        val raw = ByteArray(32)
        secureRandom.nextBytes(raw)
        putEncryptedBytes(prefKey, raw)
        return SecretKeySpec(raw, "AES")
    }

    private fun putEncryptedString(key: String, value: String) {
        putEncryptedBytes(key, value.toByteArray(Charsets.UTF_8))
    }

    private fun getEncryptedString(key: String): String? {
        val bytes = getEncryptedBytes(key) ?: return null
        return bytes.toString(Charsets.UTF_8)
    }

    private fun putEncryptedBytes(key: String, plaintext: ByteArray) {
        synchronized(lock) {
            val masterKey = getOrCreateKeystoreMasterKey()
            val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
            cipher.init(Cipher.ENCRYPT_MODE, masterKey)
            val iv = cipher.iv
            val ciphertext = cipher.doFinal(plaintext)
            val blob = ByteArray(1 + iv.size + ciphertext.size)
            blob[0] = iv.size.toByte()
            System.arraycopy(iv, 0, blob, 1, iv.size)
            System.arraycopy(ciphertext, 0, blob, 1 + iv.size, ciphertext.size)
            val encoded = Base64.encodeToString(blob, Base64.NO_WRAP)
            prefs.edit().putString(key, encoded).apply()
        }
    }

    private fun getEncryptedBytes(key: String): ByteArray? {
        synchronized(lock) {
            val encoded = prefs.getString(key, null) ?: return null
            return try {
                val blob = Base64.decode(encoded, Base64.NO_WRAP)
                if (blob.size < 2) return null
                val ivLen = blob[0].toInt() and 0xFF
                if (ivLen !in 12..16 || blob.size <= 1 + ivLen + 16) return null
                val iv = blob.copyOfRange(1, 1 + ivLen)
                val ciphertext = blob.copyOfRange(1 + ivLen, blob.size)
                val masterKey = getOrCreateKeystoreMasterKey()
                val cipher = Cipher.getInstance(AES_GCM_TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, masterKey, GCMParameterSpec(128, iv))
                cipher.doFinal(ciphertext)
            } catch (_: Exception) {
                prefs.edit().remove(key).apply()
                null
            }
        }
    }

    private fun getOrCreateKeystoreMasterKey(): SecretKey {
        val keyStore = KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }
        val existing = keyStore.getKey(KEYSTORE_ALIAS, null) as? SecretKey
        if (existing != null) {
            return existing
        }

        val keyGenerator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec = KeyGenParameterSpec.Builder(
            KEYSTORE_ALIAS,
            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT
        )
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setRandomizedEncryptionRequired(true)
            .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    companion object {
        private const val ANDROID_KEYSTORE = "AndroidKeyStore"
        private const val KEYSTORE_ALIAS = "flow_yandexmusic_vault_master_v1"
        private const val AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding"
        private const val PREFS_NAME = "flow_secure_vault"

        private const val KEY_OAUTH_TOKEN = "oauth_token"
        private const val KEY_USER_ID = "user_id"
        private const val KEY_OFFLINE_ENTITLEMENT = "offline_entitlement"
        private const val KEY_ROTOR_DIAGNOSTICS = "rotor_diagnostics"
        private const val KEY_DEVICE_ID = "device_id"
        private const val KEY_FLOWSYNC_DEVICE_ID = "flowsync_device_id"
        private const val KEY_FLOWSYNC_PAIRED_PEERS = "flowsync_paired_peers"
        private const val KEY_OFFLINE_AUDIO_RAW = "offline_audio_raw_key"
        private const val KEY_OFFLINE_META_RAW = "offline_meta_raw_key"
    }
}
