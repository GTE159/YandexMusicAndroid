package com.flow.yandexmusic.data.local

import android.content.Context
import androidx.compose.runtime.Immutable
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.doublePreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.flow.yandexmusic.domain.model.YMAudioCodecPreference
import com.flow.yandexmusic.domain.model.YMAudioQualityPreset
import com.flow.yandexmusic.domain.model.YMRotorAPIMode
import com.flow.yandexmusic.sync.FlowSyncTransportMode
import com.flow.yandexmusic.sync.HeadphoneMode
import com.flow.yandexmusic.ui.theme.YMAppTheme
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import java.util.Locale
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.abs
import kotlin.math.round

private val Context.flowSettingsDataStore: DataStore<Preferences> by preferencesDataStore(name = "flow_settings")

@Immutable
data class FlowUserSettings(
    val theme: YMAppTheme = YMAppTheme.DARK,
    val audioQualityPreset: YMAudioQualityPreset = YMAudioQualityPreset.LOSSLESS,
    val audioCodecPreference: YMAudioCodecPreference = YMAudioCodecPreference.ANY,
    val crossfadeDurationSec: Double = 0.0,
    val preloadAllFavoritesInBackground: Boolean = false,
    val imageMemoryCacheMB: Int = 32,
    val offlineQualityPreset: YMAudioQualityPreset = YMAudioQualityPreset.HIGH_320,
    val offlineCacheLimitGB: Int = 5,
    val offlineCustomCacheLimitGB: Double = 15.0,
    val preferredAudioDeviceId: Int? = null,
    val usbBitPerfectEnabled: Boolean = true,
    val usbFixedVolumeEnabled: Boolean = false,
    val showAiCreditsBadges: Boolean = true,
    val rotorApiMode: YMRotorAPIMode = YMRotorAPIMode.AUTO,
    val eqEnabled: Boolean = false,
    val eqPresetId: String = "flat",
    val eqPreampDb: Float = 0f,
    val eqBandsDb: List<Float> = List(10) { 0f },
    val flowSyncEnabled: Boolean = true,
    val flowSyncTransportMode: FlowSyncTransportMode = FlowSyncTransportMode.AUTO,
    val flowSyncHeadphoneMode: HeadphoneMode = HeadphoneMode.SINGLE_POINT_AUTO,
    val flowSyncPauseMacOnCall: Boolean = false,
    val flowSyncPreferredMacDeviceId: String? = null,
    val flowSyncPreferredMacName: String? = null,
    val flowSyncPreferredMacHost: String? = null,
    val flowSyncPreferredMacPort: Int = 0,
    val flowSyncPreferredMacAddress: String? = null
) {
    fun effectiveOfflineStorageLimitBytes(availableDiskBytes: Long?): Long {
        val selectedGb: Double = when {
            offlineCacheLimitGB == -1 -> offlineCustomCacheLimitGB.coerceIn(0.5, 500.0)
            offlineCacheLimitGB > 0 -> offlineCacheLimitGB.toDouble()
            else -> {
                val diskBytes = availableDiskBytes ?: return 5L * BYTES_PER_GB
                return (diskBytes / 2L).coerceAtLeast(512L * 1024L * 1024L)
            }
        }
        return round(selectedGb * BYTES_PER_GB).toLong().coerceAtLeast(512L * 1024L * 1024L)
    }

    fun formattedOfflineLimitLabel(): String {
        return when {
            offlineCacheLimitGB == 0 -> "Авто (до 50% диска)"
            offlineCacheLimitGB == -1 -> "${formatGb(offlineCustomCacheLimitGB)} ГБ (своё)"
            else -> "$offlineCacheLimitGB ГБ"
        }
    }

    companion object {
        const val BYTES_PER_GB = 1024L * 1024L * 1024L
        val IMAGE_CACHE_OPTIONS_MB = listOf(16, 32, 48, 64)
        val OFFLINE_LIMIT_OPTIONS_GB = listOf(2, 5, 10, 20, 0, -1)

        fun formatGb(gb: Double): String {
            val clamped = gb.coerceIn(0.5, 500.0)
            val rounded = round(clamped * 10.0) / 10.0
            return if (abs(rounded - round(rounded)) < 0.05) {
                round(rounded).toInt().toString()
            } else {
                String.format(Locale.US, "%.1f", rounded)
            }
        }
    }
}

