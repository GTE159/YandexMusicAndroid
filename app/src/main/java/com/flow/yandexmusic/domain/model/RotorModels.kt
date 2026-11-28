@file:OptIn(ExperimentalSerializationApi::class)

package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.descriptors.element
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import kotlin.math.roundToInt

@Serializable
enum class YMRotorAPIMode(val rawValue: String) {
    AUTO("auto"),
    V2_ONLY("v2Only"),
    V1_FALLBACK("v1Fallback");

    val title: String
        get() = when (this) {
            AUTO -> "Авто (Session v2 → Radio v1)"
            V2_ONLY -> "Только Rotor Session v2"
            V1_FALLBACK -> "Классический Rotor Radio v1"
        }

    companion object {
        fun fromRawValue(raw: String?): YMRotorAPIMode =
            entries.firstOrNull { it.rawValue == raw } ?: AUTO
    }
}

@Immutable
data class YMRotorDiagnostics(
    val activeProtocol: String = "Не запущена",
    val isFallbackActive: Boolean = false,
    /** 0 = idle, 1 = Session v2, 2 = Session v2 Simplified, 3 = Station v1, 4 = Base Wave Fallback */
    val activeLevel: Int = 0,
    val sessionId: String? = null,
    val batchId: String? = null,
    val activeSeeds: List<String> = emptyList(),
    val fetchedTracksCount: Int = 0,
    val filteredDuplicatesCount: Int = 0,
    val lastFallbackReason: String? = null,
    val lastUpdatedEpochMs: Long? = null
)

@Immutable
@Serializable
data class YMRotorTrackParameters(
    val bpm: Double? = null,
    val hue: Double? = null,
    val energy: Double? = null
)

@Immutable
data class YMRotorTrackInsight(
    val trackParameters: YMRotorTrackParameters? = null,
    val description: String? = null,
    val waveText: String? = null
) {
    val formattedInsight: String?
        get() {
            val cleanWave = waveText?.trim()
            if (!cleanWave.isNullOrEmpty()) return cleanWave
            val cleanDesc = description?.trim()
            if (!cleanDesc.isNullOrEmpty()) return cleanDesc
            val params = trackParameters ?: return null
            val bpm = params.bpm?.roundToInt()
            if (bpm != null && bpm > 0) {
                val e = params.energy
                if (e != null) {
                    if (e >= 0.72) return "Высокая энергия • $bpm BPM"
                    if (e <= 0.35) return "Спокойный темп • $bpm BPM"
                }
                return "Поток Моей волны • $bpm BPM"
            }
            return null
        }
}

@Immutable
@Serializable(with = YMRotorSequenceItemSerializer::class)
data class YMRotorSequenceItem(
    val type: String? = null,
    val track: YMTrack? = null,
    val trackParameters: YMRotorTrackParameters? = null,
    val description: String? = null,
    val waveText: String? = null
)

object YMRotorSequenceItemSerializer : KSerializer<YMRotorSequenceItem> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMRotorSequenceItem") {
        element<String?>("type", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMRotorSequenceItem {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")

        val type = obj.flexibleString("type")
        val track = (obj["track"] as? JsonObject)?.let {
            try {
                jsonDecoder.json.decodeFromJsonElement(YMTrack.serializer(), it)
            } catch (_: Exception) {
                null
            }
        }
        val params = (obj["trackParameters"] as? JsonObject)?.let {
            try {
                jsonDecoder.json.decodeFromJsonElement(YMRotorTrackParameters.serializer(), it)
            } catch (_: Exception) {
                null
            }
        }
        val description = obj.flexibleString("description")
        val waveText = obj.flexibleString("waveText")

        return YMRotorSequenceItem(
            type = type,
            track = track,
            trackParameters = params,
            description = description,
            waveText = waveText
        )
    }

    override fun serialize(encoder: Encoder, value: YMRotorSequenceItem) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    value.type?.let { put("type", it) }
                    value.track?.let { put("track", encoder.json.encodeToJsonElement(it)) }
                    value.trackParameters?.let { put("trackParameters", encoder.json.encodeToJsonElement(it)) }
                    value.description?.let { put("description", it) }
                    value.waveText?.let { put("waveText", it) }
                }
            )
        }
    }
}

