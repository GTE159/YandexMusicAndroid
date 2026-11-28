package com.flow.yandexmusic.data.rotor

import com.flow.yandexmusic.data.local.SecureVault
import com.flow.yandexmusic.data.local.SettingsDataStore
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMRotorAPIMode
import com.flow.yandexmusic.domain.model.YMRotorDiagnostics
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import javax.inject.Inject
import javax.inject.Singleton

interface RotorDiagnosticsSink {
    fun recordUpdate(updated: YMRotorDiagnostics)
    fun reset()
}

interface RotorApiModeProvider {
    suspend fun currentRotorApiMode(): YMRotorAPIMode
}

@Singleton
class SettingsRotorApiModeProvider @Inject constructor(
    private val settingsDataStore: SettingsDataStore
) : RotorApiModeProvider {
    override suspend fun currentRotorApiMode(): YMRotorAPIMode =
        settingsDataStore.current().rotorApiMode
}

@Singleton
class RotorDiagnosticsStore @Inject constructor(
    private val secureVault: SecureVault,
    private val json: Json = YMJson
) : RotorDiagnosticsSink {
    @Serializable
    private data class PersistedDiagnostics(
        val activeProtocol: String = "Не запущена",
        val isFallbackActive: Boolean = false,
        val activeLevel: Int = 0,
        val activeSeeds: List<String> = emptyList(),
        val fetchedTracksCount: Int = 0,
        val filteredDuplicatesCount: Int = 0,
        val lastFallbackReason: String? = null,
        val lastUpdatedEpochMs: Long? = null
    )

    private val _diagnostics = MutableStateFlow(loadInitial())
    val diagnostics: StateFlow<YMRotorDiagnostics> = _diagnostics.asStateFlow()

    override fun recordUpdate(updated: YMRotorDiagnostics) {
        _diagnostics.value = updated
        runCatching {
            val persisted = PersistedDiagnostics(
                activeProtocol = updated.activeProtocol,
                isFallbackActive = updated.isFallbackActive,
                activeLevel = updated.activeLevel,
                activeSeeds = updated.activeSeeds.take(10),
                fetchedTracksCount = updated.fetchedTracksCount,
                filteredDuplicatesCount = updated.filteredDuplicatesCount,
                lastFallbackReason = updated.lastFallbackReason,
                lastUpdatedEpochMs = updated.lastUpdatedEpochMs
            )
            secureVault.saveRotorDiagnosticsJson(
                json.encodeToString(PersistedDiagnostics.serializer(), persisted)
            )
        }
    }

    override fun reset() {
        _diagnostics.value = YMRotorDiagnostics()
    }

    private fun loadInitial(): YMRotorDiagnostics {
        val raw = secureVault.getRotorDiagnosticsJson() ?: return YMRotorDiagnostics()
        return runCatching {
            val p = json.decodeFromString(PersistedDiagnostics.serializer(), raw)
            YMRotorDiagnostics(
                activeProtocol = p.activeProtocol,
                isFallbackActive = p.isFallbackActive,
                activeLevel = p.activeLevel,
                activeSeeds = p.activeSeeds,
                fetchedTracksCount = p.fetchedTracksCount,
                filteredDuplicatesCount = p.filteredDuplicatesCount,
                lastFallbackReason = p.lastFallbackReason,
                lastUpdatedEpochMs = p.lastUpdatedEpochMs
            )
        }.getOrDefault(YMRotorDiagnostics())
    }
}