@Singleton
class SettingsDataStore @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val dataStore = context.flowSettingsDataStore

    val settingsFlow: Flow<FlowUserSettings> = dataStore.data.map { prefs ->
        val rawBands = prefs[Keys.EQ_BANDS]
            ?.split(',')
            ?.mapNotNull { it.trim().toFloatOrNull()?.coerceIn(-12f, 12f) }
            ?.take(10)
            ?.let { parsed ->
                if (parsed.size == 10) parsed else List(10) { i -> parsed.getOrElse(i) { 0f } }
            }
            ?: List(10) { 0f }

        val imgCache = prefs[Keys.IMAGE_CACHE_MB]?.takeIf { it in FlowUserSettings.IMAGE_CACHE_OPTIONS_MB } ?: 32

        FlowUserSettings(
            theme = prefs[Keys.THEME]?.let { raw -> YMAppTheme.entries.firstOrNull { it.rawValue == raw } }
                ?: YMAppTheme.DARK,
            audioQualityPreset = prefs[Keys.AUDIO_QUALITY]?.let { raw ->
                YMAudioQualityPreset.entries.firstOrNull { it.rawValue == raw }
            } ?: YMAudioQualityPreset.LOSSLESS,
            audioCodecPreference = prefs[Keys.AUDIO_CODEC]?.let { raw ->
                YMAudioCodecPreference.entries.firstOrNull { it.rawValue == raw }
            } ?: YMAudioCodecPreference.ANY,
            crossfadeDurationSec = (prefs[Keys.CROSSFADE_SEC] ?: 0.0).coerceIn(0.0, 12.0),
            preloadAllFavoritesInBackground = prefs[Keys.PRELOAD_FAVORITES] ?: false,
            imageMemoryCacheMB = imgCache,
            offlineQualityPreset = prefs[Keys.OFFLINE_QUALITY]?.let { raw ->
                YMAudioQualityPreset.entries.firstOrNull { it.rawValue == raw }
            } ?: YMAudioQualityPreset.HIGH_320,
            offlineCacheLimitGB = prefs[Keys.OFFLINE_LIMIT_GB] ?: 5,
            offlineCustomCacheLimitGB = (prefs[Keys.OFFLINE_CUSTOM_LIMIT_GB] ?: 15.0).coerceIn(0.5, 500.0),
            preferredAudioDeviceId = prefs[Keys.PREFERRED_AUDIO_DEVICE_ID]?.takeIf { it > 0 },
            usbBitPerfectEnabled = prefs[Keys.USB_BIT_PERFECT] ?: true,
            usbFixedVolumeEnabled = prefs[Keys.USB_FIXED_VOLUME] ?: false,
            showAiCreditsBadges = prefs[Keys.SHOW_AI_BADGES] ?: true,
            rotorApiMode = prefs[Keys.ROTOR_API_MODE]?.let { raw ->
                YMRotorAPIMode.entries.firstOrNull { it.rawValue == raw }
            } ?: YMRotorAPIMode.AUTO,
            eqEnabled = prefs[Keys.EQ_ENABLED] ?: false,
            eqPresetId = prefs[Keys.EQ_PRESET_ID] ?: "flat",
            eqPreampDb = (prefs[Keys.EQ_PREAMP_DB] ?: 0f).coerceIn(-12f, 12f),
            eqBandsDb = rawBands,
            flowSyncEnabled = prefs[Keys.FLOWSYNC_ENABLED] ?: true,
            flowSyncTransportMode = FlowSyncTransportMode.fromRawValue(prefs[Keys.FLOWSYNC_TRANSPORT_MODE]),
            flowSyncHeadphoneMode = HeadphoneMode.fromRawValue(prefs[Keys.FLOWSYNC_HEADPHONE_MODE]),
            flowSyncPauseMacOnCall = prefs[Keys.FLOWSYNC_PAUSE_MAC_ON_CALL] ?: false,
            flowSyncPreferredMacDeviceId = prefs[Keys.FLOWSYNC_PREFERRED_MAC_ID],
            flowSyncPreferredMacName = prefs[Keys.FLOWSYNC_PREFERRED_MAC_NAME],
            flowSyncPreferredMacHost = prefs[Keys.FLOWSYNC_PREFERRED_MAC_HOST],
            flowSyncPreferredMacPort = prefs[Keys.FLOWSYNC_PREFERRED_MAC_PORT] ?: 0,
            flowSyncPreferredMacAddress = prefs[Keys.FLOWSYNC_PREFERRED_MAC_ADDR]
        )
    }

    suspend fun current(): FlowUserSettings = settingsFlow.first()

    suspend fun setTheme(theme: YMAppTheme) {
        dataStore.edit { it[Keys.THEME] = theme.rawValue }
    }

    suspend fun setAudioQuality(preset: YMAudioQualityPreset) {
        dataStore.edit { it[Keys.AUDIO_QUALITY] = preset.rawValue }
    }

    suspend fun setAudioCodec(codec: YMAudioCodecPreference) {
        dataStore.edit { it[Keys.AUDIO_CODEC] = codec.rawValue }
    }

    suspend fun setCrossfadeSeconds(seconds: Double) {
        dataStore.edit { it[Keys.CROSSFADE_SEC] = seconds.coerceIn(0.0, 12.0) }
    }

    suspend fun setPreloadAllFavoritesInBackground(enabled: Boolean) {
        dataStore.edit { it[Keys.PRELOAD_FAVORITES] = enabled }
    }

    suspend fun setImageMemoryCacheMB(mb: Int) {
        val clamped = if (mb in FlowUserSettings.IMAGE_CACHE_OPTIONS_MB) mb else 15
        dataStore.edit { it[Keys.IMAGE_CACHE_MB] = clamped }
    }

    suspend fun setOfflineQuality(preset: YMAudioQualityPreset) {
        dataStore.edit { it[Keys.OFFLINE_QUALITY] = preset.rawValue }
    }

    suspend fun setOfflineCacheLimitGB(limitGb: Int) {
        dataStore.edit { it[Keys.OFFLINE_LIMIT_GB] = limitGb }
    }

    suspend fun setOfflineCustomCacheLimitGB(gb: Double) {
        val clamped = gb.coerceIn(0.5, 500.0)
        dataStore.edit {
            it[Keys.OFFLINE_CUSTOM_LIMIT_GB] = clamped
            it[Keys.OFFLINE_LIMIT_GB] = -1
        }
    }

    suspend fun setPreferredAudioDeviceId(deviceId: Int?) {
        dataStore.edit {
            if (deviceId == null || deviceId <= 0) {
                it.remove(Keys.PREFERRED_AUDIO_DEVICE_ID)
            } else {
                it[Keys.PREFERRED_AUDIO_DEVICE_ID] = deviceId
            }
        }
    }

    suspend fun setUsbBitPerfectEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.USB_BIT_PERFECT] = enabled }
    }

    suspend fun setUsbFixedVolumeEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.USB_FIXED_VOLUME] = enabled }
    }

    suspend fun setShowAiCreditsBadges(enabled: Boolean) {
        dataStore.edit { it[Keys.SHOW_AI_BADGES] = enabled }
    }

    suspend fun setRotorApiMode(mode: YMRotorAPIMode) {
        dataStore.edit { it[Keys.ROTOR_API_MODE] = mode.rawValue }
    }

    suspend fun saveEqualizer(
        enabled: Boolean,
        presetId: String,
        preampDb: Float,
        bandsDb: List<Float>
    ) {
        val sanitized = List(10) { idx ->
            bandsDb.getOrElse(idx) { 0f }.coerceIn(-12f, 12f)
        }
        dataStore.edit {
            it[Keys.EQ_ENABLED] = enabled
            it[Keys.EQ_PRESET_ID] = presetId
            it[Keys.EQ_PREAMP_DB] = preampDb.coerceIn(-12f, 12f)
            it[Keys.EQ_BANDS] = sanitized.joinToString(",") { b ->
                String.format(Locale.US, "%.2f", b)
            }
        }
    }

    suspend fun setFlowSyncEnabled(enabled: Boolean) {
        dataStore.edit { it[Keys.FLOWSYNC_ENABLED] = enabled }
    }

    suspend fun setFlowSyncTransportMode(mode: FlowSyncTransportMode) {
        dataStore.edit { it[Keys.FLOWSYNC_TRANSPORT_MODE] = mode.rawValue }
    }

    suspend fun setFlowSyncHeadphoneMode(mode: HeadphoneMode) {
        dataStore.edit { it[Keys.FLOWSYNC_HEADPHONE_MODE] = mode.rawValue }
    }

    suspend fun setFlowSyncPauseMacOnCall(enabled: Boolean) {
        dataStore.edit { it[Keys.FLOWSYNC_PAUSE_MAC_ON_CALL] = enabled }
    }

    suspend fun savePreferredMacEndpoint(
        deviceId: String?,
        name: String?,
        host: String?,
        port: Int,
        macAddress: String?
    ) {
        dataStore.edit {
            if (deviceId.isNullOrBlank()) it.remove(Keys.FLOWSYNC_PREFERRED_MAC_ID)
            else it[Keys.FLOWSYNC_PREFERRED_MAC_ID] = deviceId

            if (name.isNullOrBlank()) it.remove(Keys.FLOWSYNC_PREFERRED_MAC_NAME)
            else it[Keys.FLOWSYNC_PREFERRED_MAC_NAME] = name

            if (host.isNullOrBlank()) it.remove(Keys.FLOWSYNC_PREFERRED_MAC_HOST)
            else it[Keys.FLOWSYNC_PREFERRED_MAC_HOST] = host

            if (port <= 0) it.remove(Keys.FLOWSYNC_PREFERRED_MAC_PORT)
            else it[Keys.FLOWSYNC_PREFERRED_MAC_PORT] = port

            if (macAddress.isNullOrBlank()) it.remove(Keys.FLOWSYNC_PREFERRED_MAC_ADDR)
            else it[Keys.FLOWSYNC_PREFERRED_MAC_ADDR] = macAddress
        }
    }

    private object Keys {
        val THEME = stringPreferencesKey("theme")
        val AUDIO_QUALITY = stringPreferencesKey("audio_quality_preset")
        val AUDIO_CODEC = stringPreferencesKey("audio_codec_preference")
        val CROSSFADE_SEC = doublePreferencesKey("crossfade_duration_sec")
        val PRELOAD_FAVORITES = booleanPreferencesKey("preload_all_favorites")
        val IMAGE_CACHE_MB = intPreferencesKey("image_memory_cache_mb")
        val OFFLINE_QUALITY = stringPreferencesKey("offline_quality_preset")
        val OFFLINE_LIMIT_GB = intPreferencesKey("offline_cache_limit_gb")
        val OFFLINE_CUSTOM_LIMIT_GB = doublePreferencesKey("offline_custom_limit_gb")
        val PREFERRED_AUDIO_DEVICE_ID = intPreferencesKey("preferred_audio_device_id")
        val USB_BIT_PERFECT = booleanPreferencesKey("usb_bit_perfect_enabled")
        val USB_FIXED_VOLUME = booleanPreferencesKey("usb_fixed_volume_enabled")
        val SHOW_AI_BADGES = booleanPreferencesKey("show_ai_credits_badges")
        val ROTOR_API_MODE = stringPreferencesKey("rotor_api_mode")
        val EQ_ENABLED = booleanPreferencesKey("eq_enabled")
        val EQ_PRESET_ID = stringPreferencesKey("eq_preset_id")
        val EQ_PREAMP_DB = floatPreferencesKey("eq_preamp_db")
        val EQ_BANDS = stringPreferencesKey("eq_bands_db")
        val FLOWSYNC_ENABLED = booleanPreferencesKey("flowsync_enabled")
        val FLOWSYNC_TRANSPORT_MODE = stringPreferencesKey("flowsync_transport_mode")
        val FLOWSYNC_HEADPHONE_MODE = stringPreferencesKey("flowsync_headphone_mode")
        val FLOWSYNC_PAUSE_MAC_ON_CALL = booleanPreferencesKey("flowsync_pause_mac_on_call")
        val FLOWSYNC_PREFERRED_MAC_ID = stringPreferencesKey("flowsync_preferred_mac_id")
        val FLOWSYNC_PREFERRED_MAC_NAME = stringPreferencesKey("flowsync_preferred_mac_name")
        val FLOWSYNC_PREFERRED_MAC_HOST = stringPreferencesKey("flowsync_preferred_mac_host")
        val FLOWSYNC_PREFERRED_MAC_PORT = intPreferencesKey("flowsync_preferred_mac_port")
        val FLOWSYNC_PREFERRED_MAC_ADDR = stringPreferencesKey("flowsync_preferred_mac_addr")
    }
}