@Immutable
@Serializable(with = YMRotorStationTracksResultSerializer::class)
data class YMRotorStationTracksResult(
    val radioSessionId: String? = null,
    val batchId: String? = null,
    val sequence: List<YMRotorSequenceItem> = emptyList(),
    val terminated: Boolean? = null,
    val unknownSession: Boolean? = null,
    val pumpkin: Boolean? = null
)

object YMRotorStationTracksResultSerializer : KSerializer<YMRotorStationTracksResult> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMRotorStationTracksResult") {
        element<String?>("radioSessionId", isOptional = true)
        element<String?>("batchId", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMRotorStationTracksResult {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")

        return YMRotorStationTracksResult(
            radioSessionId = obj.flexibleString("radioSessionId", "radio-session-id"),
            batchId = obj.flexibleString("batchId", "batch-id"),
            sequence = jsonDecoder.decodeLossyArray(obj, "sequence", YMRotorSequenceItem.serializer()),
            terminated = obj.flexibleBoolean("terminated"),
            unknownSession = obj.flexibleBoolean("unknownSession", "unknown-session"),
            pumpkin = obj.flexibleBoolean("pumpkin")
        )
    }

    override fun serialize(encoder: Encoder, value: YMRotorStationTracksResult) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    value.radioSessionId?.let { put("radioSessionId", it) }
                    value.batchId?.let { put("batchId", it) }
                    put("sequence", encoder.json.encodeToJsonElement(value.sequence))
                    value.terminated?.let { put("terminated", it) }
                    value.unknownSession?.let { put("unknownSession", it) }
                    value.pumpkin?.let { put("pumpkin", it) }
                }
            )
        }
    }
}

// MARK: - Personal Wave Stations (Dashboard & Stations List)

@Immutable
data class YMPersonalWaveStation(
    val type: String,
    val tag: String,
    val title: String,
    val subtitle: String? = null,
    val iconUrl: String? = null,
    val accentHex: String? = null,
    val combineWithMyWave: Boolean = type.lowercase() in setOf("genre", "mood", "activity", "epoch"),
    val idForFrom: String? = null
) {
    val id: String = "$type:$tag"

    fun toWaveContext(): YMWaveContext = YMWaveContext(
        title = title,
        subtitle = subtitle ?: "Персональная волна «$title»",
        seeds = listOf(id),
        fallbackStationId = id,
        idForFrom = idForFrom
    )

    val categoryLabel: String
        get() = when (type.lowercase()) {
            "genre" -> "Жанр"
            "mood" -> "Настроение"
            "activity" -> "Занятие"
            "epoch" -> "Эпоха"
            "artist" -> "Исполнитель"
            else -> "Волна"
        }
}

@Immutable
@Serializable
data class YMRotorStationId(
    val type: String,
    val tag: String
)

@Immutable
@Serializable
data class YMRotorStationIcon(
    val backgroundColor: String? = null,
    val imageUrl: String? = null
)

