@file:OptIn(kotlinx.serialization.ExperimentalSerializationApi::class)

package com.flow.yandexmusic.sync

import androidx.compose.runtime.Immutable
import com.flow.yandexmusic.audio.output.AudioDeviceKind
import com.flow.yandexmusic.audio.state.FlowRepeatMode
import com.flow.yandexmusic.domain.model.YMAlbum
import com.flow.yandexmusic.domain.model.YMArtist
import com.flow.yandexmusic.domain.model.YMRotorAPIMode
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMWaveContext
import com.flow.yandexmusic.domain.model.YMWaveTuningSignal
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put
import java.util.UUID

object FlowSyncConstants {
    const val PROTOCOL_VERSION: Int = 1
    const val SERVICE_TYPE: String = "_flowsync._tcp."
    const val SERVICE_TYPE_NO_TRAILING_DOT: String = "_flowsync._tcp"
    const val PIN_TTL_SECONDS: Long = 120L
    const val QUEUE_WINDOW_BACK: Int = 5
    const val QUEUE_WINDOW_AHEAD: Int = 25
    const val MAX_EXCLUDED_TRACK_IDS: Int = 30
    const val MAX_RECENT_SEEN_TRACK_IDS: Int = 100
    const val CLOSE_CODE_UNAUTHORIZED: Int = 4001
    const val CLOSE_CODE_ACCOUNT_MISMATCH: Int = 4002
    const val CLOSE_CODE_AUTH_TIMEOUT: Int = 4003

    // FlowSync v2 BLE GATT UUIDs
    const val BLE_SERVICE_UUID: String = "F1050001-464C-4F57-5359-4E4356320000"
    const val BLE_RX_CHARACTERISTIC_UUID: String = "F1050002-464C-4F57-5359-4E4356320000"
    const val BLE_TX_CHARACTERISTIC_UUID: String = "F1050003-464C-4F57-5359-4E4356320000"
    const val BLE_INFO_CHARACTERISTIC_UUID: String = "F1050004-464C-4F57-5359-4E4356320000"
    const val BLE_CCCD_UUID: String = "00002902-0000-1000-8000-00805F9B34FB"
    const val BLE_QUEUE_WINDOW_BACK: Int = 2
    const val BLE_QUEUE_WINDOW_AHEAD: Int = 10
}

@Serializable
enum class FlowSyncChannelKind(val rawValue: String) {
    @SerialName("none")
    NONE("none"),

    @SerialName("lan")
    LAN("lan"),

    @SerialName("ble")
    BLE("ble")
}

@Serializable
enum class FlowSyncTransportMode(
    val rawValue: String,
    val title: String,
    val subtitle: String
) {
    @SerialName("auto")
    AUTO(
        rawValue = "auto",
        title = "Авто (Wi-Fi + BLE)",
        subtitle = "Wi-Fi LAN в приоритете, автоматический переход на Bluetooth LE при потере сети"
    ),

    @SerialName("lanOnly")
    LAN_ONLY(
        rawValue = "lanOnly",
        title = "Только Wi-Fi",
        subtitle = "Классический режим FlowSync v1 только по локальной сети"
    ),

    @SerialName("bleOnly")
    BLE_ONLY(
        rawValue = "bleOnly",
        title = "Только Bluetooth LE",
        subtitle = "Прямое соединение с Mac по BLE GATT без Wi-Fi"
    );

    companion object {
        fun fromRawValue(raw: String?): FlowSyncTransportMode =
            entries.firstOrNull { it.rawValue == raw } ?: AUTO
    }
}

val FlowSyncJson: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
    explicitNulls = false
    isLenient = true
}

@Serializable
enum class FlowSyncMessageType(val rawValue: String) {
    @SerialName("pair_request")
    PAIR_REQUEST("pair_request"),

    @SerialName("pair_confirm")
    PAIR_CONFIRM("pair_confirm"),

    @SerialName("auth_challenge")
    AUTH_CHALLENGE("auth_challenge"),

    @SerialName("auth_response")
    AUTH_RESPONSE("auth_response"),

    @SerialName("auth_ok")
    AUTH_OK("auth_ok"),

    @SerialName("state_sync")
    STATE_SYNC("state_sync"),

    @SerialName("command")
    COMMAND("command"),

    @SerialName("handoff_prepare")
    HANDOFF_PREPARE("handoff_prepare"),

    @SerialName("handoff_ready")
    HANDOFF_READY("handoff_ready"),

    @SerialName("handoff_commit")
    HANDOFF_COMMIT("handoff_commit"),

    @SerialName("handoff_abort")
    HANDOFF_ABORT("handoff_abort"),

    @SerialName("saved_waves_sync")
    SAVED_WAVES_SYNC("saved_waves_sync"),

    @SerialName("audio_pool_sync")
    AUDIO_POOL_SYNC("audio_pool_sync"),

    @SerialName("ping")
    PING("ping"),

    @SerialName("pong")
    PONG("pong"),

    @SerialName("ack")
    ACK("ack"),

    @SerialName("error")
    ERROR("error"),

    @SerialName("asset_request")
    ASSET_REQUEST("asset_request"),

    @SerialName("asset_response")
    ASSET_RESPONSE("asset_response");

    companion object {
        fun fromRawValue(raw: String): FlowSyncMessageType? =
            entries.firstOrNull { it.rawValue == raw }
    }
}

sealed interface FlowSyncPayload {
    val messageType: FlowSyncMessageType

    data class PairRequest(val value: PairRequestPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.PAIR_REQUEST
    }

    data class PairConfirm(val value: PairConfirmPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.PAIR_CONFIRM
    }

    data class AuthChallenge(val value: AuthChallengePayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.AUTH_CHALLENGE
    }

    data class AuthResponse(val value: AuthResponsePayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.AUTH_RESPONSE
    }

