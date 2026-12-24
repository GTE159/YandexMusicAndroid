package com.flow.yandexmusic.audio.service

import android.view.KeyEvent
import com.google.common.util.concurrent.MoreExecutors
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class FlowSessionBitmapLoaderAndMediaButtonTest {

    @Test
    fun mediaButtonController_singleTapHeadsethookAndPlayPause_togglesAfterTimeout_whileDoubleTapSkipsNext() {
        val scheduled = mutableListOf<Runnable>()
        var playCount = 0
        var pauseCount = 0
        var toggleCount = 0
        var nextCount = 0
        var previousCount = 0

        val controller = MediaButtonDispatchController(
            scheduleDelayed = { _, runnable -> scheduled += runnable },
            cancelScheduled = { runnable -> scheduled.remove(runnable) },
            doubleTapTimeoutMs = 300L,
            onPlay = { playCount++ },
            onPause = { pauseCount++ },
            onTogglePlayPause = { toggleCount++ },
            onNext = { nextCount++ },
            onPrevious = { previousCount++ }
        )

        // Single tap KEYCODE_HEADSETHOOK DOWN + UP (legacy controller)
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK, 0, enableDoubleTapDetection = true))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_HEADSETHOOK, 0, enableDoubleTapDetection = true))
        assertEquals(0, toggleCount)
        assertEquals(1, scheduled.size)

        // Timeout fires -> toggles play/pause once
        scheduled.removeAt(0).run()
        assertEquals(1, toggleCount)
        assertEquals(0, nextCount)

        // Double tap KEYCODE_MEDIA_PLAY_PAUSE -> skips next without toggling play/pause
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0, enableDoubleTapDetection = true))
        assertEquals(1, scheduled.size)
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0, enableDoubleTapDetection = true))
        assertEquals(0, scheduled.size)
        assertEquals(1, nextCount)
        assertEquals(1, toggleCount)

        // Notification controller (enableDoubleTapDetection = false) executes immediately
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK, 0, enableDoubleTapDetection = false))
        assertEquals(2, toggleCount)
        assertEquals(0, scheduled.size)

        // Direct Bluetooth keys (PLAY / PAUSE / NEXT / PREVIOUS / STOP)
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0, enableDoubleTapDetection = true))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0, enableDoubleTapDetection = true))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_STOP, 0, enableDoubleTapDetection = true))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, 0, enableDoubleTapDetection = true))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, 0, enableDoubleTapDetection = true))
        assertEquals(1, playCount)
        assertEquals(2, pauseCount)
        assertEquals(2, nextCount)
        assertEquals(1, previousCount)

        // Long-press repeat events must not trigger duplicate toggles/skips
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, 1, enableDoubleTapDetection = true))
        assertEquals(2, nextCount)

        // Non-media keys are ignored
        assertFalse(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_VOLUME_UP, 0, enableDoubleTapDetection = true))
    }

    @Test
    fun artworkLoaderEngine_usesSyncMemoryCacheAndLruBeyondSingleEntry() {
        val executor = MoreExecutors.listeningDecorator(Executors.newSingleThreadExecutor())
        try {
            val syncMemory = mutableMapOf<String, String>()
            val asyncFetchCount = AtomicInteger(0)

            val engine = ArtworkBitmapLoaderEngine(
                executor = executor,
                isEntryValid = { it.isNotEmpty() },
                normalizeEntry = { it },
                syncMemoryLookup = { key -> syncMemory[key] },
                asyncKeyLoader = { key ->
                    asyncFetchCount.incrementAndGet()
                    "loaded:$key"
                },
                byteArrayDecoder = { data -> "bytes:${data.size}:${data[0]}" },
                maxUriEntries = 2,
                maxBytesEntries = 2
            )

            // Sync memory hit completes immediately without async fetch
            syncMemory["https://avatars.yandex.net/track1/300x300"] = "mem:track1"
            val f1 = engine.loadByKey("https://avatars.yandex.net/track1/300x300")
            assertTrue(f1.isDone)
            assertEquals("mem:track1", f1.get())
            assertEquals(0, asyncFetchCount.get())

            // Async fetch populates LRU; loading a second URL does NOT evict the first
            val f2 = engine.loadByKey("https://avatars.yandex.net/track2/300x300")
            assertEquals("loaded:https://avatars.yandex.net/track2/300x300", f2.get())
            assertEquals(1, asyncFetchCount.get())

            // Re-fetching track 2 hits LRU synchronously
            val f2Cached = engine.loadByKey("https://avatars.yandex.net/track2/300x300")
            assertTrue(f2Cached.isDone)
            assertEquals("loaded:https://avatars.yandex.net/track2/300x300", f2Cached.get())
            assertEquals(1, asyncFetchCount.get())

            // Same-size different byte arrays do not collide due to SHA-256 content keys
            val b1 = byteArrayOf(1, 2, 3, 4)
            val b2 = byteArrayOf(9, 2, 3, 4)
            assertEquals("bytes:4:1", engine.decodeBytes(b1).get())
            assertEquals("bytes:4:9", engine.decodeBytes(b2).get())
            val b1Cached = engine.decodeBytes(b1)
            assertTrue(b1Cached.isDone)
            assertEquals("bytes:4:1", b1Cached.get())
        } finally {
            executor.shutdownNow()
        }
    }

    @Test
    fun artworkVariantMatcher_prefersLargerCachedYandexCoverUrlVariants() {
        val requested = "https://avatars.yandex.net/get-music-content/12345/abcde/300x300"
        val matchLarge = FlowSessionBitmapLoader.selectPreferredVariantKey(
            cachedKeys = listOf(
                "https://avatars.yandex.net/get-music-content/12345/abcde/200x200",
                "https://avatars.yandex.net/get-music-content/12345/abcde/400x400"
            ),
            requestedUriKey = requested
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcde/400x400",
            matchLarge
        )

        val matchMedium = FlowSessionBitmapLoader.selectPreferredVariantKey(
            cachedKeys = listOf(
                "https://avatars.yandex.net/get-music-content/12345/other/400x400",
                "https://avatars.yandex.net/get-music-content/12345/abcde/200x200"
            ),
            requestedUriKey = requested
        )
        assertEquals(
            "https://avatars.yandex.net/get-music-content/12345/abcde/200x200",
            matchMedium
        )

        val noMatch = FlowSessionBitmapLoader.selectPreferredVariantKey(
            cachedKeys = listOf("https://avatars.yandex.net/get-music-content/12345/abcde/100x100"),
            requestedUriKey = requested
        )
        assertNull(noMatch)
    }

    @Test
    fun artworkLoaderEngine_coalescesConcurrentRequestsForSameKey() {
        val executor = MoreExecutors.listeningDecorator(Executors.newFixedThreadPool(2))
        val gate = CountDownLatch(1)
        val fetches = AtomicInteger(0)
        try {
            val engine = ArtworkBitmapLoaderEngine(
                executor = executor,
                isEntryValid = { true },
                normalizeEntry = { it },
                syncMemoryLookup = { null },
                asyncKeyLoader = { key ->
                    fetches.incrementAndGet()
                    gate.await(2, TimeUnit.SECONDS)
                    "art:$key"
                },
                byteArrayDecoder = { "" }
            )

            val future1 = engine.loadByKey("https://avatars.yandex.net/track99/300x300")
            val future2 = engine.loadByKey("https://avatars.yandex.net/track99/300x300")
            gate.countDown()

            assertEquals("art:https://avatars.yandex.net/track99/300x300", future1.get(2, TimeUnit.SECONDS))
            assertEquals("art:https://avatars.yandex.net/track99/300x300", future2.get(2, TimeUnit.SECONDS))
            assertEquals(1, fetches.get())
        } finally {
            gate.countDown()
            executor.shutdownNow()
        }
    }

    @Test
    fun mediaButtonController_preservesCommandsAcrossModeSwitchesBetweenLocalAndRemote() {
        var isRemote = false
        var localPlay = 0
        var localPause = 0
        var localNext = 0
        var localPrev = 0
        var remotePlay = 0
        var remotePause = 0
        var remoteNext = 0
        var remotePrev = 0

        val controller = MediaButtonDispatchController(
            scheduleDelayed = { _, runnable -> runnable.run() },
            cancelScheduled = {},
            onPlay = { if (isRemote) remotePlay++ else localPlay++ },
            onPause = { if (isRemote) remotePause++ else localPause++ },
            onTogglePlayPause = { if (isRemote) remotePause++ else localPause++ },
            onNext = { if (isRemote) remoteNext++ else localNext++ },
            onPrevious = { if (isRemote) remotePrev++ else localPrev++ }
        )

        // LOCAL headset sequence
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_HEADSETHOOK, 0, enableDoubleTapDetection = false))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0, enableDoubleTapDetection = false))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, 0, enableDoubleTapDetection = false))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, 0, enableDoubleTapDetection = false))

        // Switch to REMOTE and repeat headset sequence
        isRemote = true
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, 0, enableDoubleTapDetection = false))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0, enableDoubleTapDetection = false))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0, enableDoubleTapDetection = false))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, 0, enableDoubleTapDetection = false))
        assertTrue(controller.handleKeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PREVIOUS, 0, enableDoubleTapDetection = false))

        assertEquals(1, localPlay)
        assertEquals(1, localPause)
        assertEquals(1, localNext)
        assertEquals(1, localPrev)
        assertEquals(1, remotePlay)
        assertEquals(2, remotePause)
        assertEquals(1, remoteNext)
        assertEquals(1, remotePrev)
    }
}