@Immutable
@Serializable
data class YMRotorStationInfo(
    val id: YMRotorStationId? = null,
    val name: String? = null,
    val icon: YMRotorStationIcon? = null,
    val fullImageUrl: String? = null,
    val idForFrom: String? = null
) {
    fun toPersonalWaveStation(
        subtitle: String? = null,
        overrideTitle: String? = null,
        customName: String? = null
    ): YMPersonalWaveStation? {
        val stationId = id ?: return null
        if (stationId.type.isEmpty() || stationId.tag.isEmpty()) return null

        val cleanCustom = customName?.trim()
        val cleanName = name?.trim()
        val cleanOverride = overrideTitle?.trim()

        val resolvedTitle = when {
            !cleanCustom.isNullOrEmpty() && !cleanCustom.equals("Моя волна", ignoreCase = true) -> cleanCustom
            !cleanName.isNullOrEmpty() && !cleanName.equals("Моя волна", ignoreCase = true) -> cleanName
            !cleanOverride.isNullOrEmpty() && !cleanOverride.equals("Моя волна", ignoreCase = true) -> cleanOverride
            !cleanCustom.isNullOrEmpty() -> cleanCustom
            !cleanName.isNullOrEmpty() -> cleanName
            else -> stationId.tag
                .replace("_", " ")
                .replace("-", " ")
                .split(" ")
                .filter { it.isNotEmpty() }
                .joinToString(" ") { word ->
                    word.replaceFirstChar { it.uppercase() }
                }
        }

        return YMPersonalWaveStation(
            type = stationId.type,
            tag = stationId.tag,
            title = resolvedTitle,
            subtitle = subtitle,
            iconUrl = icon?.imageUrl ?: fullImageUrl,
            accentHex = icon?.backgroundColor,
            idForFrom = idForFrom
        )
    }
}

@Immutable
@Serializable(with = YMRotorDashboardStationItemSerializer::class)
data class YMRotorDashboardStationItem(
    val station: YMRotorStationInfo? = null,
    val rupTitle: String? = null,
    val rupDescription: String? = null,
    val explanation: String? = null,
    val customName: String? = null
) {
    fun toPersonalWaveStation(): YMPersonalWaveStation? {
        val subtitle = rupDescription?.takeIf { it.isNotEmpty() }
            ?: explanation?.takeIf { it.isNotEmpty() }
        return station?.toPersonalWaveStation(
            subtitle = subtitle,
            overrideTitle = rupTitle,
            customName = customName
        )
    }
}

object YMRotorDashboardStationItemSerializer : KSerializer<YMRotorDashboardStationItem> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMRotorDashboardStationItem") {
        element<String?>("rupTitle", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMRotorDashboardStationItem {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")

        val wrappedStation = (obj["station"] as? JsonObject)?.let {
            try {
                jsonDecoder.json.decodeFromJsonElement(YMRotorStationInfo.serializer(), it)
            } catch (_: Exception) {
                null
            }
        } ?: try {
            jsonDecoder.json.decodeFromJsonElement(YMRotorStationInfo.serializer(), obj)
        } catch (_: Exception) {
            null
        }

        return YMRotorDashboardStationItem(
            station = wrappedStation,
            rupTitle = obj.flexibleString("rupTitle"),
            rupDescription = obj.flexibleString("rupDescription"),
            explanation = obj.flexibleString("explanation"),
            customName = obj.flexibleString("customName")
        )
    }

    override fun serialize(encoder: Encoder, value: YMRotorDashboardStationItem) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    value.station?.let { put("station", encoder.json.encodeToJsonElement(it)) }
                    value.rupTitle?.let { put("rupTitle", it) }
                    value.rupDescription?.let { put("rupDescription", it) }
                    value.explanation?.let { put("explanation", it) }
                    value.customName?.let { put("customName", it) }
                }
            )
        }
    }
}

@Immutable
@Serializable
data class YMRotorDashboardResponse(
    val dashboardId: String? = null,
    @Serializable(with = LossyListSerializer::class)
    val stations: List<YMRotorDashboardStationItem> = emptyList()
)

// MARK: - Rotor Session v2 Request & Telemetry Models

@Immutable
@Serializable
data class YMRotorSessionNewRequest(
    val seeds: List<String> = listOf("user:onyourwave"),
    val includeTracksInResponse: Boolean = true,
    val includeWaveModel: Boolean = true,
    val interactive: Boolean = true,
    val queue: List<String>? = null
)

@Immutable
@Serializable
data class YMRotorSessionNextTracksRequest(
    val queue: List<String>,
    val batchId: String? = null
)

