package com.flow.yandexmusic.audio.output

import androidx.annotation.OptIn
import androidx.media3.common.util.UnstableApi

import android.content.Context
import android.media.AudioAttributes as AndroidAudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.annotation.RequiresApi
import androidx.compose.runtime.Immutable
import androidx.media3.exoplayer.ExoPlayer
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Immutable
enum class AudioDeviceKind(val label: String) {
    USB_DAC("USB DAC"),
    WIRED("Проводные"),
    BLUETOOTH("Bluetooth"),
    SPEAKER("Динамик"),
    OTHER("Аудиоустройство")
}

@Immutable
data class AudioOutputDeviceUi(
    val id: Int,
    val name: String,
    val kind: AudioDeviceKind,
    val isUsb: Boolean,
    val supportedRatesHz: List<Int>,
    val supportsBitPerfectApi34: Boolean,
    val deviceInfo: AudioDeviceInfo? = null
)

@Immutable
data class BitPerfectStatus(
    val isBitPerfectActive: Boolean = false,
    val isFixedVolumeActive: Boolean = false,
    val activeSampleRateHz: Int? = null,
    val formatDescription: String? = null,
    val statusMessage: String = "Системный микшер Android"
)

/**
 * Monitors audio output devices via AudioDeviceCallback (including USB DAC hot-plug),
 * selects preferred output device on ExoPlayer, and manages Android 14+ (API 34+)
 * Bit-Perfect USB AudioMixerAttributes cleanly with honest fallback on older Android versions.
 */
