package com.flow.yandexmusic.domain.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.KSerializer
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
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.put
import java.util.UUID

// MARK: - Search Models

@Immutable
@Serializable
data class YMSearchBestResult(
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val id: String? = null,
    val name: String? = null,
    val title: String? = null
)

@Immutable
@Serializable
data class YMSearchBestBlock(
    val type: String? = null,
    val result: YMSearchBestResult? = null
)

@Immutable
@Serializable
data class YMSearchTracksBlock(
    val total: Int? = null,
    val perPage: Int? = null,
    val order: Int? = null,
    @Serializable(with = LossyListSerializer::class)
    val results: List<YMTrack> = emptyList()
)

@Immutable
@Serializable
data class YMSearchArtistsBlock(
    val total: Int? = null,
    @Serializable(with = LossyListSerializer::class)
    val results: List<YMArtist> = emptyList()
)

@Immutable
@Serializable
data class YMSearchAlbumsBlock(
    val total: Int? = null,
    @Serializable(with = LossyListSerializer::class)
    val results: List<YMAlbum> = emptyList()
)

@Immutable
@Serializable
data class YMSearchResponse(
    val type: String? = null,
    val page: Int? = null,
    val total: Int? = null,
    val perPage: Int? = null,
    val text: String? = null,
    val tracks: YMSearchTracksBlock? = null,
    val best: YMSearchBestBlock? = null,
    val artists: YMSearchArtistsBlock? = null,
    val albums: YMSearchAlbumsBlock? = null
)

@Immutable
data class YMFullSearchResult(
    val tracks: List<YMTrack> = emptyList(),
    val artists: List<YMArtist> = emptyList(),
    val albums: List<YMAlbum> = emptyList()
)

@Immutable
@Serializable
data class YMArtistTracksResponse(
    @Serializable(with = LossyListSerializer::class)
    val tracks: List<YMTrack> = emptyList()
)

// MARK: - Chart Models

@Immutable
@Serializable
data class YMChartPosition(
    @Serializable(with = FlexibleNullableIntSerializer::class)
    val position: Int? = 0,
    val progress: String? = null,
    val shift: Int? = null,
    val listeners: Int? = null
) {
    val safePosition: Int get() = position ?: 0

    val progressSymbol: String
        get() = when (progress) {
            "up" -> "▲"
            "down" -> "▼"
            "new" -> "NEW"
            else -> "—"
        }
}

@Immutable
@Serializable(with = YMChartItemSerializer::class)
data class YMChartItem(
    val id: String,
    val track: YMTrack? = null,
    val chart: YMChartPosition? = null
)

object YMChartItemSerializer : KSerializer<YMChartItem> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMChartItem") {
        element<String>("id")
    }

    override fun deserialize(decoder: Decoder): YMChartItem {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")

        val decodedId = obj.flexibleString("id")
        val decodedTrack = (obj["track"] as? JsonObject)?.let {
            try {
                jsonDecoder.json.decodeFromJsonElement(YMTrack.serializer(), it)
            } catch (_: Exception) {
                null
            }
        }
        val resolvedId = decodedId ?: decodedTrack?.id
            ?: throw SerializationException("YMChartItem requires id or track")
        val chartPos = (obj["chart"] as? JsonObject)?.let {
            try {
                jsonDecoder.json.decodeFromJsonElement(YMChartPosition.serializer(), it)
            } catch (_: Exception) {
                null
            }
        }

        return YMChartItem(
            id = resolvedId,
            track = decodedTrack,
            chart = chartPos
        )
    }

    override fun serialize(encoder: Encoder, value: YMChartItem) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    value.track?.let { put("track", encoder.json.encodeToJsonElement(it)) }
                    value.chart?.let { put("chart", encoder.json.encodeToJsonElement(it)) }
                }
            )
        }
    }
}

@Immutable
@Serializable
data class YMChartBlock(
    @Serializable(with = FlexibleNullableStringSerializer::class)
    val id: String? = null,
    val title: String? = null,
    val description: String? = null,
    @Serializable(with = LossyListSerializer::class)
    val tracks: List<YMChartItem> = emptyList()
)

@Immutable
@Serializable
data class YMChartResponse(
    val chart: YMChartBlock? = null
)

// MARK: - Album With Tracks