@Serializable
enum class YMRotorEventType(val rawValue: String) {
    @SerialName("radioStarted")
    RADIO_STARTED("radioStarted"),

    @SerialName("trackStarted")
    TRACK_STARTED("trackStarted"),

    @SerialName("trackFinished")
    TRACK_FINISHED("trackFinished"),

    @SerialName("skip")
    SKIP("skip"),

    @SerialName("like")
    LIKE("like"),

    @SerialName("dislike")
    DISLIKE("dislike")
}

@Immutable
@Serializable
data class YMRotorSessionEvent(
    val type: YMRotorEventType,
    val timestamp: String,
    val trackId: String? = null,
    val totalPlayedSeconds: Double? = null
)

@Immutable
@Serializable
data class YMRotorSessionFeedbackRequest(
    val event: YMRotorSessionEvent,
    val batchId: String? = null,
    val from: String? = null
)

@Immutable
@Serializable(with = YMRotorStationFeedbackRequestSerializer::class)
data class YMRotorStationFeedbackRequest(
    val type: YMRotorEventType,
    val timestamp: String,
    val trackId: String? = null,
    val totalPlayedSeconds: Double? = null,
    val from: String? = null
)

object YMRotorStationFeedbackRequestSerializer : KSerializer<YMRotorStationFeedbackRequest> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMRotorStationFeedbackRequest") {
        element<String>("type")
        element<String>("timestamp")
    }

    override fun deserialize(decoder: Decoder): YMRotorStationFeedbackRequest {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")
        val typeStr = obj.flexibleString("type") ?: "radioStarted"
        val type = YMRotorEventType.entries.firstOrNull { it.rawValue == typeStr } ?: YMRotorEventType.RADIO_STARTED
        val played = obj["totalPlayedSeconds"]?.toString()?.toDoubleOrNull()?.takeIf { it > 0.0 }
        return YMRotorStationFeedbackRequest(
            type = type,
            timestamp = obj.flexibleString("timestamp") ?: "",
            trackId = obj.flexibleString("trackId"),
            totalPlayedSeconds = played,
            from = obj.flexibleString("from")
        )
    }

    override fun serialize(encoder: Encoder, value: YMRotorStationFeedbackRequest) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("type", value.type.rawValue)
                    put("timestamp", value.timestamp)
                    value.trackId?.let { put("trackId", it) }
                    val played = value.totalPlayedSeconds
                    if (played != null && played > 0.0) {
                        put("totalPlayedSeconds", played)
                    }
                    value.from?.let { put("from", it) }
                }
            )
        }
    }
}

@Immutable
@Serializable
data class YMRotorFeedbackEvent(
    val type: YMRotorEventType,
    val timestamp: String,
    val trackId: String? = null,
    val totalPlayedSeconds: Double? = null,
    val from: String = "mobile-home-rup_main-user-onyourwave-default"
)

@Immutable
@Serializable
data class YMRotorFeedbackPayload(
    val event: YMRotorFeedbackEvent
)

// MARK: - Wave Vibe & Context Models

@Serializable
enum class YMWaveVibePreset(val rawValue: String) {
    DEFAULT_WAVE("default"),
    ENERGETIC("energetic"),
    UNFAMILIAR("discover"),
    FAMILIAR("favorite"),
    POPULAR("popular"),
    CALM("calm"),
    JOYFUL("fun"),
    SAD("sad"),
    RUSSIAN("russian"),
    FOREIGN("not-russian"),
    FOCUS("work"),
    WORKOUT("sport");

    val title: String
        get() = when (this) {
            DEFAULT_WAVE -> "По умолчанию"
            ENERGETIC -> "Энергичное"
            UNFAMILIAR -> "Незнакомое"
            FAMILIAR -> "Знакомое"
            POPULAR -> "Популярное"
            CALM -> "Спокойное"
            JOYFUL -> "Радостное"
            SAD -> "Грустное"
            RUSSIAN -> "На русском"
            FOREIGN -> "Иностранное"
            FOCUS -> "Для фокуса"
            WORKOUT -> "Тренировка"
        }

