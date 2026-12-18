package io.github.stevenzektyramadhan.isle.player

import io.github.stevenzektyramadhan.isle.data.ExtractorRepository
import io.github.stevenzektyramadhan.isle.Timing
import io.github.stevenzektyramadhan.isle.data.ResolvedStream
import io.github.stevenzektyramadhan.isle.data.StreamStrategy
import io.github.stevenzektyramadhan.isle.data.settings.SettingsStore
import io.github.stevenzektyramadhan.isle.data.settings.PlayerSettings
import io.github.stevenzektyramadhan.isle.domain.ExtractorError
import io.github.stevenzektyramadhan.isle.domain.QueueManager
import io.github.stevenzektyramadhan.isle.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.Collections

internal interface PlaybackOutput {
    suspend fun connect()
    fun prepareTransition(track: TrackItem? = null) { stop() }
    fun install(track: TrackItem, stream: ResolvedStream, generation: Long)
    fun install(track: TrackItem, stream: ResolvedStream, generation: Long, startPositionMillis: Long) {
        install(track, stream, generation)
        if (startPositionMillis > 0L) seekToMillis(startPositionMillis)
    }
    fun play(ready: Boolean)
    fun stop()
    fun seekTo(seconds: Long) = Unit
    fun seekToMillis(millis: Long) = seekTo(millis / 1000L)
    fun setVolume(volume: Float) = Unit
}