@Immutable
@Serializable(with = YMAlbumWithTracksSerializer::class)
data class YMAlbumWithTracks(
    val id: String,
    val title: String,
    val year: Int? = null,
    val releaseDate: String? = null,
    val coverUri: String? = null,
    val genre: String? = null,
    val trackCount: Int? = null,
    val likesCount: Int? = null,
    val artists: List<YMArtist> = emptyList(),
    val volumes: List<List<YMTrack>> = emptyList()
) {
    val allTracks: List<YMTrack>
        get() = volumes.flatten()

    val artistsString: String
        get() = if (artists.isEmpty()) "Неизвестный исполнитель" else artists.joinToString(", ") { it.name }

    val formattedInfo: String
        get() {
            val parts = ArrayList<String>()
            year?.let { parts.add(it.toString()) }
            if (!genre.isNullOrEmpty()) {
                parts.add(genre.replaceFirstChar { it.uppercase() })
            }
            val count = trackCount ?: allTracks.size
            if (count > 0) {
                parts.add("$count трек${tracksSuffix(count)}")
            }
            return parts.joinToString(" · ")
        }

    fun coverUrl(size: YMCoverSize = YMCoverSize.LARGE): String? =
        YMCoverURLBuilder.buildUrl(coverUri, size)

    private fun tracksSuffix(count: Int): String {
        val mod10 = count % 10
        val mod100 = count % 100
        if (mod100 in 11..19) return "ов"
        if (mod10 == 1) return ""
        if (mod10 in 2..4) return "а"
        return "ов"
    }
}

object YMAlbumWithTracksSerializer : KSerializer<YMAlbumWithTracks> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMAlbumWithTracks") {
        element<String>("id")
        element<String>("title")
    }

    override fun deserialize(decoder: Decoder): YMAlbumWithTracks {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")

        val id = obj.flexibleString("id")?.takeIf { it.isNotEmpty() } ?: UUID.randomUUID().toString()
        val title = obj.flexibleString("title") ?: "Unknown Album"
        val artists = jsonDecoder.decodeLossyArray(obj, "artists", YMArtist.serializer())

        val rawVolumes = obj["volumes"] as? JsonArray
        val volumes = if (rawVolumes != null) {
            rawVolumes.mapNotNull { volEl ->
                val trackArray = volEl as? JsonArray ?: return@mapNotNull null
                val tracks = ArrayList<YMTrack>(trackArray.size)
                for (item in trackArray) {
                    if (item is JsonNull) continue
                    try {
                        tracks.add(jsonDecoder.json.decodeFromJsonElement(YMTrack.serializer(), item))
                    } catch (_: Exception) {
                        // Skip malformed track
                    }
                }
                tracks
            }
        } else {
            emptyList()
        }

        return YMAlbumWithTracks(
            id = id,
            title = title,
            year = obj.flexibleInt("year"),
            releaseDate = obj.flexibleString("releaseDate"),
            coverUri = obj.flexibleString("coverUri", "ogImage"),
            genre = obj.flexibleString("genre"),
            trackCount = obj.flexibleInt("trackCount"),
            likesCount = obj.flexibleInt("likesCount"),
            artists = artists,
            volumes = volumes
        )
    }

    override fun serialize(encoder: Encoder, value: YMAlbumWithTracks) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    put("title", value.title)
                    value.year?.let { put("year", it) }
                    value.releaseDate?.let { put("releaseDate", it) }
                    value.coverUri?.let { put("coverUri", it) }
                    value.genre?.let { put("genre", it) }
                    value.trackCount?.let { put("trackCount", it) }
                    value.likesCount?.let { put("likesCount", it) }
                    put("artists", encoder.json.encodeToJsonElement(value.artists))
                    put("volumes", encoder.json.encodeToJsonElement(value.volumes))
                }
            )
        }
    }
}

// MARK: - Artist Details

@Immutable
@Serializable
data class YMArtistStats(
    val lastMonthListeners: Int? = null,
    val lastMonthListenersDelta: Int? = null
) {
    val formattedListeners: String
        get() {
            val count = lastMonthListeners ?: return ""
            if (count <= 0) return ""
            val digits = count.toString()
            if (digits.length <= 3) return "$digits слушателей за месяц"
            val sb = StringBuilder(digits.length + digits.length / 3)
            for (idx in digits.indices) {
                val remaining = digits.length - idx
                if (idx > 0 && remaining % 3 == 0) sb.append(' ')
                sb.append(digits[idx])
            }
            return "$sb слушателей за месяц"
        }
}