    val seedParameter: String?
        get() = when (this) {
            DEFAULT_WAVE -> null
            ENERGETIC -> "settingMoodEnergy:active"
            UNFAMILIAR -> "settingDiversity:discover"
            FAMILIAR -> "settingDiversity:favorite"
            POPULAR -> "settingDiversity:popular"
            CALM -> "settingMoodEnergy:calm"
            JOYFUL -> "settingMoodEnergy:fun"
            SAD -> "settingMoodEnergy:sad"
            RUSSIAN -> "settingLanguage:russian"
            FOREIGN -> "settingLanguage:not-russian"
            FOCUS -> "activity:work"
            WORKOUT -> "activity:sport"
        }

    data class V1SettingsPayload(
        val moodEnergy: String,
        val diversity: String,
        val language: String
    )

    val v1SettingsPayload: V1SettingsPayload?
        get() = when (this) {
            DEFAULT_WAVE -> null
            ENERGETIC -> V1SettingsPayload("active", "default", "any")
            CALM -> V1SettingsPayload("calm", "default", "any")
            JOYFUL -> V1SettingsPayload("fun", "default", "any")
            SAD -> V1SettingsPayload("sad", "default", "any")
            UNFAMILIAR -> V1SettingsPayload("all", "discover", "any")
            FAMILIAR -> V1SettingsPayload("all", "favorite", "any")
            POPULAR -> V1SettingsPayload("all", "popular", "any")
            RUSSIAN -> V1SettingsPayload("all", "default", "russian")
            FOREIGN -> V1SettingsPayload("all", "default", "not-russian")
            FOCUS -> V1SettingsPayload("calm", "default", "any")
            WORKOUT -> V1SettingsPayload("active", "default", "any")
        }

    val v1QueryParams: Map<String, String>
        get() = when (this) {
            DEFAULT_WAVE -> emptyMap()
            UNFAMILIAR -> mapOf("diversity" to "discover")
            FAMILIAR -> mapOf("diversity" to "favorite")
            POPULAR -> mapOf("diversity" to "popular")
            ENERGETIC -> mapOf("moodEnergy" to "energize")
            CALM -> mapOf("moodEnergy" to "calm")
            JOYFUL -> mapOf("moodEnergy" to "fun")
            SAD -> mapOf("moodEnergy" to "sad")
            RUSSIAN -> mapOf("language" to "russian")
            FOREIGN -> mapOf("language" to "not-russian")
            FOCUS -> mapOf("moodEnergy" to "calm")
            WORKOUT -> mapOf("moodEnergy" to "energize")
        }

    companion object {
        fun fromRawValue(raw: String?): YMWaveVibePreset =
            entries.firstOrNull { it.rawValue == raw } ?: DEFAULT_WAVE
    }
}

enum class YMWaveTuningSignal {
    MORE_LIKE_THIS,
    LESS_LIKE_THIS,
    MORE_DIVERSITY
}

