package com.flow.yandexmusic.data.repository

import com.flow.yandexmusic.data.network.YMNetworkClient
import com.flow.yandexmusic.domain.model.YMFullSearchResult
import com.flow.yandexmusic.domain.model.YMTrack
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class SearchRepository @Inject constructor(
    private val networkClient: YMNetworkClient
) {
    suspend fun searchAll(query: String, page: Int = 0): YMFullSearchResult =
        networkClient.searchAll(query = query, page = page)

    suspend fun searchTracks(query: String, page: Int = 0): List<YMTrack> =
        networkClient.searchTracks(query = query, page = page)
}
