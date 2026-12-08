package io.github.stevenzektyramadhan.isle.player

import androidx.media3.common.FlagSet
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import io.github.stevenzektyramadhan.isle.model.PlayerCommand
import java.lang.reflect.Proxy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@androidx.annotation.OptIn(UnstableApi::class)
class SessionPlayerTest {
    @Test fun playerEventsAndPlaybackStateReachRegisteredListener() {
        lateinit var registered: Player.Listener
        val delegate = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            if (method.name == "addListener") registered = args[0] as Player.Listener
            null
        } as Player
        val player = SessionPlayer(delegate) { }
        var eventPlayer: Player? = null
        var state: Int? = null
        player.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) { eventPlayer = player }
            override fun onPlaybackStateChanged(playbackState: Int) { state = playbackState }
        })

        registered.onPlaybackStateChanged(Player.STATE_READY)
        registered.onEvents(delegate, Player.Events(FlagSet.Builder().build()))

        assertEquals(Player.STATE_READY, state)
        assertSame(player, eventPlayer)
    }

    @Test fun nextAndPreviousDoNotSeekOrRestartTheCurrentTrack() {
        val calls = mutableListOf<String>()
        val commands = mutableListOf<PlayerCommand>()
        val delegate = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            calls.add(method.name)
            null
        } as Player
        val player = SessionPlayer(delegate) { commands.add(it) }

        player.seekToPrevious()
        player.seekToPreviousMediaItem()
        player.seekToNext()
        player.seekToNextMediaItem()
        player.pause()
        player.play()
        player.playWhenReady = false

        assertEquals(emptyList<String>(), calls)
        assertEquals(listOf(PlayerCommand.Previous, PlayerCommand.Previous, PlayerCommand.Next, PlayerCommand.Next, PlayerCommand.Pause, PlayerCommand.Play, PlayerCommand.Pause), commands)
    }

    @Test fun stopIsRoutedThroughEngineRatherThanStoppingOnlyTheUnderlyingPlayer() {
        val calls = mutableListOf<String>()
        val commands = mutableListOf<PlayerCommand>()
        val delegate = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, _ ->
            calls.add(method.name)
            null
        } as Player
        val player = SessionPlayer(delegate) { commands.add(it) }

        player.stop()

        assertEquals(emptyList<String>(), calls)
        assertEquals(listOf(PlayerCommand.Stop), commands)
    }

    @Test fun beginTransitionMasksEndedAndErrorStatesUntilEndTransition() {
        lateinit var registered: Player.Listener
        var delegateState = Player.STATE_ENDED
        var delegatePlayWhenReady = false
        var delegatePlaying = false
        var delegateLoading = false
        var delegateError: PlaybackException? = PlaybackException("err", null, PlaybackException.ERROR_CODE_IO_UNSPECIFIED)
        val delegateMetadata = MediaMetadata.Builder().setTitle("Previous").build()

        val delegate = Proxy.newProxyInstance(Player::class.java.classLoader, arrayOf(Player::class.java)) { _, method, args ->
            when (method.name) {
                "addListener" -> { registered = args[0] as Player.Listener; null }
                "getPlaybackState" -> delegateState
                "getPlayWhenReady" -> delegatePlayWhenReady
                "isPlaying" -> delegatePlaying
                "isLoading" -> delegateLoading
                "getPlayerError" -> delegateError
                "getMediaMetadata" -> delegateMetadata
                else -> null
            }
        } as Player

        val player = SessionPlayer(delegate) { }
        val seenStates = mutableListOf<Int>()
        val seenPlayWhenReady = mutableListOf<Boolean>()
        var errorCallbacks = 0
        var lastTitle: CharSequence? = null

        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) { seenStates.add(playbackState) }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) { seenPlayWhenReady.add(playWhenReady) }
            override fun onPlayerError(error: PlaybackException) { errorCallbacks++ }
            override fun onMediaMetadataChanged(mediaMetadata: MediaMetadata) { lastTitle = mediaMetadata.title }
        })

        assertEquals(Player.STATE_ENDED, player.playbackState)
        assertFalse(player.playWhenReady)

        val nextMeta = MediaMetadata.Builder().setTitle("Next Song").build()
        player.beginTransition(nextMeta)

        assertTrue(player.isTransitioning)
        assertEquals(Player.STATE_BUFFERING, player.playbackState)
        assertTrue(player.playWhenReady)
        assertTrue(player.isLoading)
        assertFalse(player.isPlaying)
        assertNull(player.playerError)
        assertEquals("Next Song", player.mediaMetadata.title?.toString())
        assertEquals("Next Song", lastTitle?.toString())

        registered.onPlaybackStateChanged(Player.STATE_ENDED)
        registered.onPlayWhenReadyChanged(false, Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST)
        registered.onPlayerError(delegateError!!)
        assertTrue(seenStates.all { it == Player.STATE_BUFFERING })
        assertTrue(seenPlayWhenReady.all { it })
        assertEquals(0, errorCallbacks)

        delegateState = Player.STATE_READY
        delegatePlayWhenReady = true
        delegatePlaying = true
        delegateLoading = false
        delegateError = null

        player.endTransition()
        assertFalse(player.isTransitioning)
        assertEquals(Player.STATE_READY, player.playbackState)
        assertTrue(player.playWhenReady)
        assertTrue(player.isPlaying)
        assertEquals(Player.STATE_READY, seenStates.last())
        assertEquals("Previous", player.mediaMetadata.title?.toString())
        assertEquals("Previous", lastTitle?.toString())
    }
}