@Immutable
data class YMWaveContext(
    val title: String,
    val subtitle: String,
    val seeds: List<String>,
    val fallbackStationId: String = "user:onyourwave",
    val idForFrom: String? = null,
    val fallbackTrackSeeds: List<String> = emptyList()
) {
    companion object {
        val MyWaveDefault = YMWaveContext(
            title = "Моя волна",
            subtitle = "Бесконечный персональный поток музыки под ваше настроение",
            seeds = listOf("user:onyourwave"),
            fallbackStationId = "user:onyourwave"
        )

        fun forTrack(track: YMTrack): YMWaveContext {
            val cleanId = track.cleanTrackId
            return YMWaveContext(
                title = "Волна по треку: ${track.title}",
                subtitle = "Похожее на ${track.artistsString} — ${track.displayTitle}",
                seeds = listOf("track:$cleanId"),
                fallbackStationId = "track:$cleanId"
            )
        }

        fun forPlaylist(playlist: YMPlaylist, sampleTrackIds: List<String> = emptyList()): YMWaveContext {
            val primarySeed = "playlist:${playlist.uid}_${playlist.kind}"
            val cleanFallbackSeeds = sampleTrackIds.take(5).map { id ->
                "track:${id.substringBefore(':')}"
            }
            return YMWaveContext(
                title = "Волна по плейлисту: ${playlist.title}",
                subtitle = "Треки в стиле плейлиста «${playlist.title}»",
                seeds = listOf(primarySeed),
                fallbackStationId = primarySeed,
                fallbackTrackSeeds = cleanFallbackSeeds
            )
        }

        fun forArtist(artist: YMArtist): YMWaveContext {
            return YMWaveContext(
                title = "Волна по артисту: ${artist.name}",
                subtitle = "Лучшие треки ${artist.name} и похожая музыка",
                seeds = listOf("artist:${artist.id}"),
                fallbackStationId = "artist:${artist.id}"
            )
        }

        fun forSavedWave(preset: SavedWavePreset): YMWaveContext {
            val anchorSeeds = LinkedHashSet<String>()
            for (anchor in preset.anchorTracks) {
                val cleanId = anchor.id.substringBefore(':')
                if (cleanId.isEmpty()) continue
                anchorSeeds.add("track:$cleanId")
                if (anchorSeeds.size >= 5) break
            }

            val modifierSeeds = if (anchorSeeds.isNotEmpty()) {
                preset.baseContextSeeds.filter { seed ->
                    seed.isNotEmpty() && seed != "user:onyourwave" && !seed.startsWith("track:")
                }
            } else {
                preset.baseContextSeeds.filter { it.isNotEmpty() }
            }

            val combinedSeeds = LinkedHashSet<String>()
            for (seed in anchorSeeds + modifierSeeds) {
                combinedSeeds.add(seed)
                if (combinedSeeds.size >= 5) break
            }
            if (combinedSeeds.isEmpty()) {
                combinedSeeds.add("user:onyourwave")
            }

            val resolvedFallback = anchorSeeds.firstOrNull()
                ?: preset.baseFallbackStationId.takeIf { it.isNotEmpty() }
                ?: "user:onyourwave"

            return YMWaveContext(
                title = preset.name,
                subtitle = preset.styleSummary,
                seeds = combinedSeeds.toList(),
                fallbackStationId = resolvedFallback,
                fallbackTrackSeeds = anchorSeeds.toList()
            )
        }
    }
}

enum class YMWaveCategoryFilter(val rawValue: String) {
    FOR_YOU("forYou"),
    MOODS("moods"),
    GENRES_AND_ARTISTS("genresAndArtists");

    val title: String
        get() = when (this) {
            FOR_YOU -> "Для вас"
            MOODS -> "Настроение и темп"
            GENRES_AND_ARTISTS -> "Жанры и артисты"
        }

    val compactTitle: String
        get() = when (this) {
            FOR_YOU -> "Для вас"
            MOODS -> "Настроение"
            GENRES_AND_ARTISTS -> "Жанры"
        }
}

@Immutable
sealed interface YMUnifiedWaveItem {
    val id: String
    val title: String
    val subtitle: String
    val iconUrl: String?
    val accentHex: String?
    val badgeText: String

    data object BaseWave : YMUnifiedWaveItem {
        override val id: String = "base:onyourwave"
        override val title: String = "Моя волна"
        override val subtitle: String = "Персональный поток по умолчанию"
        override val iconUrl: String? = null
        override val accentHex: String? = null
        override val badgeText: String = "Поток"
    }

