package com.flow.yandexmusic.di

import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.auth.CurrentUserIdProvider
import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.Multibinds

@Module
@InstallIn(SingletonComponent::class)
abstract class AuthModule {
    @Multibinds
    abstract fun bindSessionLifecycleListeners(): Set<SessionLifecycleListener>

    @Binds
    abstract fun bindCurrentUserIdProvider(
        authService: AuthService
    ): CurrentUserIdProvider
}
