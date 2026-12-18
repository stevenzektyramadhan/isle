package io.github.stevenzektyramadhan.isle.player

import android.content.Context
import android.content.ComponentName
import android.net.Uri
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.HttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.google.common.util.concurrent.ListenableFuture
import io.github.stevenzektyramadhan.isle.Timing
import io.github.stevenzektyramadhan.isle.data.ExtractorRepository
import io.github.stevenzektyramadhan.isle.data.ResolvedStream
import io.github.stevenzektyramadhan.isle.data.extractor.SharedHttpClient
import io.github.stevenzektyramadhan.isle.data.extractor.UnsafeSpotifyAddress
import io.github.stevenzektyramadhan.isle.data.settings.DataStoreSettings
import io.github.stevenzektyramadhan.isle.model.*
import java.io.InterruptedIOException
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

@androidx.annotation.OptIn(UnstableApi::class)
class PlayerEngine internal constructor(private val context: Context) {
    init { check(Looper.myLooper() == Looper.getMainLooper()) }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val extractor = ExtractorRepository(context, scope)
    private val player = ExoPlayer.Builder(context)
        .setLooper(Looper.getMainLooper())
        .setLoadControl(
            DefaultLoadControl.Builder()
                .setBufferDurationsMs(25_000, 60_000, 2_500, 5_000)
                .build()
        )
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .build()
    private val sessionBridge = SessionPlayer(player, ::dispatch)
    val sessionPlayer: Player = sessionBridge
    val isTransitioning: Boolean
        get() = sessionBridge.isTransitioning
    private var controller: ListenableFuture<MediaController>? = null
    private var connectionGeneration = 0L
    private var visible = false
    private var foregroundStartBlocked = false
    private var foregroundRetry: (() -> Unit)? = null
    private var mediaGeneration = 0L
    private var mediaSequence = 0L
    private var readyStarted: Long? = null
    private var progressJob: Job? = null
    private val recovery = PlaybackRecovery()
    private val streamClient = SharedHttpClient.newBuilder()
        .retryOnConnectionFailure(true)
        .fastFallback(true)
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .build()
    private val coordinator: PlaybackCoordinator = PlaybackCoordinator(extractor, scope, object : PlaybackOutput {
        override suspend fun connect() {
            Timing.android.measure(Timing.Stage.SERVICE_CONNECTION) {
                if (controller == null && !visible) throw java.util.concurrent.ExecutionException(IllegalStateException("Foreground required"))
                awaitSession()
            }
        }
        override fun prepareTransition(track: TrackItem?) {
            android.util.Log.i("IsleTrace", "output prepareTransition track=${track?.id}")
            finishReadyTiming(Timing.Outcome.CANCELLED)
            val metadata = track?.let {
                MediaMetadata.Builder().setTitle(it.title).setArtist(it.artist).build()
            }
            sessionBridge.beginTransition(metadata)
            if (player.playWhenReady) player.playWhenReady = false
        }
        override fun install(track: TrackItem, stream: ResolvedStream, generation: Long) = installStream(track, stream, generation, 0L)
        override fun install(track: TrackItem, stream: ResolvedStream, generation: Long, startPositionMillis: Long) =
            installStream(track, stream, generation, startPositionMillis)
        override fun play(ready: Boolean) { android.util.Log.i("IsleTrace", "output play=$ready"); player.playWhenReady = ready; sessionBridge.endTransition() }
        override fun stop() { android.util.Log.i("IsleTrace", "output stop"); foregroundStartBlocked = false; finishReadyTiming(Timing.Outcome.CANCELLED); sessionBridge.endTransition(notifyListeners = false); player.stop(); player.clearMediaItems() }
        override fun seekTo(seconds: Long) { player.seekTo(seconds.coerceAtMost(Long.MAX_VALUE / 1000) * 1000) }
        override fun seekToMillis(millis: Long) { player.seekTo(millis.coerceAtLeast(0L)) }
        override fun setVolume(volume: Float) { player.volume = volume }
    }, settings = DataStoreSettings(context))
    val state: StateFlow<PlayerState> = coordinator.state
    val position: StateFlow<PlaybackPosition> = coordinator.position
    fun noteStatus(message: String) {
        check(Looper.myLooper() == Looper.getMainLooper())
        coordinator.noteStatus(message)
    }

