package com.flow.yandexmusic.di

import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
abstract class AudioModule {

    @Binds
    @IntoSet
    abstract fun bindPlaybackControllerLifecycle(
        playbackController: PlaybackController
    ): SessionLifecycleListener
}