    data class AuthOk(val value: AuthOkPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.AUTH_OK
    }

    data class StateSync(val value: PlaybackStateSnapshot) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.STATE_SYNC
    }

    data class Command(val value: CommandPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.COMMAND
    }

    data class HandoffPrepare(val value: HandoffPreparePayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.HANDOFF_PREPARE
    }

    data class HandoffReady(val value: HandoffReadyPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.HANDOFF_READY
    }

    data class HandoffCommit(val value: HandoffCommitPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.HANDOFF_COMMIT
    }

    data class HandoffAbort(val value: HandoffAbortPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.HANDOFF_ABORT
    }

    data class SavedWavesSync(val value: SavedWavesSyncPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.SAVED_WAVES_SYNC
    }

    data class AudioPoolSync(val value: AudioPoolSyncPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.AUDIO_POOL_SYNC
    }

    data class Ping(val value: PingPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.PING
    }

    data class Pong(val value: PongPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.PONG
    }

    data class Ack(val value: AckPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.ACK
    }

    data class Error(val value: ErrorPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.ERROR
    }

    data class AssetRequest(val value: AssetRequestPayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.ASSET_REQUEST
    }

    data class AssetResponse(val value: AssetResponsePayload) : FlowSyncPayload {
        override val messageType: FlowSyncMessageType = FlowSyncMessageType.ASSET_RESPONSE
    }
}

@Serializable(with = FlowSyncEnvelopeSerializer::class)
data class FlowSyncEnvelope(
    val v: Int = FlowSyncConstants.PROTOCOL_VERSION,
    val type: FlowSyncMessageType,
    val msgId: String = UUID.randomUUID().toString(),
    val replyTo: String? = null,
    val senderId: String,
    val stateRevision: Long = 0L,
    val sentAtMs: Long = System.currentTimeMillis(),
    val payload: FlowSyncPayload
) {
    companion object {
        fun of(
            senderId: String,
            payload: FlowSyncPayload,
            stateRevision: Long = 0L,
            replyTo: String? = null,
            msgId: String = UUID.randomUUID().toString(),
            sentAtMs: Long = System.currentTimeMillis()
        ): FlowSyncEnvelope = FlowSyncEnvelope(
            v = FlowSyncConstants.PROTOCOL_VERSION,
            type = payload.messageType,
            msgId = msgId,
            replyTo = replyTo,
            senderId = senderId,
            stateRevision = stateRevision,
            sentAtMs = sentAtMs,
            payload = payload
        )
    }
}