/** Main-thread confined orchestration shared by app commands and media-session commands. */
internal class PlaybackCoordinator(
    private val extractor: ExtractorRepository,
    private val scope: CoroutineScope,
    private val output: PlaybackOutput,
    settings: SettingsStore? = null,
    private val timing: Timing = Timing.android,
    private val nowMillis: () -> Long = { System.nanoTime() / 1_000_000 },
) {
    private val queue = QueueManager()
    private val preparation = NextTrackPreparation<ResolvedStream>(nowMillis = nowMillis)
    private var job: Job? = null
    private var prefetch: Job? = null
    private var preparedRadio: Pair<TrackItem, List<TrackItem>>? = null
    private var playWhenReady = false
    private var intentVersion = 0L
    private var origin: QueueManager.Origin = QueueManager.Origin.Manual
    var generation = 0L
        private set
    private var installedGeneration = -1L
    private var installedStrategy: StreamStrategy? = null
    private var retainedInstalledGeneration: Long? = null
    private var consumedErrorMediaId: String? = null
    private data class Activation(val track: TrackItem, val origin: QueueManager.Origin)
    private var pendingActivation: Activation? = null
    private var pendingInputGeneration: Long? = null
    private var pendingEndGeneration: Long? = null
    private var restoredPosition: Long? = null
    private var pendingResumeMillis: Long? = null
    private var timerJob: Job? = null
    private var historyGeneration = -1L
    private var lastProgressSaveMillis = 0L
    private val mutableState = MutableStateFlow(PlayerState())
    val state = mutableState.asStateFlow()
    private val mutablePosition = MutableStateFlow(PlaybackPosition())
    val position: StateFlow<PlaybackPosition> = mutablePosition.asStateFlow()
    private val preferences = settings?.let { store ->
        PlayerPreferences(store, scope, object : PlayerPreferences.Target {
            override fun restoreVolume(volume: Float) = applyVolume(volume)
            override fun restoreAutoplay(enabled: Boolean) = applyAutoplay(enabled)
            override fun restoreAudioQuality(quality: AudioQuality) = applyAudioQuality(quality)
            override fun restoreShowArtwork(enabled: Boolean) { mutableState.update { it.copy(showArtwork = enabled) } }
            override fun restoreRepeatMode(mode: RepeatMode) { mutableState.update { it.copy(repeatMode = mode) } }
            override fun preferencesFailed(message: String) { mutableState.update { it.copy(preferencesError = message) } }
            override fun restoreLibrary(settings: PlayerSettings, session: Boolean, favorites: Boolean, history: Boolean) {
                if (session) settings.session?.let { saved ->
                    queue.restore(saved.current, saved.queue)
                    restoredPosition = saved.positionSecs
                    mutablePosition.value = PlaybackPosition(saved.positionSecs * 1000L, saved.current?.durationSecs)
                    publish(false, persist = false)
                }
                mutableState.update { it.copy(favorites = if (favorites) settings.favorites else it.favorites, listeningHistory = if (history) settings.listeningHistory else it.listeningHistory) }
            }
        })
    }

    fun dispatch(command: PlayerCommand) {
        if (preferences?.afterRestore { dispatch(command) } == true) return
        when (command) {
            is PlayerCommand.SubmitInput -> submit(command.input)
            is PlayerCommand.PlayTrack -> playTracks(listOf(command.track))
            is PlayerCommand.PlayNext -> {
                if (queue.current == null && !state.value.isLoading) {
                    playTracks(listOf(command.track))
                } else {
                    queue.playNext(command.track)
                    invalidatePreparation()
                    publish(state.value.isLoading)
                    prepareNext()
                }
            }
            is PlayerCommand.EnqueueTrack -> {
                if (queue.current == null && !state.value.isLoading) {
                    playTracks(listOf(command.track))
                } else {
                    val wasEmpty = queue.queue.isEmpty()
                    queue.enqueue(command.track)
                    if (wasEmpty) invalidatePreparation()
                    publish(state.value.isLoading)
                    prepareNext()
                }
            }
            is PlayerCommand.PlayQueueItem -> {
                val track = queue.playAt(command.index) ?: return
                val current = invalidate()
                playWhenReady = true
                launchActivation(track, QueueManager.Origin.Manual, current)
            }
            PlayerCommand.ShuffleQueue -> {
                if (queue.shuffleQueue()) {
                    invalidatePreparation()
                    publish(state.value.isLoading)
                    prepareNext()
                }
            }
            PlayerCommand.CycleRepeatMode -> {
                val next = state.value.repeatMode.next()
                mutableState.update { it.copy(repeatMode = next) }
                preferences?.repeatMode(next)
            }
            is PlayerCommand.SetAudioQuality -> {
                if (state.value.audioQuality != command.quality) {
                    applyAudioQuality(command.quality)
                    preferences?.audioQuality(command.quality)
                }
            }
            is PlayerCommand.SetShowArtwork -> {
                if (state.value.showArtwork != command.enabled) {
                    mutableState.update { it.copy(showArtwork = command.enabled) }
                    preferences?.showArtwork(command.enabled)
                }
            }
            PlayerCommand.Next -> advance(QueueManager.Origin.Manual)
            PlayerCommand.Previous -> {
                queue.resetErrors()
                if (queue.history.isNotEmpty()) {
                    val current = invalidate()
                    val track = queue.previous() ?: return
                    playWhenReady = true
                    launchActivation(track, QueueManager.Origin.Manual, current)
                }
            }
            PlayerCommand.Stop -> { cancelSleepTimer(); invalidate(); queue.stop(); halt(null) }
            PlayerCommand.TogglePlayPause -> setPlaying(!playWhenReady)
            PlayerCommand.Play -> setPlaying(true)
            PlayerCommand.Pause -> setPlaying(false)
            PlayerCommand.ClearQueue -> {
                queue.clearQueue(); invalidatePreparation()
                if (queue.current == null && state.value.isLoading) { invalidate(); halt(null) }
                else publish(state.value.isLoading)
            }
            PlayerCommand.ToggleAutoplay -> {
                applyAutoplay(!state.value.autoplayEnabled)
                preferences?.autoplay(state.value.autoplayEnabled)
            }
            is PlayerCommand.SetVolume -> if (command.volume.isFinite()) {
                applyVolume(command.volume.coerceIn(0f, 1f))
                if (command.persist) preferences?.volume(state.value.volume)
            }
            is PlayerCommand.SeekTo -> {
                val duration = mutablePosition.value.durationSecs ?: state.value.currentTrack?.durationSecs
                if (acceptsInstalled(installedGeneration) && duration != null && duration > 0) {
                    val seconds = command.seconds.coerceIn(0, duration)
                    output.seekTo(seconds)
                    mutablePosition.value = mutablePosition.value.copy(elapsedMillis = seconds * 1000L)
                    saveSession()
                }
            }
            is PlayerCommand.RemoveQueueItem -> if (queue.remove(command.index)) { invalidatePreparation(); publish(state.value.isLoading); prepareNext() }
            is PlayerCommand.MoveQueueItem -> if (queue.move(command.fromIndex, command.toIndex)) { invalidatePreparation(); publish(state.value.isLoading); prepareNext() }
            is PlayerCommand.ToggleFavorite -> {
                val favorites = state.value.favorites.toMutableList()
                val index = favorites.indexOfFirst { it.originalUrl == command.track.originalUrl }
                if (index >= 0) favorites.removeAt(index) else favorites.add(command.track)
                mutableState.update { it.copy(favorites = favorites.toList()) }; preferences?.favorites(favorites.toList())
            }
            PlayerCommand.ClearListeningHistory -> { mutableState.update { it.copy(listeningHistory = emptyList()) }; preferences?.history(emptyList()) }
            is PlayerCommand.SetSleepTimer -> setSleepTimer(command.preset)
            PlayerCommand.CancelSleepTimer -> cancelSleepTimer()
            is PlayerCommand.PlayFavorites -> playTracks(state.value.favorites.drop(command.startIndex.coerceAtLeast(0)))
        }
    }

    private fun applyVolume(volume: Float) {
        mutableState.update { it.copy(volume = volume) }
        output.setVolume(volume)
    }

    private fun applyAutoplay(enabled: Boolean) {
        mutableState.update { it.copy(autoplayEnabled = enabled) }
        if (!enabled) invalidatePreparation() else prepareNext()
        if (!enabled && queue.current == null && state.value.isLoading) { invalidate(); halt("Autoplay disabled") }
    }

    private fun applyAudioQuality(quality: AudioQuality) {
        mutableState.update { it.copy(audioQuality = quality) }
        invalidatePreparation()
        prepareNext()
    }

    fun progress(positionSecs: Long, durationSecs: Long?) {
        val posMillis = positionSecs.coerceIn(0L, Long.MAX_VALUE / 1000L) * 1000L
        val durMillis = durationSecs?.takeIf { it > 0 }?.coerceIn(1L, Long.MAX_VALUE / 1000L)?.times(1000L)
        progressMillis(posMillis, durMillis)
    }

    fun progressMillis(positionMillis: Long, durationMillis: Long?) {
        if (!acceptsInstalled(installedGeneration)) return
        if (restoredPosition != null || pendingResumeMillis != null) return
        val durationSecs = durationMillis?.takeIf { it > 0 }?.div(1000L)
            ?: state.value.currentTrack?.durationSecs?.takeIf { it > 0 }
        val maxMillis = durationMillis?.takeIf { it > 0 }
            ?: durationSecs?.times(1000L)
            ?: Long.MAX_VALUE
        val clampedMillis = positionMillis.coerceIn(0L, maxMillis)
        val positionSecs = clampedMillis / 1000L
        val changed = mutablePosition.value.elapsedSecs != positionSecs
        mutablePosition.value = PlaybackPosition(clampedMillis, durationSecs)
        val now = nowMillis()
        if (changed && now - lastProgressSaveMillis >= 10_000L) saveSession(now)
    }

    private fun playTracks(tracks: List<TrackItem>) {
        if (tracks.isEmpty()) return
        val current = invalidate()
        queue.resetErrors()
        playWhenReady = true
        val track = queue.acceptInput(tracks) ?: return
        launchActivation(track, QueueManager.Origin.Manual, current)
    }

    private fun submit(input: String) {
        val interrupted = pendingActivation
        val retained = installedGeneration.takeIf { acceptsInstalled(it) }
        val pendingEnd = pendingEndGeneration
        val current = invalidate(keepRestoredPosition = true)
        pendingActivation = interrupted
        retainedInstalledGeneration = retained
        pendingInputGeneration = current
        pendingEndGeneration = pendingEnd
        queue.resetErrors()
        val previousIntent = playWhenReady
        val submittedIntentVersion = intentVersion
        playWhenReady = true
        publish(true, "Searching…")
        job = scope.launch {
            try {
                val tracks = extractor.resolveInputs(input)
                if (current != generation) return@launch
                pendingInputGeneration = null
                pendingEndGeneration = null
                val track = queue.acceptInput(tracks) ?: return@launch
                restoredPosition = null
                publish(true)
                activate(track, QueueManager.Origin.Manual, current)
            } catch (error: ExtractorError) {
                if (current == generation) {
                    pendingInputGeneration = null
                    if (intentVersion == submittedIntentVersion) playWhenReady = previousIntent
                    if (interrupted != null && queue.current == interrupted.track) {
                        launchActivation(interrupted.track, interrupted.origin, current)
                        return@launch
                    }
                    if (intentVersion != submittedIntentVersion && acceptsInstalled(installedGeneration) && pendingEndGeneration == null) output.play(playWhenReady)
                    val detail = when (error) {
                        ExtractorError.Failed -> "lookup:Failed"
                        ExtractorError.PrivateNetwork -> "input:${io.github.stevenzektyramadhan.isle.domain.InputClassifier.lastPrivateDetail ?: "private"}"
                        else -> null
                    }
                    publish(false, error.message, detail); prepareNext()
                    pendingEndGeneration?.let { endedGeneration ->
                        pendingEndGeneration = null
                        ended(endedGeneration)
                    }
                }
            }
        }
    }

    private fun advance(nextOrigin: QueueManager.Origin) {
        val radio = preparedRadio
        val prepared = queue.queue.firstOrNull()?.let { track ->
            preparation.take(track).also {
                timing.prefetch(if (it == null) Timing.PrefetchOutcome.MISS else Timing.PrefetchOutcome.HIT)
            }
        }
        val current = invalidate()
        if (nextOrigin == QueueManager.Origin.Manual) playWhenReady = true
        val action = queue.advance(nextOrigin, state.value.autoplayEnabled, state.value.repeatMode)
        if (playWhenReady && (action is QueueManager.Advance.Play || action is QueueManager.Advance.Fetch)) {
            output.prepareTransition((action as? QueueManager.Advance.Play)?.track)
        }
        publish(true)
        job = scope.launch { handleAdvance(action, nextOrigin, current, prepared, radio) }
    }

    private suspend fun handleAdvance(action: QueueManager.Advance, nextOrigin: QueueManager.Origin, current: Long, prepared: ResolvedStream? = null, radio: Pair<TrackItem, List<TrackItem>>? = null) {
        if (current != generation) return
        when (action) {
            is QueueManager.Advance.Play -> activate(action.track, action.origin, current, prepared)
            is QueueManager.Advance.Fetch -> {
                val result = try {
                    QueueManager.Related.Tracks(
                        if (radio?.first == action.anchor) radio.second
                        else timing.measure(Timing.Stage.RADIO_LOOKUP) {
                            extractor.fetchRelated(action.anchor, queue.attemptedIds, queue.attemptedTitles)
                        },
                    )
                }
                catch (_: ExtractorError.NoResults) { QueueManager.Related.NoResults }
                catch (_: ExtractorError) { QueueManager.Related.Failure }
                if (current != generation) return
                handleAdvance(queue.completeAutoplay(result, nextOrigin), nextOrigin, current)
            }
            QueueManager.Advance.Stopped -> {
                if (queue.current == null) queue.previous()
                halt(if (state.value.autoplayEnabled && (queue.autoplayExhausted || queue.autoplayFetched)) "Autoplay exhausted" else null)
            }
            QueueManager.Advance.LookupFailed -> {
                if (queue.current == null) queue.previous()
                halt("Autoplay lookup failed")
            }
            QueueManager.Advance.RepeatedErrors -> halt("Playback stopped: repeated errors")
        }
    }

    private fun launchActivation(track: TrackItem, nextOrigin: QueueManager.Origin, current: Long) {
        publish(true)
        job = scope.launch { activate(track, nextOrigin, current) }
    }

    private suspend fun activate(track: TrackItem, nextOrigin: QueueManager.Origin, current: Long, prepared: ResolvedStream? = null) {
        installedGeneration = -1L
        retainedInstalledGeneration = null
        if (playWhenReady) output.prepareTransition(track) else output.stop()
        val secs = restoredPosition ?: 0L
        mutablePosition.value = PlaybackPosition(secs * 1000L, track.durationSecs?.takeIf { seconds -> seconds > 0 })
        pendingActivation = Activation(track, nextOrigin)
        origin = nextOrigin
        publish(true)
        // Option 1: kick off stream resolution immediately so it runs in parallel with connect().
        // If prepared is already available (prefetch hit), skip the extra async entirely.
        try {
            val stream = if (prepared != null) {
                output.connect()
                prepared
            } else {
                coroutineScope {
                    val streamDeferred = async { extractor.resolveStream(track, quality = state.value.audioQuality) }
                    output.connect()
                    if (current != generation) {
                        streamDeferred.cancel()
                        throw CancellationException()
                    }
                    streamDeferred.await()
                }
            }
            if (current != generation) return
            installedGeneration = current
            installedStrategy = stream.strategy
            output.install(track, stream, current)
            output.play(playWhenReady)
            pendingActivation = null
            publish(false)
            prepareNext()
        } catch (error: ExtractorError) {
            if (current == generation) activationFailed(current, error)
        } catch (error: java.util.concurrent.ExecutionException) {
            if (current == generation) halt("Playback service unavailable", safeServiceDetail(error))
        }
    }

    fun ready(current: Long) {
        if (acceptsInstalled(current)) {
            pendingResumeMillis = null
            queue.activationSucceeded()
            restoredPosition?.let { position -> output.seekTo(position.coerceIn(0, mutablePosition.value.durationSecs ?: Long.MAX_VALUE)); restoredPosition = null }
        }
    }

    fun ended(current: Long) {
        if (!acceptsInstalled(current)) return
        if (state.value.sleepTimer == SleepTimerPreset.END_OF_TRACK) {
            if (pendingInputGeneration != null) {
                invalidate(); halt(null); restoredPosition = 0
            } else setPlaying(false)
            pendingEndGeneration = null; cancelSleepTimer(); output.seekTo(0); mutablePosition.value = mutablePosition.value.copy(elapsedMillis = 0L); saveSession(); return
        }
        if (pendingInputGeneration == null && !state.value.isLoading && state.value.repeatMode == RepeatMode.ONE) {
            output.seekTo(0)
            mutablePosition.value = mutablePosition.value.copy(elapsedMillis = 0L)
            playWhenReady = true
            output.play(true)
            saveSession()
            return
        }
        if (pendingInputGeneration != null) pendingEndGeneration = current
        else if (!state.value.isLoading) {
            installedGeneration = -1L
            advance(QueueManager.Origin.Automatic())
        }
    }

    fun activationFailed(current: Long, error: ExtractorError? = null, detail: String? = null) {
        if (!(current == generation && pendingActivation != null) && !acceptsInstalled(current)) return
        pendingActivation = null
        queue.activationFailed()
        when (val activeOrigin = origin) {
            QueueManager.Origin.Manual -> {
                val message = when (error) {
                    ExtractorError.MissingBinary -> error.message ?: "yt-dlp is unavailable"
                    ExtractorError.Timeout -> error.message ?: "Request timed out"
                    ExtractorError.PrivateNetwork -> error.message ?: "Private network addresses are not allowed"
                    ExtractorError.ContentUnavailable -> error.message ?: "This video is unavailable on YouTube"
                    ExtractorError.BotBlocked -> error.message ?: "YouTube temporarily blocked this network"
                    else -> "Playback failed"
                }
                halt(message, detail ?: extractor.lastStreamDiagnostic)
            }
            is QueueManager.Origin.Automatic -> advance(activeOrigin)
        }
    }

    fun playerError(current: Long, mediaId: String?, detail: String? = null, recoveryTrack: () -> TrackItem?) =
        playerErrorPlan(current, mediaId, detail) {
            recoveryTrack()?.let { RecoveryPlan(it, RecoveryMode.STARTUP_ALTERNATE, 0L) }
        }

    fun playerErrorPlan(current: Long, mediaId: String?, detail: String? = null, recoveryPlan: () -> RecoveryPlan?) {
        if (!acceptsInstalled(current) || pendingInputGeneration != null || mediaId == null || mediaId == consumedErrorMediaId) return
        consumedErrorMediaId = mediaId
        val plan = recoveryPlan()
        if (plan == null) activationFailed(current, detail = detail)
        else retry(plan.track, current, plan.mode, plan.resumePositionMillis)
    }

    fun recoverPlayback(current: Long, mediaId: String?, plan: RecoveryPlan) {
        if (!acceptsInstalled(current) || pendingInputGeneration != null || mediaId == null || mediaId == consumedErrorMediaId) return
        consumedErrorMediaId = mediaId
        retry(plan.track, current, plan.mode, plan.resumePositionMillis)
    }

    fun retry(
        track: TrackItem,
        current: Long,
        mode: RecoveryMode = RecoveryMode.STARTUP_ALTERNATE,
        resumePositionMillis: Long = 0L,
    ) {
        if (!acceptsInstalled(current) || pendingInputGeneration != null) return
        val retryGeneration = generation
        val fromNewPipe = installedStrategy == StreamStrategy.NEWPIPE
        job?.cancel()
        pendingActivation = Activation(track, origin)
        pendingResumeMillis = if (mode == RecoveryMode.MID_STREAM_REFRESH) resumePositionMillis.takeIf { it > 0L } else null
        if (playWhenReady) output.prepareTransition(track)
        publish(true, "Retrying playback…")
        job = scope.launch {
            try {
                val stream = if (mode == RecoveryMode.MID_STREAM_REFRESH) {
                    extractor.resolveStream(track, finalOnly = false, skipNewPipe = false, quality = state.value.audioQuality)
                } else {
                    extractor.resolveStream(track, finalOnly = !fromNewPipe, skipNewPipe = fromNewPipe, quality = state.value.audioQuality)
                }
                if (retryGeneration != generation) return@launch
                installedGeneration = retryGeneration
                installedStrategy = stream.strategy
                output.install(track, stream, retryGeneration, resumePositionMillis)
                output.play(playWhenReady)
                pendingActivation = null
                publish(false)
            } catch (error: ExtractorError) {
                if (retryGeneration == generation) {
                    pendingResumeMillis = null
                    activationFailed(retryGeneration, error)
                }
            }
        }
    }

    fun playingChanged(playing: Boolean) {
        if (preferences?.afterRestore { playingChanged(playing) } == true) return
        mutableState.update { it.copy(isPlaying = playing) }
        if (playing && acceptsInstalled(installedGeneration) && historyGeneration != installedGeneration) {
            historyGeneration = installedGeneration
            queue.current?.let { track ->
                val history = (listOf(track) + state.value.listeningHistory.filterNot { it.originalUrl == track.originalUrl }).take(200)
                mutableState.update { it.copy(listeningHistory = history) }; preferences?.history(history)
            }
        }
        prepareNext()
    }
    fun playIntentChanged(ready: Boolean) { intentVersion++; playWhenReady = ready }
    fun availability(available: Boolean) { mutableState.update { it.copy(ytdlpAvailable = available, statusMessage = if (available) it.statusMessage else "yt-dlp is unavailable") } }
    fun noteStatus(message: String) { mutableState.update { if (!it.isLoading && it.statusMessage == null) it.copy(statusMessage = message) else it } }
    fun unavailable(message: String, detail: String? = null) { invalidate(); halt(message, detail) }

    private fun setPlaying(ready: Boolean) {
        intentVersion++
        playWhenReady = ready
        if (ready && !state.value.isLoading && installedGeneration < 0 && queue.current != null) {
            val track = queue.current ?: return
            val current = invalidate(keepRestoredPosition = true)
            launchActivation(track, QueueManager.Origin.Manual, current)
            return
        }
        if (!ready) {
            output.play(false)
            saveSession()
        } else if (!state.value.isLoading) {
            val current = generation
            job = scope.launch {
                try { output.connect(); if (current == generation && playWhenReady) output.play(true) }
                catch (error: java.util.concurrent.ExecutionException) {
                    if (current == generation) unavailable("Playback service unavailable", safeServiceDetail(error))
                }
            }
        }
    }

    private fun prepareNext() {
        if (!state.value.isPlaying || state.value.isLoading) return
        val head = queue.queue.firstOrNull()
        if (head == null && state.value.repeatMode != RepeatMode.OFF) return
        val radioAnchor = if (head == null && state.value.autoplayEnabled) queue.nextAutoplayAnchor() else null
        if (radioAnchor != null) {
            if (prefetch?.isActive == true || preparedRadio?.first == radioAnchor) return
            val excludeIds = queue.attemptedIds
            val excludeTitles = queue.attemptedTitles
            prefetch = scope.launch {
                try {
                    val tracks = timing.measure(Timing.Stage.RADIO_LOOKUP) {
                        extractor.fetchRelated(radioAnchor, excludeIds, excludeTitles)
                    }
                    ensureActive()
                    preparedRadio = radioAnchor to tracks
                } catch (_: ExtractorError) { timing.prefetch(Timing.PrefetchOutcome.FAILURE) }
            }
            return
        }
        val attempt = preparation.prepare(head, true) ?: return
        prefetch?.cancel()
        prefetch = scope.launch {
            try { preparation.complete(attempt, extractor.resolveStream(attempt.track, quality = state.value.audioQuality)) }
            catch (_: ExtractorError) { preparation.fail(attempt); timing.prefetch(Timing.PrefetchOutcome.FAILURE) }
        }
    }

    private fun invalidatePreparation() { prefetch?.cancel(); prefetch = null; preparedRadio = null; preparation.invalidate() }
    private fun acceptsInstalled(current: Long) = current >= 0 && current == installedGeneration && (current == generation || current == retainedInstalledGeneration)
    private fun invalidate(keepRestoredPosition: Boolean = false): Long { if (!keepRestoredPosition) restoredPosition = null; pendingResumeMillis = null; generation++; retainedInstalledGeneration = null; pendingActivation = null; pendingInputGeneration = null; pendingEndGeneration = null; job?.cancel(); invalidatePreparation(); return generation }
    private fun setSleepTimer(preset: SleepTimerPreset) {
        cancelSleepTimer()
        val deadline = preset.minutes?.let { nowMillis() + it * 60_000 }
        mutableState.update { it.copy(sleepTimer = preset, sleepTimerDeadlineMillis = deadline) }
        if (deadline != null) timerJob = scope.launch {
            delay((deadline - nowMillis()).coerceAtLeast(0)); pendingEndGeneration = null; cancelSleepTimer(); setPlaying(false)
        }
    }
    private fun cancelSleepTimer() { timerJob?.cancel(); timerJob = null; mutableState.update { it.copy(sleepTimer = null, sleepTimerDeadlineMillis = null) } }
    fun flushSession() = saveSession()
    private fun saveSession(now: Long = nowMillis()) {
        preferences?.let {
            if (it.isRestored()) {
                lastProgressSaveMillis = now
                it.session(SavedSession(queue.current, queue.queue, mutablePosition.value.elapsedSecs))
            }
        }
    }
    private fun safeServiceDetail(error: Throwable): String {
        val causeName = error.cause?.let { it::class.simpleName } ?: error::class.simpleName ?: "err"
        return "service:$causeName"
    }

    private fun halt(message: String?, detail: String? = null) { installedGeneration = -1L; installedStrategy = null; retainedInstalledGeneration = null; pendingActivation = null; pendingResumeMillis = null; playWhenReady = false; output.stop(); mutableState.update { it.copy(isPlaying = false) }; mutablePosition.value = PlaybackPosition(); publish(false, message, detail) }
    private fun publish(loading: Boolean, message: String? = null, detail: String? = null, persist: Boolean = true) {
        mutableState.update { it.copy(currentTrack = queue.current, queue = Collections.unmodifiableList(queue.queue), history = Collections.unmodifiableList(queue.history), autoplayAnchor = queue.anchor, autoplayFetched = queue.autoplayFetched, isLoading = loading, statusMessage = message, statusDetail = detail) }
        if (persist) saveSession()
    }
    fun release() { cancelSleepTimer(); invalidate(); preferences?.close() }
}
