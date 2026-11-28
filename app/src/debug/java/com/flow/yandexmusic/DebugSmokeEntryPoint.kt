package com.flow.yandexmusic

import com.flow.yandexmusic.audio.service.CrossfadeOrchestrator
import com.flow.yandexmusic.audio.state.PlaybackController
import com.flow.yandexmusic.audio.state.PlaybackProgressTracker
import com.flow.yandexmusic.data.auth.AuthService
import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.data.offline.OfflineStorageStore
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

@EntryPoint
@InstallIn(SingletonComponent::class)
interface DebugSmokeEntryPoint {
    fun authService(): AuthService
    fun secureVault(): SecureVault
    fun playbackController(): PlaybackController
    fun orchestrator(): CrossfadeOrchestrator
    fun storageStore(): OfflineStorageStore
    fun progressTracker(): PlaybackProgressTracker
}
