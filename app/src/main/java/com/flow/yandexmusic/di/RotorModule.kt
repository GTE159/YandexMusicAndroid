package com.flow.yandexmusic.di

import com.flow.yandexmusic.data.auth.SessionLifecycleListener
import com.flow.yandexmusic.data.rotor.RotorApiModeProvider
import com.flow.yandexmusic.data.rotor.RotorDiagnosticsSink
import com.flow.yandexmusic.data.rotor.RotorDiagnosticsStore
import com.flow.yandexmusic.data.rotor.SavedWavePresetStore
import com.flow.yandexmusic.data.rotor.SettingsRotorApiModeProvider
import com.flow.yandexmusic.data.rotor.WaveSessionController
import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet

@Module
@InstallIn(SingletonComponent::class)
abstract class RotorModule {

    @Binds
    abstract fun bindRotorDiagnosticsSink(
        store: RotorDiagnosticsStore
    ): RotorDiagnosticsSink

    @Binds
    abstract fun bindRotorApiModeProvider(
        provider: SettingsRotorApiModeProvider
    ): RotorApiModeProvider

    @Binds
    @IntoSet
    abstract fun bindSavedWavePresetStoreLifecycle(
        store: SavedWavePresetStore
    ): SessionLifecycleListener

    @Binds
    @IntoSet
    abstract fun bindWaveSessionControllerLifecycle(
        controller: WaveSessionController
    ): SessionLifecycleListener
}