@Singleton
class AndroidAudioDeviceManager @Inject constructor(
    @ApplicationContext private val context: Context
) {
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private val _availableDevices = MutableStateFlow<List<AudioOutputDeviceUi>>(emptyList())
    val availableDevices: StateFlow<List<AudioOutputDeviceUi>> = _availableDevices.asStateFlow()

    private val _selectedDeviceId = MutableStateFlow<Int?>(null)
    val selectedDeviceId: StateFlow<Int?> = _selectedDeviceId.asStateFlow()

    private val _bitPerfectStatus = MutableStateFlow(BitPerfectStatus())
    val bitPerfectStatus: StateFlow<BitPerfectStatus> = _bitPerfectStatus.asStateFlow()

    @Volatile
    private var usbBitPerfectRequested: Boolean = true

    @Volatile
    private var usbFixedVolumeRequested: Boolean = false

    @Volatile
    private var activeTargetSampleRateHz: Int = 44_100

    private var activeBitPerfectDevice: AudioDeviceInfo? = null
    private var onPlaybackRoutingChanged: ((AudioDeviceInfo?) -> Unit)? = null
    var onAudioDevicesChanged: (() -> Unit)? = null

    private val mediaAudioAttributes: AndroidAudioAttributes by lazy {
        AndroidAudioAttributes.Builder()
            .setUsage(AndroidAudioAttributes.USAGE_MEDIA)
            .setContentType(AndroidAudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshDevicesAndApplyPolicy()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            val removedIds = removedDevices?.map { it.id }?.toSet().orEmpty()
            if (_selectedDeviceId.value in removedIds) {
                _selectedDeviceId.value = null
            }
            if (activeBitPerfectDevice?.id in removedIds) {
                clearBitPerfectAttributes()
            }
            refreshDevicesAndApplyPolicy()
        }
    }

    init {
        audioManager?.registerAudioDeviceCallback(deviceCallback, mainHandler)
        refreshDevices()
    }

    fun setRoutingListener(listener: (AudioDeviceInfo?) -> Unit) {
        onPlaybackRoutingChanged = listener
        listener(resolvePreferredDeviceInfo())
    }

    fun configurePolicy(
        preferredDeviceId: Int?,
        bitPerfectEnabled: Boolean,
        fixedVolumeEnabled: Boolean
    ) {
        _selectedDeviceId.value = preferredDeviceId
        usbBitPerfectRequested = bitPerfectEnabled
        usbFixedVolumeRequested = fixedVolumeEnabled
        refreshDevicesAndApplyPolicy()
    }

    fun updateTrackSampleRate(sampleRateHz: Int) {
        if (sampleRateHz <= 0 || sampleRateHz == activeTargetSampleRateHz) return
        activeTargetSampleRateHz = sampleRateHz
        applyBitPerfectPolicy()
    }

    fun refreshDevices() {
        val manager = audioManager ?: return
        val outputs = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
        val mapped = outputs.mapNotNull { info ->
            val kind = classifyDevice(info) ?: return@mapNotNull null
            val rates = info.sampleRates.filter { it > 0 }.sorted().distinct()
            val usb = kind == AudioDeviceKind.USB_DAC
            val supportsBp = if (usb && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                Api34Helper.hasBitPerfectSupport(manager, info)
            } else {
                false
            }
            val label = buildDeviceDisplayName(info, kind)
            AudioOutputDeviceUi(
                id = info.id,
                name = label,
                kind = kind,
                isUsb = usb,
                supportedRatesHz = rates,
                supportsBitPerfectApi34 = supportsBp,
                deviceInfo = info
            )
        }.distinctBy { it.id }
            .sortedWith(compareByDescending<AudioOutputDeviceUi> { it.isUsb }.thenBy { it.kind.ordinal })

        _availableDevices.value = mapped
    }

    fun resolvePreferredDeviceInfo(): AudioDeviceInfo? {
        val targetId = _selectedDeviceId.value
        val currentList = _availableDevices.value
        if (targetId != null) {
            return currentList.firstOrNull { it.id == targetId }?.deviceInfo
        }
        // When USB DAC is plugged in and auto-routing is desired, prefer it automatically
        return currentList.firstOrNull { it.isUsb }?.deviceInfo
    }

    @OptIn(UnstableApi::class)
    fun applyToPlayer(player: ExoPlayer) {
        val target = resolvePreferredDeviceInfo()
        runCatching {
            player.setPreferredAudioDevice(target)
        }
    }

    private fun refreshDevicesAndApplyPolicy() {
        refreshDevices()
        onPlaybackRoutingChanged?.invoke(resolvePreferredDeviceInfo())
        applyBitPerfectPolicy()
        onAudioDevicesChanged?.invoke()
    }

    private fun applyBitPerfectPolicy() {
        val targetDevice = resolvePreferredDeviceInfo()
        val isUsbTarget = targetDevice != null && isUsbDevice(targetDevice)

        if (!isUsbTarget) {
            clearBitPerfectAttributes()
            _bitPerfectStatus.value = BitPerfectStatus(
                isBitPerfectActive = false,
                isFixedVolumeActive = false,
                statusMessage = if (targetDevice != null) {
                    "Вывод: ${buildDeviceDisplayName(targetDevice, classifyDevice(targetDevice) ?: AudioDeviceKind.OTHER)}"
                } else {
                    "Системный микшер Android"
                }
            )
            return
        }

        if (!usbBitPerfectRequested) {
            clearBitPerfectAttributes()
            _bitPerfectStatus.value = BitPerfectStatus(
                isBitPerfectActive = false,
                isFixedVolumeActive = false,
                statusMessage = "USB DAC через системный микшер (Bit-Perfect выключен)"
            )
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            _bitPerfectStatus.value = BitPerfectStatus(
                isBitPerfectActive = false,
                isFixedVolumeActive = false,
                statusMessage = "Android ${Build.VERSION.RELEASE}: Bit-Perfect USB требует Android 14+ (используется системный микшер)"
            )
            return
        }

        val manager = audioManager ?: return
        val result = Api34Helper.applyBestBitPerfectAttributes(
            audioManager = manager,
            attributes = mediaAudioAttributes,
            deviceInfo = targetDevice!!,
            targetSampleRateHz = activeTargetSampleRateHz
        )

        if (result != null) {
            activeBitPerfectDevice = targetDevice
            val fmt = result.format
            val rate = fmt.sampleRate
            val encLabel = encodingLabel(fmt.encoding)
            _bitPerfectStatus.value = BitPerfectStatus(
                isBitPerfectActive = true,
                isFixedVolumeActive = usbFixedVolumeRequested,
                activeSampleRateHz = rate,
                formatDescription = "$encLabel · ${rate / 1000.0} kHz",
                statusMessage = "Bit-Perfect USB DAC (${rate} Hz · $encLabel)"
            )
        } else {
            clearBitPerfectAttributes()
            _bitPerfectStatus.value = BitPerfectStatus(
                isBitPerfectActive = false,
                isFixedVolumeActive = false,
                statusMessage = "Подключённый USB ЦАП не поддерживает системный Bit-Perfect (используется системный микшер)"
            )
        }
    }

    private fun clearBitPerfectAttributes() {
        val prev = activeBitPerfectDevice
        activeBitPerfectDevice = null
        if (prev != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            audioManager?.let { Api34Helper.clear(it, mediaAudioAttributes, prev) }
        }
    }

    private fun isUsbDevice(info: AudioDeviceInfo): Boolean =
        info.type == AudioDeviceInfo.TYPE_USB_DEVICE || info.type == AudioDeviceInfo.TYPE_USB_HEADSET

    private fun classifyDevice(info: AudioDeviceInfo): AudioDeviceKind? {
        if (!info.isSink) return null
        return when (info.type) {
            AudioDeviceInfo.TYPE_USB_DEVICE,
            AudioDeviceInfo.TYPE_USB_HEADSET -> AudioDeviceKind.USB_DAC
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_LINE_DIGITAL -> AudioDeviceKind.WIRED
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER -> AudioDeviceKind.BLUETOOTH
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> AudioDeviceKind.SPEAKER
            AudioDeviceInfo.TYPE_HDMI,
            AudioDeviceInfo.TYPE_HDMI_ARC,
            AudioDeviceInfo.TYPE_HDMI_EARC -> AudioDeviceKind.OTHER
            else -> null
        }
    }

    private fun buildDeviceDisplayName(info: AudioDeviceInfo, kind: AudioDeviceKind): String {
        val prod = info.productName?.toString()?.trim().orEmpty()
        return if (prod.isNotBlank() && !prod.equals("Android", ignoreCase = true)) {
            "$prod (${kind.label})"
        } else {
            kind.label
        }
    }

    private fun encodingLabel(encoding: Int): String = when (encoding) {
        AudioFormat.ENCODING_PCM_32BIT -> "PCM 32-bit"
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> "PCM 24-bit"
        AudioFormat.ENCODING_PCM_FLOAT -> "PCM Float32"
        AudioFormat.ENCODING_PCM_16BIT -> "PCM 16-bit"
        else -> "PCM"
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private object Api34Helper {
        fun hasBitPerfectSupport(audioManager: AudioManager, device: AudioDeviceInfo): Boolean {
            return runCatching {
                audioManager.getSupportedMixerAttributes(device)
                    .any { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
            }.getOrDefault(false)
        }

        fun applyBestBitPerfectAttributes(
            audioManager: AudioManager,
            attributes: AndroidAudioAttributes,
            deviceInfo: AudioDeviceInfo,
            targetSampleRateHz: Int
        ): AudioMixerAttributes? {
            return runCatching {
                val bitPerfectList = audioManager.getSupportedMixerAttributes(deviceInfo)
                    .filter { it.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT }
                if (bitPerfectList.isEmpty()) return null

                val chosen = selectBestMixerAttribute(bitPerfectList, targetSampleRateHz) ?: return null
                val applied = audioManager.setPreferredMixerAttributes(attributes, deviceInfo, chosen)
                if (applied) chosen else null
            }.getOrNull()
        }

        fun clear(
            audioManager: AudioManager,
            attributes: AndroidAudioAttributes,
            deviceInfo: AudioDeviceInfo
        ) {
            runCatching {
                audioManager.clearPreferredMixerAttributes(attributes, deviceInfo)
            }
        }

        private fun selectBestMixerAttribute(
            candidates: List<AudioMixerAttributes>,
            targetRate: Int
        ): AudioMixerAttributes? {
            val ranked = candidates.sortedWith(
                compareBy<AudioMixerAttributes> { matchScore(it.format.sampleRate, targetRate) }
                    .thenBy { it.format.sampleRate }
                    .thenByDescending { bitDepthScore(it.format.encoding) }
            )
            return ranked.firstOrNull()
        }

        private fun matchScore(rate: Int, target: Int): Int {
            if (rate == target) return 0
            if (target > 0 && rate > target && rate % target == 0) {
                val mult = rate / target
                if (mult == 2 || mult == 4 || mult == 8) return 1
            }
            if (rate >= target) return 2
            return 3
        }

        private fun bitDepthScore(encoding: Int): Int = when (encoding) {
            AudioFormat.ENCODING_PCM_32BIT -> 4
            AudioFormat.ENCODING_PCM_FLOAT -> 3
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 2
            AudioFormat.ENCODING_PCM_16BIT -> 1
            else -> 0
        }
    }
}
