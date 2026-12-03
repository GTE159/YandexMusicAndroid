package com.flow.yandexmusic.audio.service

import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.lang.reflect.Proxy

class FlowSessionPlayerTest {

    private class FakeDelegateState {
        var availableCommands: Player.Commands = Player.Commands.EMPTY
        var mediaMetadata: MediaMetadata = MediaMetadata.EMPTY
        var currentMediaItem: MediaItem? = null
        val listeners = mutableListOf<Player.Listener>()

        fun createProxy(): Player {
            return Proxy.newProxyInstance(
                Player::class.java.classLoader,
                arrayOf(Player::class.java)
            ) { _, method, args ->
                when (method.name) {
                    "getAvailableCommands" -> availableCommands
                    "isCommandAvailable" -> availableCommands.contains(args!![0] as Int)
                    "getMediaMetadata" -> mediaMetadata
                    "getCurrentMediaItem" -> currentMediaItem
                    "addListener" -> {
                        listeners += args!![0] as Player.Listener
                        Unit
                    }
                    "removeListener" -> {
                        listeners -= args!![0] as Player.Listener
                        Unit
                    }
                    else -> defaultReturn(method.returnType)
                }
            } as Player
        }

        private fun defaultReturn(type: Class<*>): Any? {
            return when {
                type == java.lang.Boolean.TYPE -> false
                type == java.lang.Integer.TYPE -> 0
                type == java.lang.Long.TYPE -> 0L
                type == java.lang.Float.TYPE -> 0f
                type == java.lang.Double.TYPE -> 0.0
                else -> null
            }
        }
    }

    @Test
    fun guaranteedCommands_and_isCommandAvailable_exposeSkipAndMetadataWhenDelegateIsEmpty() {
        val fake = FakeDelegateState()
        val sessionPlayer = FlowSessionPlayer(
            delegate = fake.createProxy(),
            onPlayAction = {},
            onPauseAction = {},
            onSeekToSecondsAction = {},
            onNextAction = {},
            onPreviousAction = {}
        )

        val expected = listOf(
            Player.COMMAND_PLAY_PAUSE,
            Player.COMMAND_PREPARE,
            Player.COMMAND_STOP,
            Player.COMMAND_SEEK_TO_DEFAULT_POSITION,
            Player.COMMAND_SEEK_IN_CURRENT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_NEXT,
            Player.COMMAND_SEEK_TO_NEXT_MEDIA_ITEM,
            Player.COMMAND_SEEK_TO_PREVIOUS,
            Player.COMMAND_SEEK_TO_PREVIOUS_MEDIA_ITEM,
            Player.COMMAND_GET_CURRENT_MEDIA_ITEM,
            Player.COMMAND_GET_METADATA,
            Player.COMMAND_GET_TIMELINE
        )
        expected.forEach { cmd ->
            assertTrue(
                "GUARANTEED_SESSION_COMMANDS missing $cmd",
                cmd in FlowSessionPlayer.GUARANTEED_SESSION_COMMANDS
            )
            assertTrue(
                "isCommandAvailable($cmd) must remain true",
                sessionPlayer.isCommandAvailable(cmd)
            )
        }
    }

    @Test
    fun listenerWrapper_replacesDelegateOnEventsAndPropagatesAugmentedCommands() {
        val fake = FakeDelegateState()
        val delegate = fake.createProxy()
        val sessionPlayer = FlowSessionPlayer(
            delegate = delegate,
            onPlayAction = {},
            onPauseAction = {},
            onSeekToSecondsAction = {},
            onNextAction = {},
            onPreviousAction = {}
        )

        var availableCommandsCallbackCount = 0
        var lastCommands: Player.Commands? = null
        var observedEventsPlayer: Player? = null
        val listener = object : Player.Listener {
            override fun onAvailableCommandsChanged(availableCommands: Player.Commands) {
                availableCommandsCallbackCount++
                lastCommands = availableCommands
            }

            override fun onEvents(player: Player, events: Player.Events) {
                observedEventsPlayer = player
            }
        }

        sessionPlayer.addListener(listener)
        assertEquals(1, fake.listeners.size)
        assertNotSame(listener, fake.listeners.first())

        val rawDelegateCommands = Player.Commands.EMPTY
        fake.listeners.first().onAvailableCommandsChanged(rawDelegateCommands)
        assertEquals(1, availableCommandsCallbackCount)
        assertNotNull(lastCommands)

        fake.listeners.first().onEvents(
            delegate,
            Player.Events(androidx.media3.common.FlagSet.Builder().build())
        )
        assertSame(sessionPlayer, observedEventsPlayer)

        sessionPlayer.removeListener(listener)
        assertTrue(fake.listeners.isEmpty())
    }

    @Test
    fun transportActions_delegateToPlaybackCallbacks() {
        val fake = FakeDelegateState()
        var playCount = 0
        var pauseCount = 0
        var nextCount = 0
        var previousCount = 0
        val seeks = mutableListOf<Double>()

        val sessionPlayer = FlowSessionPlayer(
            delegate = fake.createProxy(),
            onPlayAction = { playCount++ },
            onPauseAction = { pauseCount++ },
            onSeekToSecondsAction = { seeks += it },
            onNextAction = { nextCount++ },
            onPreviousAction = { previousCount++ }
        )

        sessionPlayer.play()
        sessionPlayer.setPlayWhenReady(true)
        sessionPlayer.pause()
        sessionPlayer.setPlayWhenReady(false)
        sessionPlayer.seekToNext()
        sessionPlayer.seekToNextMediaItem()
        sessionPlayer.seekToPrevious()
        sessionPlayer.seekToPreviousMediaItem()
        sessionPlayer.seekTo(5_500L)
        sessionPlayer.seekTo(0, 12_000L)
        sessionPlayer.seekToDefaultPosition()

        assertEquals(2, playCount)
        assertEquals(2, pauseCount)
        assertEquals(2, nextCount)
        assertEquals(2, previousCount)
        assertEquals(listOf(5.5, 12.0, 0.0), seeks)
    }

    @Test
    fun mediaMetadata_fallsBackToCurrentMediaItemMetadataWhenDelegateTagsAreBlank() {
        val fake = FakeDelegateState()
        val itemMeta = MediaMetadata.Builder()
            .setTitle("Track Title")
            .setArtist("Track Artist")
            .setAlbumTitle("Track Album")
            .build()
        fake.currentMediaItem = MediaItem.Builder()
            .setMediaId("track-1")
            .setMediaMetadata(itemMeta)
            .build()
        fake.mediaMetadata = MediaMetadata.Builder()
            .setTitle("")
            .setArtist("")
            .build()

        val sessionPlayer = FlowSessionPlayer(
            delegate = fake.createProxy(),
            onPlayAction = {},
            onPauseAction = {},
            onSeekToSecondsAction = {},
            onNextAction = {},
            onPreviousAction = {}
        )

        val resolved = sessionPlayer.mediaMetadata
        assertEquals("Track Title", resolved.title?.toString())
        assertEquals("Track Artist", resolved.artist?.toString())
        assertEquals("Track Album", resolved.albumTitle?.toString())
    }
}
