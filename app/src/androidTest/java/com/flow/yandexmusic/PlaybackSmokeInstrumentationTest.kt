package com.flow.yandexmusic

import android.Manifest
import android.content.ComponentName
import android.os.Build
import android.os.Bundle
import androidx.lifecycle.Lifecycle
import androidx.media3.common.Player
import androidx.media3.session.MediaController
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionToken
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.rule.GrantPermissionRule
import org.junit.Rule
import com.flow.yandexmusic.audio.service.FlowPlaybackService
import com.flow.yandexmusic.domain.crypto.OfflineCrypto
import com.flow.yandexmusic.domain.model.OfflineEntitlementSnapshot
import com.flow.yandexmusic.domain.model.OfflineLyricsEnvelope
import com.flow.yandexmusic.domain.model.OfflineTrackRecord
import com.flow.yandexmusic.domain.model.YMArtist
import com.flow.yandexmusic.domain.model.YMJson
import com.flow.yandexmusic.domain.model.YMTrack
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class PlaybackSmokeInstrumentationTest {

    @get:Rule
    val grantPermissionRule: GrantPermissionRule = if (Build.VERSION.SDK_INT >= 33) {
        GrantPermissionRule.grant(Manifest.permission.POST_NOTIFICATIONS)
    } else {
        GrantPermissionRule.grant()
    }

    private var entryPoint: DebugSmokeEntryPoint? = null
    private val testOwnerUid = "9001001"
    private val trackId1 = "990011"
    private val trackId2 = "990012"

    @Before
    fun setUp() {
        val appContext = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext
        entryPoint = EntryPointAccessors.fromApplication(appContext, DebugSmokeEntryPoint::class.java)
    }

    @After
    fun tearDown() {
        val ep = entryPoint ?: return
        runBlocking {
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.runOnMainSync {
                ep.playbackController().stopAndClear()
            }
            ep.storageStore().deleteTrack(testOwnerUid, trackId1)
            ep.storageStore().deleteTrack(testOwnerUid, trackId2)
            ep.secureVault().clearSessionSecrets()
            instrumentation.runOnMainSync {
                ep.authService().signOut()
            }
        }
    }

    @Test
    fun savedSessionLaunch_and_realAudioPlayback_and_mediaSessionService_doNotCrash() = runBlocking {
        val ep = requireNotNull(entryPoint)
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val appContext = instrumentation.targetContext.applicationContext
        val secureVault = ep.secureVault()
        val authService = ep.authService()
        val storageStore = ep.storageStore()
        val playbackController = ep.playbackController()
        val orchestrator = ep.orchestrator()
        val progressTracker = ep.progressTracker()

        // 1. Seed a valid cached session into SecureVault (post-login state)
        val snapshot = OfflineEntitlementSnapshot(
            userId = testOwnerUid,
            displayName = "Test Listener",
            hasActiveSubscription = true,
            verifiedAtEpochMs = System.currentTimeMillis(),
            validUntilEpochMs = System.currentTimeMillis() + 86_400_000L
        )
        secureVault.saveToken("y0_test_smoke_token_1234567890")
        secureVault.saveUserId(testOwnerUid)
        secureVault.saveEntitlementJson(
            YMJson.encodeToString(OfflineEntitlementSnapshot.serializer(), snapshot)
        )

        instrumentation.runOnMainSync {
            authService.restoreCachedSessionFromVault(validateOnline = false)
        }
        assertTrue(authService.isAuthenticated.value)
        assertTrue(authService.hasOfflinePlusEntitlement)

        // 2. Seed two real encrypted 4-sec WAV tracks (.ymo) + LRC lyrics into OfflineStorageStore
        val track1 = YMTrack(
            id = trackId1,
            title = "Тестовый Сигнал Первый",
            durationMs = 4_000,
            available = true,
            artists = listOf(YMArtist(id = "701", name = "Synth Engine")),
            lyricsAvailable = true
        )
        val track2 = YMTrack(
            id = trackId2,
            title = "Тестовый Сигнал Второй",
            durationMs = 4_000,
            available = true,
            artists = listOf(YMArtist(id = "702", name = "Wave Core"))
        )

        val wavBytes = generateSineWavBytes(durationSec = 4, frequencyHz = 440.0)
        val key = secureVault.getOrCreateOfflineAudioKey()
        listOf(track1, track2).forEach { track ->
            val ymoFile = storageStore.audioFileFor(track.cleanTrackId)
            OfflineCrypto.encryptToFile(
                inputStream = ByteArrayInputStream(wavBytes),
                outputFile = ymoFile,
                trackId = track.cleanTrackId,
                key = key
            )
            storageStore.saveRecord(
                OfflineTrackRecord(
                    id = track.cleanTrackId,
                    ownerUid = testOwnerUid,
                    track = track,
                    audioFileName = ymoFile.name,
                    codec = "wav",
                    bitrateInKbps = 1411,
                    isLossless = true,
                    fileSizeBytes = ymoFile.length(),
                    hasSyncedLyrics = track.cleanTrackId == trackId1
                )
            )
        }
        storageStore.saveLyrics(
            trackId1,
            OfflineLyricsEnvelope(
                lrc = "[00:00.00] Первая строка\n[00:01.20] Вторая строка"
            )
        )

        // 3. Launch MainActivity into FlowMainShell with authenticated session
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            awaitUntil(10_000L) {
                var resumed = false
                scenario.onActivity { activity ->
                    resumed = activity.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)
                }
                resumed
            }

            // 4. Start real playback via PlaybackController (triggers ExoPlayer + FlowPlaybackService)
            instrumentation.runOnMainSync {
                playbackController.playQueue(
                    tracks = listOf(track1, track2),
                    startIndex = 0
                )
            }

            awaitUntil(12_000L) {
                var orchestratorPlaying = false
                instrumentation.runOnMainSync {
                    orchestratorPlaying = orchestrator.isPlaying()
                }
                playbackController.isPlaying.value &&
                    progressTracker.progress.value.currentTimeSec > 0.2 &&
                    orchestratorPlaying
            }

            assertEquals(trackId1, playbackController.currentTrack.value?.id)
            assertNull(playbackController.errorMessage.value)

            // 5. Connect real Media3 MediaController to FlowPlaybackService (verifies Service, Notification & Session)
            val sessionToken = SessionToken(
                appContext,
                ComponentName(appContext, FlowPlaybackService::class.java)
            )
            val controllerFuture = MediaController.Builder(appContext, sessionToken).buildAsync()
            val mediaController = controllerFuture.get(10, TimeUnit.SECONDS)
            try {
                var controllerMediaId: String? = null
                var controllerPlaying = false
                var canSkipNext = false
                var canSkipPrev = false
                instrumentation.runOnMainSync {
                    controllerMediaId = mediaController.currentMediaItem?.mediaId
                    controllerPlaying = mediaController.isPlaying || mediaController.playWhenReady
                    canSkipNext = mediaController.isCommandAvailable(Player.COMMAND_SEEK_TO_NEXT)
                    canSkipPrev = mediaController.isCommandAvailable(Player.COMMAND_SEEK_TO_PREVIOUS)
                }
                assertEquals(trackId1, controllerMediaId)
                assertTrue(controllerPlaying)
                assertTrue("MediaController should preserve COMMAND_SEEK_TO_NEXT", canSkipNext)
                assertTrue("MediaController should preserve COMMAND_SEEK_TO_PREVIOUS", canSkipPrev)

                // Exercise 10-band Biquad EQ DSP live while audio is playing
                instrumentation.runOnMainSync {
                    playbackController.applyEqualizerPreset("bass_boost")
                    playbackController.seekToSeconds(0.5)
                }
                delay(300)

                // Exercise custom command (like button) & MediaController next-track command on Main thread
                lateinit var likeFuture: com.google.common.util.concurrent.ListenableFuture<androidx.media3.session.SessionResult>
                instrumentation.runOnMainSync {
                    likeFuture = mediaController.sendCustomCommand(
                        SessionCommand(FlowPlaybackService.CUSTOM_COMMAND_TOGGLE_LIKE, Bundle.EMPTY),
                        Bundle.EMPTY
                    )
                }
                assertEquals(0, likeFuture.get(5, TimeUnit.SECONDS).resultCode)

                instrumentation.runOnMainSync {
                    mediaController.seekToNext()
                }
                awaitUntil(10_000L) {
                    playbackController.currentTrack.value?.id == trackId2 &&
                        playbackController.isPlaying.value
                }

                // Exercise pause & resume via MediaController
                instrumentation.runOnMainSync {
                    mediaController.pause()
                }
                awaitUntil(5_000L) {
                    !playbackController.isPlaying.value
                }
                assertFalse(playbackController.isPlaying.value)
            } finally {
                instrumentation.runOnMainSync {
                    mediaController.release()
                }
            }
        }
    }

    private suspend fun awaitUntil(timeoutMs: Long, condition: () -> Boolean) {
        withTimeout(timeoutMs) {
            while (!condition()) {
                delay(100)
            }
        }
    }

    private fun generateSineWavBytes(durationSec: Int, frequencyHz: Double): ByteArray {
        val sampleRate = 44_100
        val channels = 2
        val bitsPerSample = 16
        val totalSamples = sampleRate * durationSec
        val dataSize = totalSamples * channels * (bitsPerSample / 8)
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII))
            putInt(36 + dataSize)
            put("WAVE".toByteArray(Charsets.US_ASCII))
            put("fmt ".toByteArray(Charsets.US_ASCII))
            putInt(16)
            putShort(1)
            putShort(channels.toShort())
            putInt(sampleRate)
            putInt(sampleRate * channels * (bitsPerSample / 8))
            putShort((channels * (bitsPerSample / 8)).toShort())
            putShort(bitsPerSample.toShort())
            put("data".toByteArray(Charsets.US_ASCII))
            putInt(dataSize)
        }.array()

        val out = ByteArrayOutputStream(44 + dataSize)
        out.write(header)
        val sampleBuf = ByteBuffer.allocate(channels * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (i in 0 until totalSamples) {
            val angle = 2.0 * PI * frequencyHz * i / sampleRate
            val pcm = (sin(angle) * 6000.0).toInt().toShort()
            sampleBuf.clear()
            sampleBuf.putShort(pcm)
            sampleBuf.putShort(pcm)
            out.write(sampleBuf.array())
        }
        return out.toByteArray()
    }
}
