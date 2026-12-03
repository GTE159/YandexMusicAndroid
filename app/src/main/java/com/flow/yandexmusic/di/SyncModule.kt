package com.flow.yandexmusic.di

import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.sync.FlowSyncCoordinator
import com.flow.yandexmusic.sync.FlowSyncTransport
import com.flow.yandexmusic.sync.FlowSyncVaultStorage
import com.flow.yandexmusic.sync.HybridFlowSyncTransport
import com.flow.yandexmusic.sync.SecureVaultFlowSyncStorage
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class SyncModule {

    @Binds
    @Singleton
    abstract fun bindFlowSyncVaultStorage(
        impl: SecureVaultFlowSyncStorage
    ): FlowSyncVaultStorage

    @Binds
    @Singleton
    abstract fun bindFlowSyncTransport(
        transport: HybridFlowSyncTransport
    ): FlowSyncTransport

    @Binds
    @IntoSet
    abstract fun bindFlowSyncCoordinatorLifecycle(
        coordinator: FlowSyncCoordinator
    ): SessionLifecycleListener
}