    data class Vibe(val preset: YMWaveVibePreset) : YMUnifiedWaveItem {
        override val id: String = "vibe:${preset.rawValue}"
        override val title: String = preset.title
        override val subtitle: String = when (preset) {
            YMWaveVibePreset.DEFAULT_WAVE -> "Базовый баланс рекомендаций"
            YMWaveVibePreset.ENERGETIC -> "Бодрый и драйвовый ритм"
            YMWaveVibePreset.UNFAMILIAR -> "Новые открытия под ваш вкус"
            YMWaveVibePreset.FAMILIAR -> "Проверенные любимые треки"
            YMWaveVibePreset.POPULAR -> "Главные хиты и чарты"
            YMWaveVibePreset.CALM -> "Спокойная музыка для отдыха"
            YMWaveVibePreset.JOYFUL -> "Лёгкий и позитивный настрой"
            YMWaveVibePreset.SAD -> "Глубокое меланхоличное звучание"
            YMWaveVibePreset.RUSSIAN -> "Треки на русском языке"
            YMWaveVibePreset.FOREIGN -> "Зарубежные исполнители"
            YMWaveVibePreset.FOCUS -> "Фон для работы и концентрации"
            YMWaveVibePreset.WORKOUT -> "Энергичный темп для спорта"
        }
        override val iconUrl: String? = null
        override val accentHex: String? = null
        override val badgeText: String = when (preset) {
            YMWaveVibePreset.DEFAULT_WAVE -> "Поток"
            YMWaveVibePreset.UNFAMILIAR, YMWaveVibePreset.FAMILIAR, YMWaveVibePreset.POPULAR -> "Новизна"
            YMWaveVibePreset.ENERGETIC, YMWaveVibePreset.CALM, YMWaveVibePreset.JOYFUL, YMWaveVibePreset.SAD -> "Настроение"
            YMWaveVibePreset.RUSSIAN, YMWaveVibePreset.FOREIGN -> "Язык"
            YMWaveVibePreset.FOCUS, YMWaveVibePreset.WORKOUT -> "Занятие"
        }
    }

    data class Station(val station: YMPersonalWaveStation) : YMUnifiedWaveItem {
        override val id: String = "station:${station.id}"
        override val title: String = station.title
        override val subtitle: String = station.subtitle ?: "Персональная волна «${station.title}»"
        override val iconUrl: String? = station.iconUrl
        override val accentHex: String? = station.accentHex
        override val badgeText: String = station.categoryLabel
    }

    companion object {
        fun items(
            filter: YMWaveCategoryFilter,
            dashboardStations: List<YMPersonalWaveStation>
        ): List<YMUnifiedWaveItem> {
            return when (filter) {
                YMWaveCategoryFilter.FOR_YOU -> {
                    val coreVibes = listOf(
                        YMWaveVibePreset.UNFAMILIAR,
                        YMWaveVibePreset.FAMILIAR,
                        YMWaveVibePreset.ENERGETIC,
                        YMWaveVibePreset.CALM
                    )
                    val coreVibeSeeds = coreVibes.mapNotNull { it.seedParameter }.toSet()
                    buildList {
                        add(BaseWave)
                        coreVibes.forEach { add(Vibe(it)) }
                        dashboardStations
                            .filter { it.id !in coreVibeSeeds }
                            .forEach { add(Station(it)) }
                    }
                }

                YMWaveCategoryFilter.MOODS -> {
                    val allVibes = YMWaveVibePreset.entries.filter { it != YMWaveVibePreset.DEFAULT_WAVE }
                    val vibeSeeds = allVibes.mapNotNull { it.seedParameter }.toSet()
                    buildList {
                        allVibes.forEach { add(Vibe(it)) }
                        dashboardStations.forEach { station ->
                            val typeLower = station.type.lowercase()
                            if ((typeLower == "mood" || typeLower == "activity") && station.id !in vibeSeeds) {
                                add(Station(station))
                            }
                        }
                    }
                }

                YMWaveCategoryFilter.GENRES_AND_ARTISTS -> {
                    val filtered = dashboardStations.filter { station ->
                        station.type.lowercase() in setOf("genre", "artist", "epoch", "user")
                    }
                    val source = filtered.ifEmpty { dashboardStations }
                    source.map { Station(it) }
                }
            }
        }
    }
}
