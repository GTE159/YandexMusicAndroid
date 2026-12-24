package com.flow.yandexmusic.audio.service

import android.os.Handler
import android.view.KeyEvent
import android.view.ViewConfiguration

/**
 * Deterministic media-button dispatcher shared by [FlowPlaybackService] for wired/Bluetooth
 * headphone events (`KEYCODE_HEADSETHOOK`, `KEYCODE_MEDIA_*`) and notification action intents.
 *
 * Bypasses Media3's `applyMediaButtonKeyEvent` quirks (dropped single-tap `KEYCODE_HEADSETHOOK`
 * and internal notification-controller command-queue routing) by invoking playback callbacks directly
 * while preserving standard 300ms double-tap Play/Pause -> Next detection for legacy/hardware inputs.
 */
internal class MediaButtonDispatchController(
    private val scheduleDelayed: (delayMs: Long, Runnable) -> Unit,
    private val cancelScheduled: (Runnable) -> Unit,
    private val doubleTapTimeoutMs: Long = ViewConfiguration.getDoubleTapTimeout().toLong().coerceAtLeast(200L),
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onTogglePlayPause: () -> Unit,
    private val onNext: () -> Unit,
    private val onPrevious: () -> Unit
) {

    constructor(
        handler: Handler,
        onPlay: () -> Unit,
        onPause: () -> Unit,
        onTogglePlayPause: () -> Unit,
        onNext: () -> Unit,
        onPrevious: () -> Unit
    ) : this(
        scheduleDelayed = { delayMs, runnable -> handler.postDelayed(runnable, delayMs) },
        cancelScheduled = { runnable -> handler.removeCallbacks(runnable) },
        onPlay = onPlay,
        onPause = onPause,
        onTogglePlayPause = onTogglePlayPause,
        onNext = onNext,
        onPrevious = onPrevious
    )

    private var pendingPlayPauseRunnable: Runnable? = null

    fun isHandledMediaKeyCode(keyCode: Int): Boolean = when (keyCode) {
        KeyEvent.KEYCODE_HEADSETHOOK,
        KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
        KeyEvent.KEYCODE_MEDIA_PLAY,
        KeyEvent.KEYCODE_MEDIA_PAUSE,
        KeyEvent.KEYCODE_MEDIA_STOP,
        KeyEvent.KEYCODE_MEDIA_NEXT,
        KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD,
        KeyEvent.KEYCODE_MEDIA_PREVIOUS,
        KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> true
        else -> false
    }

    /**
     * Handles a raw [KeyEvent] from headphones or notification actions.
     *
     * @param enableDoubleTapDetection When `true` (legacy/Bluetooth hardware controllers), single vs
     *   double taps on [KeyEvent.KEYCODE_HEADSETHOOK] / [KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE]
     *   disambiguate between toggle-play-pause and next track. When `false`, Play/Pause toggles
     *   immediately.
     * @return `true` if the key event belongs to handled media transport keys and was consumed.
     */
    fun handleKeyEvent(
        action: Int,
        keyCode: Int,
        repeatCount: Int,
        enableDoubleTapDetection: Boolean
    ): Boolean {
        if (!isHandledMediaKeyCode(keyCode)) return false
        if (action != KeyEvent.ACTION_DOWN) {
            // Consume matching ACTION_UP so framework doesn't re-dispatch after ACTION_DOWN.
            return true
        }
        if (repeatCount > 0) {
            // Do not rapid-fire toggles/skips while user holds a physical button down.
            flushPendingPlayPause()
            return true
        }

        when (keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK -> {
                if (!enableDoubleTapDetection) {
                    clearPendingPlayPause()
                    onTogglePlayPause()
                    return true
                }
                val existing = pendingPlayPauseRunnable
                if (existing != null) {
                    cancelScheduled(existing)
                    pendingPlayPauseRunnable = null
                    onNext()
                } else {
                    lateinit var task: Runnable
                    task = Runnable {
                        if (pendingPlayPauseRunnable === task) {
                            pendingPlayPauseRunnable = null
                            onTogglePlayPause()
                        }
                    }
                    pendingPlayPauseRunnable = task
                    scheduleDelayed(doubleTapTimeoutMs, task)
                }
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                flushPendingPlayPause()
                onPlay()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE,
            KeyEvent.KEYCODE_MEDIA_STOP -> {
                flushPendingPlayPause()
                onPause()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_NEXT,
            KeyEvent.KEYCODE_MEDIA_SKIP_FORWARD -> {
                flushPendingPlayPause()
                onNext()
                return true
            }

            KeyEvent.KEYCODE_MEDIA_PREVIOUS,
            KeyEvent.KEYCODE_MEDIA_SKIP_BACKWARD -> {
                flushPendingPlayPause()
                onPrevious()
                return true
            }

            else -> return false
        }
    }

    fun flushPendingPlayPause() {
        val pending = pendingPlayPauseRunnable ?: return
        pendingPlayPauseRunnable = null
        cancelScheduled(pending)
        onTogglePlayPause()
    }

    fun clearPendingPlayPause() {
        val pending = pendingPlayPauseRunnable ?: return
        pendingPlayPauseRunnable = null
        cancelScheduled(pending)
    }
}
