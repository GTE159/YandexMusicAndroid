package com.flow.yandexmusic.audio.state

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import javax.inject.Inject
import javax.inject.Singleton

@Immutable
data class PlaybackProgressState(
    val currentTimeSec: Double = 0.0,
    val durationSec: Double = 0.0,
    val bufferedSec: Double = 0.0
)

/**
 * Isolated observable tracker holding high-frequency playback timeline ticks (250ms).
 * Collected STRICTLY inside SeekBar, TimeLabel, and SyncedLyrics views so LazyColumn track lists
 * and the root Scaffold never recompose during playback.
 */
@Singleton
class PlaybackProgressTracker @Inject constructor() {
    private val _progress = MutableStateFlow(PlaybackProgressState())
    val progress: StateFlow<PlaybackProgressState> = _progress.asStateFlow()

    @Volatile
    var isScrubbing: Boolean = false

    fun update(currentTimeSec: Double, durationSec: Double, bufferedSec: Double = 0.0) {
        if (isScrubbing) return
        val safeCurrent = currentTimeSec.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeDuration = durationSec.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val safeBuffered = bufferedSec.takeIf { it.isFinite() && it >= 0.0 } ?: 0.0
        val prev = _progress.value
        if (prev.currentTimeSec != safeCurrent ||
            prev.durationSec != safeDuration ||
            prev.bufferedSec != safeBuffered
        ) {
            _progress.value = PlaybackProgressState(safeCurrent, safeDuration, safeBuffered)
        }
    }

    fun updateImmediateFromScrub(currentTimeSec: Double) {
        val current = _progress.value
        val clamped = currentTimeSec.coerceIn(0.0, current.durationSec.coerceAtLeast(0.0))
        _progress.value = current.copy(currentTimeSec = clamped)
    }

    fun reset() {
        isScrubbing = false
        _progress.value = PlaybackProgressState()
    }
}