    init {
        player.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                coordinator.playingChanged(isPlaying)
                progressJob?.cancel()
                updateProgress()
                if (isPlaying) progressJob = scope.launch {
                    while (isActive) { delay(200); updateProgress() }
                }
            }
            override fun onEvents(player: Player, events: Player.Events) { updateProgress() }
            override fun onVolumeChanged(volume: Float) {
                if (volume != state.value.volume) dispatch(PlayerCommand.SetVolume(volume))
            }
            override fun onPlayWhenReadyChanged(playWhenReady: Boolean, reason: Int) {
                android.util.Log.i("IsleTrace", "intent=$playWhenReady reason=$reason")
                if (reason != Player.PLAY_WHEN_READY_CHANGE_REASON_USER_REQUEST) coordinator.playIntentChanged(playWhenReady)
            }
            override fun onPlaybackStateChanged(playbackState: Int) {
                android.util.Log.i("IsleTrace", "state=$playbackState")
                if (playbackState == Player.STATE_READY) {
                    finishReadyTiming(Timing.Outcome.SUCCESS)
                    recovery.ready(player.currentMediaItem?.mediaId)
                    coordinator.ready(mediaGeneration)
                }
                if (playbackState == Player.STATE_ENDED) {
                    val mediaId = player.currentMediaItem?.mediaId
                    val pos = player.currentPosition.coerceAtLeast(0L)
                    val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
                    val plan = recovery.recoverPrematureEnd(mediaGeneration, mediaId, pos, dur)
                    if (plan != null) {
                        android.util.Log.w("IsleTrace", "premature_end pos_ms=$pos dur_ms=$dur -> refreshing")
                        coordinator.recoverPlayback(mediaGeneration, mediaId, plan)
                    } else {
                        coordinator.ended(mediaGeneration)
                    }
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (player.playerError !== error) return
                finishReadyTiming(Timing.Outcome.ERROR)
                val status = generateSequence(error.cause) { it.cause }
                    .filterIsInstance<HttpDataSource.InvalidResponseCodeException>().firstOrNull()?.responseCode
                val detail = safePlayerErrorDetail(error, status)
                val mediaId = player.currentMediaItem?.mediaId
                val pos = player.currentPosition.coerceAtLeast(0L)
                val dur = player.duration.takeIf { it != C.TIME_UNSET && it > 0 }
                val recoverableIo = isRecoverableMidStreamIoError(error)
                coordinator.playerErrorPlan(mediaGeneration, mediaId, detail) {
                    recovery.recoverError(mediaGeneration, mediaId, status, recoverableIo, pos, dur)
                }
            }
        })
        scope.launch { coordinator.availability(extractor.isAvailable()) }
    }

    private fun updateProgress() {
        coordinator.progressMillis(player.currentPosition, player.duration.takeIf { it != C.TIME_UNSET && it > 0 })
    }

    suspend fun searchTracks(query: String, limit: Int = 10): List<TrackItem> = extractor.searchTracks(query, limit)

    fun dispatch(command: PlayerCommand) {
        android.util.Log.i("IsleTrace", "command=${command::class.simpleName}")
        check(Looper.myLooper() == Looper.getMainLooper())
        val needsWarmup = command is PlayerCommand.SubmitInput ||
            command is PlayerCommand.PlayFavorites ||
            command is PlayerCommand.PlayTrack ||
            command is PlayerCommand.PlayNext ||
            command is PlayerCommand.EnqueueTrack ||
            command is PlayerCommand.PlayQueueItem ||
            command is PlayerCommand.Play ||
            command is PlayerCommand.TogglePlayPause ||
            command is PlayerCommand.Next ||
            command is PlayerCommand.Previous
        if (needsWarmup && visible && controller == null) {
            scope.launch {
                try { awaitSession() } catch (_: java.util.concurrent.ExecutionException) {}
            }
        }
        coordinator.dispatch(command)
        if (command == PlayerCommand.Stop) disconnect()
    }

    private fun installStream(track: TrackItem, resolved: ResolvedStream, current: Long, startPositionMillis: Long = 0L) {
        foregroundStartBlocked = false
        finishReadyTiming(Timing.Outcome.CANCELLED)
        val factory = OkHttpHttpDataSource.Factory(streamClient)
        resolved.stream.userAgent?.let { factory.setUserAgent(it) }
        val mediaId = (++mediaSequence).toString()
        val metadataBuilder = MediaMetadata.Builder()
            .setTitle(track.title)
            .setArtist(track.artist)
        if (state.value.showArtwork) {
            track.effectiveArtworkUrl()
                ?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?.let { metadataBuilder.setArtworkUri(Uri.parse(it)) }
        }
        val item = MediaItem.Builder().setMediaId(mediaId).setUri(resolved.stream.url)
            .setMediaMetadata(metadataBuilder.build()).build()
        mediaGeneration = current
        recovery.start(track, current, mediaId, resolved.finalStrategy)
        val mediaSource = ProgressiveMediaSource.Factory(ChunkedHttpDataSource.Factory(factory)).createMediaSource(item)
        readyStarted = Timing.android.start()
        if (startPositionMillis > 0L) {
            player.setMediaSource(mediaSource, startPositionMillis)
        } else {
            player.setMediaSource(mediaSource)
        }
        player.prepare()
    }

    private fun finishReadyTiming(outcome: Timing.Outcome) {
        readyStarted?.let { Timing.android.record(Timing.Stage.PLAYER_READY, outcome, it) }
        readyStarted = null
    }

    private suspend fun awaitSession() = suspendCancellableCoroutine<Unit> { continuation ->
        val attempt = connectionGeneration
        val connection = controller ?: MediaController.Builder(context, SessionToken(context, ComponentName(context, PlaybackService::class.java)))
            .setListener(object : MediaController.Listener {
                override fun onDisconnected(disconnected: MediaController) {
                    if (attempt == connectionGeneration) {
                        disconnect()
                        player.pause()
                        coordinator.unavailable("Playback service disconnected", "service:disconnected")
                    }
                }
            }).buildAsync().also { controller = it }
        connection.addListener({
            if (continuation.isActive) {
                try {
                    if (connection.get().isConnected) continuation.resume(Unit)
                    else {
                        if (attempt == connectionGeneration) disconnect()
                        continuation.resumeWithException(java.util.concurrent.ExecutionException(IllegalStateException("Disconnected")))
                    }
                } catch (error: java.util.concurrent.ExecutionException) {
                    if (attempt == connectionGeneration) disconnect()
                    continuation.resumeWithException(error)
                } catch (error: java.util.concurrent.CancellationException) {
                    if (attempt == connectionGeneration) disconnect()
                    continuation.resumeWithException(java.util.concurrent.ExecutionException(error))
                }
            }
        }, androidx.core.content.ContextCompat.getMainExecutor(context))
    }

    fun setVisible(isVisible: Boolean) {
        check(Looper.myLooper() == Looper.getMainLooper())
        visible = isVisible
        if (isVisible) {
            retryForegroundIfBlocked()
        } else {
            coordinator.flushSession()
            if (foregroundStartBlocked && (player.playWhenReady || state.value.isPlaying)) {
                foregroundStartBlocked = false
                disconnect()
                coordinator.unavailable("Background playback unavailable; open Isle and try again", "service:fgs_blocked")
            }
        }
    }

    fun onForegroundResumed() {
        check(Looper.myLooper() == Looper.getMainLooper())
        visible = true
        retryForegroundIfBlocked()
    }

    fun setForegroundRetry(action: (() -> Unit)?) {
        check(Looper.myLooper() == Looper.getMainLooper())
        foregroundRetry = action
    }

    private fun retryForegroundIfBlocked() {
        if (!foregroundStartBlocked) return
        foregroundStartBlocked = false
        if (player.playWhenReady || isTransitioning) foregroundRetry?.invoke()
    }

    private fun disconnect() {
        connectionGeneration++
        val old = controller
        controller = null
        if (old != null) MediaController.releaseFuture(old)
    }

    fun foregroundStartFailed() {
        check(Looper.myLooper() == Looper.getMainLooper())
        if (visible) {
            // Keep in-foreground playback running when the app is visible; retry promotion on resume.
            android.util.Log.w("IsleTrace", "Foreground service start blocked while app is visible")
            foregroundStartBlocked = true
            return
        }
        foregroundStartBlocked = false
        disconnect()
        coordinator.unavailable("Background playback unavailable; open Isle and try again", "service:fgs_blocked")
    }

    private fun safePlayerErrorDetail(error: PlaybackException, status: Int?): String {
        if (status != null) return "exo:http_$status"
        val causes = generateSequence(error.cause) { it.cause }.toList()
        return when {
            causes.any { it is UnsafeSpotifyAddress } -> "exo:dns_private"
            causes.any { it is UnknownHostException } -> "exo:dns_unknown"
            causes.any { it is SocketTimeoutException || it is InterruptedIOException } -> "exo:timeout"
            causes.any { it is ConnectException } -> "exo:connect"
            causes.any { it is SSLException } -> "exo:ssl"
            else -> {
                val leaf = causes.lastOrNull()?.let { it::class.simpleName }
                if (leaf != null) "exo:${error.errorCodeName}:$leaf" else "exo:${error.errorCodeName}"
            }
        }
    }

    private fun isRecoverableMidStreamIoError(error: PlaybackException): Boolean {
        if (generateSequence(error.cause) { it.cause }.any { it is UnsafeSpotifyAddress }) return false
        return error.errorCode in RECOVERABLE_IO_ERROR_CODES
    }

    fun release() { check(Looper.myLooper() == Looper.getMainLooper()); finishReadyTiming(Timing.Outcome.CANCELLED); coordinator.release(); scope.cancel(); disconnect(); player.release() }

    companion object {
        private val RECOVERABLE_IO_ERROR_CODES = setOf(
            PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
            PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
            PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
        )
    }
}