@Immutable
@Serializable
data class YMArtistCounts(
    val tracks: Int? = null,
    val directAlbums: Int? = null,
    val alsoAlbums: Int? = null,
    val similarArtists: Int? = null
)

@Immutable
@Serializable(with = YMArtistDescriptionSerializer::class)
data class YMArtistDescription(
    val text: String? = null
)

object YMArtistDescriptionSerializer : KSerializer<YMArtistDescription> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMArtistDescription") {
        element<String?>("text", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMArtistDescription {
        if (decoder is JsonDecoder) {
            return when (val el = decoder.decodeJsonElement()) {
                is JsonPrimitive -> YMArtistDescription(el.contentOrNull)
                is JsonObject -> YMArtistDescription(el.flexibleString("text"))
                else -> YMArtistDescription(null)
            }
        }
        return YMArtistDescription(null)
    }

    override fun serialize(encoder: Encoder, value: YMArtistDescription) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    value.text?.let { put("text", it) }
                }
            )
        }
    }
}

@Immutable
@Serializable
data class YMArtistBriefInfo(
    val artist: YMArtist,
    @Serializable(with = LossyListSerializer::class)
    val albums: List<YMAlbum> = emptyList(),
    @Serializable(with = LossyListSerializer::class)
    val alsoAlbums: List<YMAlbum> = emptyList(),
    @Serializable(with = LossyListSerializer::class)
    val popularTracks: List<YMTrack> = emptyList(),
    @Serializable(with = LossyListSerializer::class)
    val similarArtists: List<YMArtist> = emptyList(),
    val stats: YMArtistStats? = null,
    val counts: YMArtistCounts? = null,
    val description: YMArtistDescription? = null
)

// MARK: - Likes Library Response

@Immutable
@Serializable(with = YMLikedTrackItemSerializer::class)
data class YMLikedTrackItem(
    val id: String,
    val albumId: String? = null
) {
    val trackIdentifier: String
        get() = if (!albumId.isNullOrEmpty()) "$id:$albumId" else id
}

object YMLikedTrackItemSerializer : KSerializer<YMLikedTrackItem> {
    override val descriptor: SerialDescriptor = buildClassSerialDescriptor("YMLikedTrackItem") {
        element<String>("id")
        element<String?>("albumId", isOptional = true)
    }

    override fun deserialize(decoder: Decoder): YMLikedTrackItem {
        val jsonDecoder = decoder as? JsonDecoder
            ?: throw SerializationException("Expected JsonDecoder")
        val obj = jsonDecoder.decodeJsonElement() as? JsonObject
            ?: throw SerializationException("Expected JsonObject")

        val directId = obj.flexibleString("id")
        if (directId != null) {
            return YMLikedTrackItem(id = directId, albumId = obj.flexibleString("albumId"))
        }
        val nestedTrack = obj["track"] as? JsonObject
        val nestedId = nestedTrack?.flexibleString("id")
        if (nestedId != null) {
            return YMLikedTrackItem(id = nestedId, albumId = nestedTrack.flexibleString("albumId"))
        }
        return YMLikedTrackItem(id = UUID.randomUUID().toString(), albumId = null)
    }

    override fun serialize(encoder: Encoder, value: YMLikedTrackItem) {
        if (encoder is JsonEncoder) {
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    value.albumId?.let { put("albumId", it) }
                }
            )
        }
    }
}

@Immutable
@Serializable
data class YMLibraryData(
    @Serializable(with = LossyListSerializer::class)
    val tracks: List<YMLikedTrackItem>? = null
)

@Immutable
@Serializable
data class YMLikesLibraryResponse(
    val library: YMLibraryData? = null,
    @Serializable(with = LossyListSerializer::class)
    val tracks: List<YMLikedTrackItem>? = null
) {
    val allLikedItems: List<YMLikedTrackItem>
        get() = library?.tracks ?: tracks ?: emptyList()

    val allTrackIds: List<String>
        get() = allLikedItems.map { it.id }
}
