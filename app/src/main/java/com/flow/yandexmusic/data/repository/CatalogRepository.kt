package com.flow.yandexmusic.data.repository

import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.model.YMAlbumWithTracks
import com.flow.yandexmusic.domain.model.YMArtistBriefInfo
import com.flow.yandexmusic.domain.model.YMChartItem
import com.flow.yandexmusic.domain.model.YMSyncedLyrics
import com.flow.yandexmusic.domain.model.YMTrack
import com.flow.yandexmusic.domain.model.YMTrackSupplement
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class CatalogRepository @Inject constructor(
    private val networkClient: YMNetworkClient
) {
    suspend fun fetchArtistBriefInfo(artistId: String): YMArtistBriefInfo =
        networkClient.fetchArtistBriefInfo(artistId)

    suspend fun fetchArtistTracks(artistId: String, page: Int = 0, pageSize: Int = 20): List<YMTrack> =
        networkClient.fetchArtistTracks(artistId, page, pageSize)

    suspend fun fetchAlbumWithTracks(albumId: String): YMAlbumWithTracks =
        networkClient.fetchAlbumWithTracks(albumId)

    suspend fun fetchChart(): List<YMChartItem> =
        networkClient.fetchChart()

    suspend fun fetchTrackSupplement(trackId: String): YMTrackSupplement =
        networkClient.fetchTrackSupplement(trackId)

    suspend fun fetchTrackLyricsLRC(trackId: String): YMSyncedLyrics? =
        networkClient.fetchTrackLyricsLRC(trackId)

    suspend fun fetchSimilarTracks(trackId: String): List<YMTrack> =
        networkClient.fetchSimilarTracks(trackId)
}