object FlowSyncEnvelopeSerializer : KSerializer<FlowSyncEnvelope> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("FlowSyncEnvelope") {
        element<Int>("v")
        element<String>("type")
        element<String>("msgId")
        element<String?>("replyTo", isOptional = true)
        element<String>("senderId")
        element<Long>("stateRevision")
        element<Long>("sentAtMs")
        element<JsonObject>("payload")
    }

    override fun deserialize(decoder: Decoder): FlowSyncEnvelope {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("FlowSyncEnvelope requires JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject for FlowSyncEnvelope")

        val v = obj["v"]?.jsonPrimitive?.int
            ?: throw SerializationException("Missing envelope field 'v'")
        val typeRaw = obj["type"]?.jsonPrimitive?.content
            ?: throw SerializationException("Missing envelope field 'type'")
        val type = FlowSyncMessageType.fromRawValue(typeRaw)
            ?: throw SerializationException("Unknown FlowSync message type: $typeRaw")
        val msgId = obj["msgId"]?.jsonPrimitive?.content
            ?: throw SerializationException("Missing envelope field 'msgId'")
        val replyTo = obj["replyTo"]?.takeUnless { it is JsonNull }?.jsonPrimitive?.content
        val senderId = obj["senderId"]?.jsonPrimitive?.content
            ?: throw SerializationException("Missing envelope field 'senderId'")
        val stateRevision = obj["stateRevision"]?.jsonPrimitive?.long
            ?: throw SerializationException("Missing envelope field 'stateRevision'")
        val sentAtMs = obj["sentAtMs"]?.jsonPrimitive?.long
            ?: throw SerializationException("Missing envelope field 'sentAtMs'")
        val payloadElem = obj["payload"]
            ?: throw SerializationException("Missing envelope field 'payload'")

        val json = jsonDecoder.json
        val payload: FlowSyncPayload = when (type) {
            FlowSyncMessageType.PAIR_REQUEST -> FlowSyncPayload.PairRequest(
                json.decodeFromJsonElement(PairRequestPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.PAIR_CONFIRM -> FlowSyncPayload.PairConfirm(
                json.decodeFromJsonElement(PairConfirmPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.AUTH_CHALLENGE -> FlowSyncPayload.AuthChallenge(
                json.decodeFromJsonElement(AuthChallengePayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.AUTH_RESPONSE -> FlowSyncPayload.AuthResponse(
                json.decodeFromJsonElement(AuthResponsePayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.AUTH_OK -> FlowSyncPayload.AuthOk(
                json.decodeFromJsonElement(AuthOkPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.STATE_SYNC -> FlowSyncPayload.StateSync(
                json.decodeFromJsonElement(PlaybackStateSnapshot.serializer(), payloadElem)
            )
            FlowSyncMessageType.COMMAND -> FlowSyncPayload.Command(
                json.decodeFromJsonElement(CommandPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.HANDOFF_PREPARE -> FlowSyncPayload.HandoffPrepare(
                json.decodeFromJsonElement(HandoffPreparePayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.HANDOFF_READY -> FlowSyncPayload.HandoffReady(
                json.decodeFromJsonElement(HandoffReadyPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.HANDOFF_COMMIT -> FlowSyncPayload.HandoffCommit(
                json.decodeFromJsonElement(HandoffCommitPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.HANDOFF_ABORT -> FlowSyncPayload.HandoffAbort(
                json.decodeFromJsonElement(HandoffAbortPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.SAVED_WAVES_SYNC -> FlowSyncPayload.SavedWavesSync(
                json.decodeFromJsonElement(SavedWavesSyncPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.AUDIO_POOL_SYNC -> FlowSyncPayload.AudioPoolSync(
                json.decodeFromJsonElement(AudioPoolSyncPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.PING -> FlowSyncPayload.Ping(
                json.decodeFromJsonElement(PingPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.PONG -> FlowSyncPayload.Pong(
                json.decodeFromJsonElement(PongPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.ACK -> FlowSyncPayload.Ack(
                json.decodeFromJsonElement(AckPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.ERROR -> FlowSyncPayload.Error(
                json.decodeFromJsonElement(ErrorPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.ASSET_REQUEST -> FlowSyncPayload.AssetRequest(
                json.decodeFromJsonElement(AssetRequestPayload.serializer(), payloadElem)
            )
            FlowSyncMessageType.ASSET_RESPONSE -> FlowSyncPayload.AssetResponse(
                json.decodeFromJsonElement(AssetResponsePayload.serializer(), payloadElem)
            )
        }

        return FlowSyncEnvelope(
            v = v,
            type = type,
            msgId = msgId,
            replyTo = replyTo,
            senderId = senderId,
            stateRevision = stateRevision,
            sentAtMs = sentAtMs,
            payload = payload
        )
    }

    override fun serialize(encoder: Encoder, value: FlowSyncEnvelope) {
        val jsonEncoder = encoder as? JsonEncoder
            ?: throw SerializationException("FlowSyncEnvelope requires JsonEncoder")
        val json = jsonEncoder.json
        val payloadElem = when (val p = value.payload) {
            is FlowSyncPayload.PairRequest -> json.encodeToJsonElement(PairRequestPayload.serializer(), p.value)
            is FlowSyncPayload.PairConfirm -> json.encodeToJsonElement(PairConfirmPayload.serializer(), p.value)
            is FlowSyncPayload.AuthChallenge -> json.encodeToJsonElement(AuthChallengePayload.serializer(), p.value)
            is FlowSyncPayload.AuthResponse -> json.encodeToJsonElement(AuthResponsePayload.serializer(), p.value)
            is FlowSyncPayload.AuthOk -> json.encodeToJsonElement(AuthOkPayload.serializer(), p.value)
            is FlowSyncPayload.StateSync -> json.encodeToJsonElement(PlaybackStateSnapshot.serializer(), p.value)
            is FlowSyncPayload.Command -> json.encodeToJsonElement(CommandPayload.serializer(), p.value)
            is FlowSyncPayload.HandoffPrepare -> json.encodeToJsonElement(HandoffPreparePayload.serializer(), p.value)
            is FlowSyncPayload.HandoffReady -> json.encodeToJsonElement(HandoffReadyPayload.serializer(), p.value)
            is FlowSyncPayload.HandoffCommit -> json.encodeToJsonElement(HandoffCommitPayload.serializer(), p.value)
            is FlowSyncPayload.HandoffAbort -> json.encodeToJsonElement(HandoffAbortPayload.serializer(), p.value)
            is FlowSyncPayload.SavedWavesSync -> json.encodeToJsonElement(SavedWavesSyncPayload.serializer(), p.value)
            is FlowSyncPayload.AudioPoolSync -> json.encodeToJsonElement(AudioPoolSyncPayload.serializer(), p.value)
            is FlowSyncPayload.Ping -> json.encodeToJsonElement(PingPayload.serializer(), p.value)
            is FlowSyncPayload.Pong -> json.encodeToJsonElement(PongPayload.serializer(), p.value)
            is FlowSyncPayload.Ack -> json.encodeToJsonElement(AckPayload.serializer(), p.value)
            is FlowSyncPayload.Error -> json.encodeToJsonElement(ErrorPayload.serializer(), p.value)
            is FlowSyncPayload.AssetRequest -> json.encodeToJsonElement(AssetRequestPayload.serializer(), p.value)
            is FlowSyncPayload.AssetResponse -> json.encodeToJsonElement(AssetResponsePayload.serializer(), p.value)
        }

        val obj = buildJsonObject {
            put("v", value.v)
            put("type", value.payload.messageType.rawValue)
            put("msgId", value.msgId)
            put("replyTo", value.replyTo?.let(::JsonPrimitive) ?: JsonNull)
            put("senderId", value.senderId)
            put("stateRevision", value.stateRevision)
            put("sentAtMs", value.sentAtMs)
            put("payload", payloadElem)
        }
        jsonEncoder.encodeJsonElement(obj)
    }
}

// MARK: - Pairing & Auth Payloads

@Serializable
data class PairRequestPayload(
    val deviceId: String,
    val deviceName: String,
    val uidHash: String,
    val macAddress: String? = null,
    val pin: String
)

@Serializable
data class PairConfirmPayload(
    val accepted: Boolean,
    val serverDeviceId: String? = null,
    val serverName: String? = null,
    val serverMacAddress: String? = null,
    val sharedSecret: String? = null,
    val reason: String? = null
)

@Serializable
data class AuthChallengePayload(
    val nonce: String,
    val serverDeviceId: String,
    val protocolVersion: Int = FlowSyncConstants.PROTOCOL_VERSION
)

@Serializable
data class AuthResponsePayload(
    val deviceId: String,
    val deviceName: String,
    val uidHash: String,
    val macAddress: String? = null,
    val hmac: String
)

@Immutable
@Serializable
data class FlowSyncCapabilities(
    val supportsBtHandoff: Boolean = true,
    val canToggleBluetoothPower: Boolean = true,
    val supportsWol: Boolean = true,
    val supportsLossless: Boolean = true,
    val supportsBleTransport: Boolean = false,
    val supportsAssetTransfer: Boolean = false,
    val bleL2capPsm: Int? = null
)

@Serializable
data class AuthOkPayload(
    val stateSnapshot: PlaybackStateSnapshot,
    val capabilities: FlowSyncCapabilities
)

// MARK: - Playback State Snapshot & DTOs

@Serializable
enum class FlowSyncRepeatMode(val rawValue: String) {
    @SerialName("off")
    OFF("off"),

    @SerialName("all")
    ALL("all"),

    @SerialName("one")
    ONE("one");

    fun toFlowRepeatMode(): FlowRepeatMode = when (this) {
        OFF -> FlowRepeatMode.OFF
        ALL -> FlowRepeatMode.ALL
        ONE -> FlowRepeatMode.ONE
    }

    companion object {
        fun fromFlowRepeatMode(mode: FlowRepeatMode): FlowSyncRepeatMode = when (mode) {
            FlowRepeatMode.OFF -> OFF
            FlowRepeatMode.ALL -> ALL
            FlowRepeatMode.ONE -> ONE
        }
    }
}

@Serializable
enum class AudioTransportKindDTO(val rawValue: String) {
    @SerialName("builtIn")
    BUILT_IN("builtIn"),

    @SerialName("usb")
    USB("usb"),

    @SerialName("bluetooth")
    BLUETOOTH("bluetooth"),

    @SerialName("other")
    OTHER("other");

    companion object {
        fun fromAudioDeviceKind(kind: AudioDeviceKind?): AudioTransportKindDTO = when (kind) {
            AudioDeviceKind.USB_DAC -> USB
            AudioDeviceKind.BLUETOOTH -> BLUETOOTH
            AudioDeviceKind.SPEAKER -> BUILT_IN
            AudioDeviceKind.WIRED, AudioDeviceKind.OTHER, null -> OTHER
        }
    }
}

@Immutable
@Serializable
data class AudioOutputInfoDTO(
    val deviceName: String,
    val transport: AudioTransportKindDTO,
    val codecDisplay: String? = null,
    val sampleRateHz: Int? = null,
    val bitDepth: Int? = null,
    val isBitPerfect: Boolean = false
) {
    companion object {
        val DEFAULT_BUILT_IN = AudioOutputInfoDTO(
            deviceName = "Built-in Output",
            transport = AudioTransportKindDTO.BUILT_IN,
            codecDisplay = null,
            sampleRateHz = null,
            bitDepth = null,
            isBitPerfect = false
        )
    }
}

@Immutable
@Serializable
data class SyncTrackDTO(
    val id: String,
    val albumId: String? = null,
    val title: String,
    val version: String? = null,
    val artistNames: List<String> = emptyList(),
    val artistIds: List<String> = emptyList(),
    val coverUri: String? = null,
    val durationMs: Long = 0L,
    val hasLyrics: Boolean = false,
    val isLiked: Boolean = false
) {
    fun toYMTrack(): YMTrack {
        val artists = artistNames.mapIndexed { index, name ->
            val artistId = artistIds.getOrNull(index) ?: "0"
            YMArtist(id = artistId, name = name)
        }
        val albums = albumId?.let { id ->
            listOf(YMAlbum(id = id, title = "", coverUri = coverUri))
        } ?: emptyList()

        return YMTrack(
            id = id,
            title = title,
            version = version,
            durationMs = if (durationMs > 0L) durationMs.toInt() else null,
            available = true,
            artists = artists,
            albums = albums,
            coverUri = coverUri,
            lyricsAvailable = hasLyrics
        )
    }

    companion object {
        fun fromTrack(
            track: YMTrack,
            hasLyrics: Boolean = track.hasLyrics,
            isLiked: Boolean = false
        ): SyncTrackDTO = SyncTrackDTO(
            id = track.id,
            albumId = track.primaryAlbumId,
            title = track.title,
            version = track.version,
            artistNames = track.artists.map { it.name },
            artistIds = track.artists.map { it.id },
            coverUri = track.effectiveCoverUri,
            durationMs = (track.durationMs ?: 0).coerceAtLeast(0).toLong(),
            hasLyrics = hasLyrics,
            isLiked = isLiked
        )
    }
}

@Serializable
enum class RotorProtocolModeDTO(val rawValue: String) {
    @SerialName("auto")
    AUTO("auto"),

    @SerialName("v2Only")
    V2_ONLY("v2Only"),

    @SerialName("v1Fallback")
    V1_FALLBACK("v1Fallback");

    fun toYMRotorAPIMode(): YMRotorAPIMode = when (this) {
        AUTO -> YMRotorAPIMode.AUTO
        V2_ONLY -> YMRotorAPIMode.V2_ONLY
        V1_FALLBACK -> YMRotorAPIMode.V1_FALLBACK
    }

    companion object {
        fun fromYMRotorAPIMode(mode: YMRotorAPIMode): RotorProtocolModeDTO = when (mode) {
            YMRotorAPIMode.AUTO -> AUTO
            YMRotorAPIMode.V2_ONLY -> V2_ONLY
            YMRotorAPIMode.V1_FALLBACK -> V1_FALLBACK
        }
    }
}

@Serializable
enum class WaveTuningSignalDTO(val rawValue: String) {
    @SerialName("moreLikeThis")
    MORE_LIKE_THIS("moreLikeThis"),

    @SerialName("lessLikeThis")
    LESS_LIKE_THIS("lessLikeThis"),

    @SerialName("moreDiversity")
    MORE_DIVERSITY("moreDiversity");

    fun toYMWaveTuningSignal(): YMWaveTuningSignal = when (this) {
        MORE_LIKE_THIS -> YMWaveTuningSignal.MORE_LIKE_THIS
        LESS_LIKE_THIS -> YMWaveTuningSignal.LESS_LIKE_THIS
        MORE_DIVERSITY -> YMWaveTuningSignal.MORE_DIVERSITY
    }

    companion object {
        fun fromYMWaveTuningSignal(signal: YMWaveTuningSignal): WaveTuningSignalDTO = when (signal) {
            YMWaveTuningSignal.MORE_LIKE_THIS -> MORE_LIKE_THIS
            YMWaveTuningSignal.LESS_LIKE_THIS -> LESS_LIKE_THIS
            YMWaveTuningSignal.MORE_DIVERSITY -> MORE_DIVERSITY
        }
    }
}

@Immutable
@Serializable
data class WaveContextDTO(
    val title: String,
    val subtitle: String,
    val seeds: List<String>,
    val fallbackStationId: String = "user:onyourwave",
    val idForFrom: String? = null,
    val fallbackTrackSeeds: List<String> = emptyList()
) {
    fun toWaveContext(): YMWaveContext = YMWaveContext(
        title = title,
        subtitle = subtitle,
        seeds = seeds.ifEmpty { listOf("user:onyourwave") },
        fallbackStationId = fallbackStationId.ifBlank { "user:onyourwave" },
        idForFrom = idForFrom,
        fallbackTrackSeeds = fallbackTrackSeeds
    )

    companion object {
        fun fromWaveContext(context: YMWaveContext): WaveContextDTO = WaveContextDTO(
            title = context.title,
            subtitle = context.subtitle,
            seeds = context.seeds,
            fallbackStationId = context.fallbackStationId,
            idForFrom = context.idForFrom,
            fallbackTrackSeeds = context.fallbackTrackSeeds
        )
    }
}

@Immutable
@Serializable
data class RotorSyncDTO(
    val isWaveActive: Boolean,
    val protocolMode: RotorProtocolModeDTO = RotorProtocolModeDTO.AUTO,
    val sessionId: String? = null,
    val batchId: String? = null,
    val context: WaveContextDTO,
    val vibe: String = "default",
    val activeSavedWaveId: String? = null,
    val excludedTrackIds: List<String> = emptyList(),
    val recentSeenTrackIds: List<String> = emptyList()
) {
    fun capped(): RotorSyncDTO = copy(
        excludedTrackIds = excludedTrackIds.takeLast(FlowSyncConstants.MAX_EXCLUDED_TRACK_IDS),
        recentSeenTrackIds = recentSeenTrackIds.takeLast(FlowSyncConstants.MAX_RECENT_SEEN_TRACK_IDS)
    )

    companion object {
        fun create(
            isWaveActive: Boolean,
            protocolMode: RotorProtocolModeDTO = RotorProtocolModeDTO.AUTO,
            sessionId: String? = null,
            batchId: String? = null,
            context: WaveContextDTO,
            vibe: String = "default",
            activeSavedWaveId: String? = null,
            excludedTrackIds: List<String> = emptyList(),
            recentSeenTrackIds: List<String> = emptyList()
        ): RotorSyncDTO = RotorSyncDTO(
            isWaveActive = isWaveActive,
            protocolMode = protocolMode,
            sessionId = sessionId,
            batchId = batchId,
            context = context,
            vibe = vibe,
            activeSavedWaveId = activeSavedWaveId,
            excludedTrackIds = excludedTrackIds.takeLast(FlowSyncConstants.MAX_EXCLUDED_TRACK_IDS),
            recentSeenTrackIds = recentSeenTrackIds.takeLast(FlowSyncConstants.MAX_RECENT_SEEN_TRACK_IDS)
        )
    }
}

@Immutable
@Serializable
data class PlaybackStateSnapshot(
    val activeOwnerId: String,
    val isPlaying: Boolean,
    val isBuffering: Boolean = false,
    val positionMs: Long,
    val durationMs: Long,
    val playbackRate: Double,
    val volume: Float,
    val isVolumeFixed: Boolean = false,
    val repeatMode: FlowSyncRepeatMode = FlowSyncRepeatMode.OFF,
    val isShuffled: Boolean = false,
    val lastPlayActionAtMs: Long? = null,
    val audioOutputInfo: AudioOutputInfoDTO = AudioOutputInfoDTO.DEFAULT_BUILT_IN,
    val currentTrack: SyncTrackDTO? = null,
    val queueVersion: Long = 0L,
    val currentQueueIndex: Int = 0,
    val totalQueueCount: Int = 0,
    val queueWindowStart: Int = 0,
    val queueWindow: List<SyncTrackDTO>? = null,
    val rotorState: RotorSyncDTO? = null
) {
    companion object {
        fun empty(ownerId: String): PlaybackStateSnapshot = PlaybackStateSnapshot(
            activeOwnerId = ownerId,
            isPlaying = false,
            isBuffering = false,
            positionMs = 0L,
            durationMs = 0L,
            playbackRate = 0.0,
            volume = 1.0f,
            isVolumeFixed = false,
            repeatMode = FlowSyncRepeatMode.OFF,
            isShuffled = false,
            lastPlayActionAtMs = null,
            audioOutputInfo = AudioOutputInfoDTO.DEFAULT_BUILT_IN,
            currentTrack = null,
            queueVersion = 0L,
            currentQueueIndex = 0,
            totalQueueCount = 0,
            queueWindowStart = 0,
            queueWindow = emptyList(),
            rotorState = null
        )
    }
}

// MARK: - Queue Windowing & Revision Guard

data class FlowSyncQueueWindowSlice(
    val currentQueueIndex: Int,
    val totalQueueCount: Int,
    val queueWindowStart: Int,
    val queueWindow: List<SyncTrackDTO>?
)

object FlowSyncQueueWindow {
    fun slice(
        queue: List<YMTrack>,
        currentIndex: Int,
        back: Int = FlowSyncConstants.QUEUE_WINDOW_BACK,
        ahead: Int = FlowSyncConstants.QUEUE_WINDOW_AHEAD,
        includeWindow: Boolean,
        likedTrackIds: Set<String> = emptySet()
    ): FlowSyncQueueWindowSlice {
        if (queue.isEmpty()) {
            return FlowSyncQueueWindowSlice(
                currentQueueIndex = 0,
                totalQueueCount = 0,
                queueWindowStart = 0,
                queueWindow = if (includeWindow) emptyList() else null
            )
        }
        val clampedIndex = currentIndex.coerceIn(0, queue.lastIndex)
        val start = (clampedIndex - back.coerceAtLeast(0)).coerceAtLeast(0)
        val end = (clampedIndex + ahead.coerceAtLeast(0)).coerceAtMost(queue.lastIndex)
        val window = if (includeWindow) {
            queue.subList(start, end + 1).map { track ->
                SyncTrackDTO.fromTrack(
                    track = track,
                    isLiked = likedTrackIds.contains(track.cleanTrackId) || likedTrackIds.contains(track.id)
                )
            }
        } else {
            null
        }
        return FlowSyncQueueWindowSlice(
            currentQueueIndex = clampedIndex,
            totalQueueCount = queue.size,
            queueWindowStart = start,
            queueWindow = window
        )
    }
}

class FlowSyncRevisionGuard(initialRevision: Long = 0L) {
    var lastAppliedRevision: Long = initialRevision
        private set

    @Synchronized
    fun shouldAccept(stateRevision: Long): Boolean {
        if (stateRevision < lastAppliedRevision) return false
        lastAppliedRevision = stateRevision
        return true
    }

    @Synchronized
    fun reset(revision: Long = 0L) {
        lastAppliedRevision = revision
    }
}

// MARK: - Commands

@Serializable
enum class FlowSyncCommandAction(val rawValue: String) {
    @SerialName("play")
    PLAY("play"),

    @SerialName("pause")
    PAUSE("pause"),

    @SerialName("togglePlayPause")
    TOGGLE_PLAY_PAUSE("togglePlayPause"),

    @SerialName("next")
    NEXT("next"),

    @SerialName("previous")
    PREVIOUS("previous"),

    @SerialName("seek")
    SEEK("seek"),

    @SerialName("setVolume")
    SET_VOLUME("setVolume"),

    @SerialName("adjustVolume")
    ADJUST_VOLUME("adjustVolume"),

    @SerialName("setRepeat")
    SET_REPEAT("setRepeat"),

    @SerialName("toggleShuffle")
    TOGGLE_SHUFFLE("toggleShuffle"),

    @SerialName("playQueueIndex")
    PLAY_QUEUE_INDEX("playQueueIndex"),

    @SerialName("removeQueueIndex")
    REMOVE_QUEUE_INDEX("removeQueueIndex"),

    @SerialName("moveQueueItem")
    MOVE_QUEUE_ITEM("moveQueueItem"),

    @SerialName("playTrackContext")
    PLAY_TRACK_CONTEXT("playTrackContext"),

    @SerialName("startWave")
    START_WAVE("startWave"),

    @SerialName("changeWaveVibe")
    CHANGE_WAVE_VIBE("changeWaveVibe"),

    @SerialName("waveTuning")
    WAVE_TUNING("waveTuning"),

    @SerialName("toggleLike")
    TOGGLE_LIKE("toggleLike"),

    @SerialName("selectAudioOutput")
    SELECT_AUDIO_OUTPUT("selectAudioOutput")
}

@Serializable
data class CommandPayload(
    val action: FlowSyncCommandAction,
    val positionMs: Long? = null,
    val volume: Float? = null,
    val delta: Float? = null,
    val repeatMode: FlowSyncRepeatMode? = null,
    val index: Int? = null,
    val fromIndex: Int? = null,
    val toIndex: Int? = null,
    val tracks: List<SyncTrackDTO>? = null,
    val startIndex: Int? = null,
    val sourceTitle: String? = null,
    val context: WaveContextDTO? = null,
    val vibe: String? = null,
    val savedWaveId: String? = null,
    val signal: WaveTuningSignalDTO? = null,
    val trackId: String? = null,
    val albumId: String? = null,
    val deviceId: String? = null,
    val headphoneMac: String? = null,
    val headphoneName: String? = null,
    val targetPlatform: String? = null
) {
    companion object {
        fun play() = CommandPayload(action = FlowSyncCommandAction.PLAY)
        fun pause() = CommandPayload(action = FlowSyncCommandAction.PAUSE)
        fun togglePlayPause() = CommandPayload(action = FlowSyncCommandAction.TOGGLE_PLAY_PAUSE)
        fun next() = CommandPayload(action = FlowSyncCommandAction.NEXT)
        fun previous() = CommandPayload(action = FlowSyncCommandAction.PREVIOUS)
        fun seek(positionMs: Long) = CommandPayload(action = FlowSyncCommandAction.SEEK, positionMs = positionMs)
        fun setVolume(volume: Float) = CommandPayload(action = FlowSyncCommandAction.SET_VOLUME, volume = volume)
        fun adjustVolume(delta: Float) = CommandPayload(action = FlowSyncCommandAction.ADJUST_VOLUME, delta = delta)
        fun setRepeat(mode: FlowSyncRepeatMode) = CommandPayload(action = FlowSyncCommandAction.SET_REPEAT, repeatMode = mode)
        fun toggleShuffle() = CommandPayload(action = FlowSyncCommandAction.TOGGLE_SHUFFLE)
        fun playQueueIndex(index: Int) = CommandPayload(action = FlowSyncCommandAction.PLAY_QUEUE_INDEX, index = index)
        fun removeQueueIndex(index: Int) = CommandPayload(action = FlowSyncCommandAction.REMOVE_QUEUE_INDEX, index = index)
        fun moveQueueItem(fromIndex: Int, toIndex: Int) = CommandPayload(
            action = FlowSyncCommandAction.MOVE_QUEUE_ITEM,
            fromIndex = fromIndex,
            toIndex = toIndex
        )
        fun playTrackContext(
            tracks: List<SyncTrackDTO>,
            startIndex: Int,
            sourceTitle: String? = null
        ) = CommandPayload(
            action = FlowSyncCommandAction.PLAY_TRACK_CONTEXT,
            tracks = tracks,
            startIndex = startIndex,
            sourceTitle = sourceTitle
        )
        fun startWave(
            context: WaveContextDTO,
            vibe: String = "default",
            savedWaveId: String? = null
        ) = CommandPayload(
            action = FlowSyncCommandAction.START_WAVE,
            context = context,
            vibe = vibe,
            savedWaveId = savedWaveId
        )
        fun changeWaveVibe(vibe: String) = CommandPayload(action = FlowSyncCommandAction.CHANGE_WAVE_VIBE, vibe = vibe)
        fun waveTuning(signal: WaveTuningSignalDTO) = CommandPayload(action = FlowSyncCommandAction.WAVE_TUNING, signal = signal)
        fun toggleLike(trackId: String, albumId: String? = null) = CommandPayload(
            action = FlowSyncCommandAction.TOGGLE_LIKE,
            trackId = trackId,
            albumId = albumId
        )
        fun selectAudioOutput(
            deviceId: String? = null,
            headphoneMac: String? = null,
            headphoneName: String? = null,
            targetPlatform: String? = null
        ) = CommandPayload(
            action = FlowSyncCommandAction.SELECT_AUDIO_OUTPUT,
            deviceId = deviceId,
            headphoneMac = headphoneMac,
            headphoneName = headphoneName,
            targetPlatform = targetPlatform
        )
    }
}

// MARK: - Transactional Hand-off Payloads

@Serializable
enum class HeadphoneMode(val rawValue: String, val title: String, val subtitle: String) {
    @SerialName("singlePointAuto")
    SINGLE_POINT_AUTO(
        rawValue = "singlePointAuto",
        title = "Обычные (Авто-BT)",
        subtitle = "Переподключает наушники между телефоном и Mac автоматически"
    ),

    @SerialName("multipoint")
    MULTIPOINT(
        rawValue = "multipoint",
        title = "Multipoint",
        subtitle = "Наушники подключены к обоим устройствам; мгновенный handoff за ~200 мс"
    ),

    @SerialName("speakersOnly")
    SPEAKERS_ONLY(
        rawValue = "speakersOnly",
        title = "Только колонки",
        subtitle = "Передаёт воспроизведение без переключения Bluetooth-наушников"
    );

    companion object {
        fun fromRawValue(raw: String?): HeadphoneMode =
            entries.firstOrNull { it.rawValue == raw } ?: SINGLE_POINT_AUTO
    }
}

@Serializable
enum class HandoffAbortReason(val rawValue: String) {
    @SerialName("TIMEOUT")
    TIMEOUT("TIMEOUT"),

    @SerialName("HEADPHONES_CONNECT_TIMEOUT")
    HEADPHONES_CONNECT_TIMEOUT("HEADPHONES_CONNECT_TIMEOUT"),

    @SerialName("STREAM_ERROR")
    STREAM_ERROR("STREAM_ERROR"),

    @SerialName("OFFLINE_NO_NETWORK")
    OFFLINE_NO_NETWORK("OFFLINE_NO_NETWORK"),

    @SerialName("BLUETOOTH_UNAVAILABLE")
    BLUETOOTH_UNAVAILABLE("BLUETOOTH_UNAVAILABLE"),

    @SerialName("USER_CANCELLED")
    USER_CANCELLED("USER_CANCELLED"),

    @SerialName("PEER_DISCONNECTED")
    PEER_DISCONNECTED("PEER_DISCONNECTED");

    fun userMessage(): String = when (this) {
        TIMEOUT -> "Превышено время ожидания ответа от устройства"
        HEADPHONES_CONNECT_TIMEOUT -> "Не удалось подключить наушники ко второму устройству"
        STREAM_ERROR -> "Ошибка загрузки аудиопотока при передаче"
        OFFLINE_NO_NETWORK -> "Офлайн-трек недоступен без сети на принимающем устройстве"
        BLUETOOTH_UNAVAILABLE -> "Bluetooth недоступен или выключен"
        USER_CANCELLED -> "Передача отменена пользователем"
        PEER_DISCONNECTED -> "Потеряно соединение с парным устройством"
    }
}

@Serializable
data class HandoffPreparePayload(
    val targetOwnerId: String,
    val snapshot: PlaybackStateSnapshot? = null,
    val transferHeadphones: Boolean,
    val headphoneMode: HeadphoneMode = HeadphoneMode.SINGLE_POINT_AUTO,
    val headphoneMac: String? = null,
    val headphoneName: String? = null,
    val timeoutMs: Int = 18000
)

@Serializable
data class HandoffReadyPayload(
    val ready: Boolean,
    val preparedTrackId: String? = null,
    val preparedPositionMs: Long,
    val canToggleBluetoothPower: Boolean? = null,
    val headphoneMac: String? = null,
    val headphoneName: String? = null,
    val isPlaying: Boolean? = null,
    val snapshot: PlaybackStateSnapshot? = null,
    val bluetoothReleased: Boolean? = null
)

@Serializable
data class HandoffCommitPayload(
    val newOwnerId: String,
    val exactPositionMs: Long,
    val wasPlaying: Boolean,
    val snapshot: PlaybackStateSnapshot? = null,
    val bluetoothReleased: Boolean? = null
)

@Serializable
data class HandoffAbortPayload(
    val reason: HandoffAbortReason,
    val restoreOwnerId: String,
    val message: String? = null
)

// MARK: - Service Payloads (Ping, Pong, Ack, Error)

@Serializable
data class PingPayload(
    val clientTimeMs: Long
)

@Serializable
data class PongPayload(
    val clientTimeMs: Long,
    val serverTimeMs: Long
)

@Serializable
data class AckPayload(
    val status: String = "ok",
    val action: String? = null
)

@Serializable
data class ErrorPayload(
    val code: String,
    val message: String,
    val recoverable: Boolean = true
)

// MARK: - Saved Waves & Shared Audio Pool Payloads

@Serializable
data class SavedWaveAnchorDTO(
    val id: String,
    val albumId: String? = null,
    val title: String,
    val artistId: String? = null,
    val artistName: String,
    val coverUri: String? = null
) {
    fun toDomain() = com.flow.yandexmusic.domain.model.SavedWaveAnchorTrack(
        id = id,
        albumId = albumId,
        title = title,
        artistId = artistId,
        artistName = artistName,
        coverUri = coverUri
    )

    companion object {
        fun fromDomain(anchor: com.flow.yandexmusic.domain.model.SavedWaveAnchorTrack) = SavedWaveAnchorDTO(
            id = anchor.id,
            albumId = anchor.albumId,
            title = anchor.title,
            artistId = anchor.artistId,
            artistName = anchor.artistName,
            coverUri = anchor.coverUri
        )
    }
}

@Serializable
data class SavedWavePresetDTO(
    val id: String,
    val ownerUid: String,
    val name: String,
    val iconRaw: String,
    val accentHex: String = "#F2C12E",
    val baseContextSeeds: List<String>,
    val baseContextTitle: String,
    val baseFallbackStationId: String,
    val vibeRaw: String,
    val anchorTracks: List<SavedWaveAnchorDTO>,
    val excludedTrackIds: List<String> = emptyList(),
    val createdAtMs: Long,
    val updatedAtMs: Long
) {
    fun toDomain() = com.flow.yandexmusic.domain.model.SavedWavePreset(
        id = id,
        ownerUid = ownerUid,
        name = name,
        icon = com.flow.yandexmusic.domain.model.SavedWaveIcon.fromRawValue(iconRaw),
        accentHex = accentHex,
        baseContextSeeds = baseContextSeeds,
        baseContextTitle = baseContextTitle,
        baseFallbackStationId = baseFallbackStationId,
        vibe = com.flow.yandexmusic.domain.model.YMWaveVibePreset.fromRawValue(vibeRaw),
        anchorTracks = anchorTracks.map { it.toDomain() },
        excludedTrackIds = excludedTrackIds,
        createdAtEpochMs = createdAtMs,
        updatedAtEpochMs = updatedAtMs
    )

    companion object {
        fun fromDomain(preset: com.flow.yandexmusic.domain.model.SavedWavePreset) = SavedWavePresetDTO(
            id = preset.id,
            ownerUid = preset.ownerUid,
            name = preset.name,
            iconRaw = preset.icon.rawValue,
            accentHex = preset.accentHex,
            baseContextSeeds = preset.baseContextSeeds,
            baseContextTitle = preset.baseContextTitle,
            baseFallbackStationId = preset.baseFallbackStationId,
            vibeRaw = preset.vibe.rawValue,
            anchorTracks = preset.anchorTracks.map { SavedWaveAnchorDTO.fromDomain(it) },
            excludedTrackIds = preset.excludedTrackIds,
            createdAtMs = preset.createdAtEpochMs,
            updatedAtMs = preset.updatedAtEpochMs
        )
    }
}

@Serializable
data class SavedWaveTombstoneDTO(
    val id: String,
    val deletedAtMs: Long
)

@Serializable
data class SavedWavesSyncPayload(
    val presets: List<SavedWavePresetDTO>,
    val deletedPresets: List<SavedWaveTombstoneDTO> = emptyList()
)

@Immutable
@Serializable
data class SharedAudioDeviceDTO(
    val id: String,
    val name: String,
    val transport: AudioTransportKindDTO,
    val hostPlatform: String,
    val bluetoothMac: String? = null,
    val systemDeviceId: String? = null,
    val isConnectedOnMac: Boolean = false,
    val isConnectedOnAndroid: Boolean = false,
    val isSelected: Boolean = false
)

@Serializable
data class AudioPoolSyncPayload(
    val devices: List<SharedAudioDeviceDTO>,
    val selectedHeadphoneMac: String? = null,
    val selectedHeadphoneName: String? = null
)

// MARK: - v2.1 Asset Transfer Payloads (Covers & Lyrics)

@Serializable
enum class FlowSyncAssetKind(val rawValue: String) {
    @SerialName("cover")
    COVER("cover"),

    @SerialName("coverThumb")
    COVER_THUMB("coverThumb"),

    @SerialName("lyricsLrc")
    LYRICS_LRC("lyricsLrc"),

    @SerialName("lyricsPlain")
    LYRICS_PLAIN("lyricsPlain")
}

@Serializable
data class AssetRequestPayload(
    val requestId: String = UUID.randomUUID().toString(),
    val kind: FlowSyncAssetKind,
    val trackId: String,
    val coverUri: String? = null,
    val maxDimensionPx: Int? = null,
    val preferL2cap: Boolean = true
)

@Serializable
data class AssetResponsePayload(
    val requestId: String,
    val kind: FlowSyncAssetKind,
    val trackId: String,
    val coverUri: String? = null,
    val found: Boolean,
    val deliveredViaL2cap: Boolean = false,
    val mimeType: String? = null,
    val dataBase64: String? = null,
    val textContent: String? = null,
    val errorReason: String? = null
)

@Serializable
data class L2capAssetMeta(
    val requestId: String,
    val kind: FlowSyncAssetKind,
    val trackId: String,
    val coverUri: String? = null,
    val mimeType: String
)
