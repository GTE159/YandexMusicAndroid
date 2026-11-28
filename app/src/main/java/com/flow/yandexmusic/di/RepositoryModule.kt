package com.flow.yandexmusic.di

import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.offline.OfflineDownloadManager
import com.flow.yandexmusic.data.repository.LikesRepository
import com.flow.yandexmusic.data.repository.NetworkTrackCreditsFetcher
import com.flow.yandexmusic.data.repository.PlaylistsRepository
import com.flow.yandexmusic.data.repository.TrackCreditsFetcher
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    abstract fun bindTrackCreditsFetcher(
        impl: NetworkTrackCreditsFetcher
    ): TrackCreditsFetcher

    @Binds
    @IntoSet
    abstract fun bindLikesLifecycle(
        repo: LikesRepository
    ): SessionLifecycleListener

    @Binds
    @IntoSet
    abstract fun bindPlaylistsLifecycle(
        repo: PlaylistsRepository
    ): SessionLifecycleListener

    @Binds
    @IntoSet
    abstract fun bindOfflineManagerLifecycle(
        manager: OfflineDownloadManager
    ): SessionLifecycleListener
}
