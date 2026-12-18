package io.github.stevenzektyramadhan.isle.player

import io.github.stevenzektyramadhan.isle.data.ExtractorRepository
import io.github.stevenzektyramadhan.isle.Timing
import io.github.stevenzektyramadhan.isle.data.ResolvedStream
import io.github.stevenzektyramadhan.isle.data.StreamStrategy
import io.github.stevenzektyramadhan.isle.domain.ExtractorError
import io.github.stevenzektyramadhan.isle.model.*
import io.github.stevenzektyramadhan.isle.data.settings.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.junit.Assert.*
import org.junit.Test

class PlaybackCoordinatorTest {
    private open class LibraryStore(var saved: PlayerSettings) : SettingsStore {
        override suspend fun read() = saved
        override suspend fun setVolume(volume: Float) { saved = saved.copy(volume = volume) }
        override suspend fun setAutoplay(enabled: Boolean) { saved = saved.copy(autoplayEnabled = enabled) }
        override suspend fun setSession(session: SavedSession?) { saved = saved.copy(session = session) }
        override suspend fun setFavorites(tracks: List<TrackItem>) { saved = saved.copy(favorites = tracks) }
        override suspend fun setListeningHistory(tracks: List<TrackItem>) { saved = saved.copy(listeningHistory = tracks) }
        override suspend fun setAudioQuality(quality: AudioQuality) { saved = saved.copy(audioQuality = quality) }
        override suspend fun setShowArtwork(enabled: Boolean) { saved = saved.copy(showArtwork = enabled) }
        override suspend fun setRepeatMode(mode: RepeatMode) { saved = saved.copy(repeatMode = mode) }
    }

    @Test fun earlyFavoriteToggleMergesWithSavedLibrary() = runBlocking {
        val saved = TrackItem("a", "Alpha", null, "https://youtube.com/watch?v=a", 10)
        val added = saved.copy(id = "b", originalUrl = "https://youtube.com/watch?v=b")
        val gate = CompletableDeferred<Unit>()
        val store = object : LibraryStore(PlayerSettings(favorites = listOf(saved))) {
            override suspend fun read(): PlayerSettings { gate.await(); return savedSnapshot }
            val savedSnapshot = PlayerSettings(favorites = listOf(saved))
        }
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(repository(), this, Output(), settings = store, timing = Timing({ 0L }, {}))
        try {
            coordinator.dispatch(PlayerCommand.ToggleFavorite(added))
            gate.complete(Unit)
            yield(); yield()
            assertEquals(listOf(saved, added), coordinator.state.value.favorites)
        } finally { coordinator.release() }
    }

    @Test fun earlyNoOpCommandsPreserveSavedSessionAndHistory() = runBlocking {
        val item = TrackItem("a", "Alpha", null, "https://youtube.com/watch?v=a", 10)
        val snapshot = PlayerSettings(autoplayEnabled = false, session = SavedSession(item, emptyList(), 7), listeningHistory = listOf(item))
        val gate = CompletableDeferred<Unit>()
        val store = object : LibraryStore(snapshot) {
            override suspend fun read(): PlayerSettings { gate.await(); return snapshot }
        }
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(repository(), this, Output(), settings = store)
        try {
            coordinator.dispatch(PlayerCommand.Previous)
            coordinator.dispatch(PlayerCommand.SeekTo(3))
            gate.complete(Unit)
            yield(); yield()
            assertEquals(item, coordinator.state.value.currentTrack)
            assertEquals(7L, coordinator.position.value.elapsedSecs)
            assertEquals(listOf(item), coordinator.state.value.listeningHistory)
            assertEquals(snapshot.session, store.saved.session)
        } finally { coordinator.release() }
    }

    @Test fun earlyPlaybackAddsToSavedListeningHistory() = runBlocking {
        val item = TrackItem("a", "Alpha", null, "https://youtube.com/watch?v=a", 10)
        val previous = item.copy(id = "prev", title = "Previous", originalUrl = "https://youtube.com/watch?v=prev")
        val snapshot = PlayerSettings(session = SavedSession(item, emptyList(), 3), listeningHistory = listOf(item, previous))
        val gate = CompletableDeferred<Unit>()
        val store = object : LibraryStore(snapshot) {
            override suspend fun read(): PlayerSettings { gate.await(); return snapshot }
        }
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(repository(), this, Output(), settings = store, timing = Timing({ 0L }, {}))
        try {
            coordinator.dispatch(PlayerCommand.Play)
            gate.complete(Unit)
            yield(); coordinator.settled()
            coordinator.playingChanged(true)
            yield()
            assertEquals(listOf(item, previous), store.saved.listeningHistory)
        } finally { coordinator.release() }
    }

    @Test fun interruptedRestoredActivationRetriesAtSavedPosition() = runBlocking {
        val item = TrackItem("a", "Alpha", null, "https://youtube.com/watch?v=a", 10)
        val started = CompletableDeferred<Unit>()
        var calls = 0
        val output = Output()
        val store = LibraryStore(PlayerSettings(session = SavedSession(item, emptyList(), 7)))
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(repository {
            if (++calls == 1) { started.complete(Unit); awaitCancellation() }
        }, this, output, settings = store)
        try {
            yield()
            coordinator.dispatch(PlayerCommand.Play)
            started.await()
            coordinator.dispatch(PlayerCommand.SubmitInput("bad"))
            coordinator.settled()
            coordinator.ready(coordinator.generation)
            assertEquals(listOf(7L), output.seeks)
        } finally { coordinator.release() }
    }

    @Test fun endTimerCancelsPendingSearchEvenIfLookupIgnoresCancellation() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<String>()
        val source = ExtractorRepository { target, args ->
            when {
                target == "ytsearch3:pending" -> withContext(NonCancellable) { started.complete(Unit); gate.await() }
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song")); coordinator.settled()
            val old = coordinator.generation
            coordinator.dispatch(PlayerCommand.SetSleepTimer(SleepTimerPreset.END_OF_TRACK))
            coordinator.dispatch(PlayerCommand.SubmitInput("pending")); started.await()
            coordinator.ended(old)
            gate.complete(track("b", "Beta")); yield(); yield()
            assertEquals(listOf("a"), output.installed)
            assertEquals("a", coordinator.state.value.currentTrack?.id)
            assertFalse(output.playing)
            assertFalse(coordinator.state.value.isLoading)
        } finally { gate.complete(""); coordinator.release() }
    }

    @Test fun clearQueueCancelsPendingAutoplayLookup() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<String>()
        val source = ExtractorRepository { _, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args -> withContext(NonCancellable) { started.complete(Unit); gate.await() }
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song")); coordinator.settled()
            coordinator.ended(coordinator.generation); started.await()
            coordinator.dispatch(PlayerCommand.ClearQueue)
            gate.complete(track("b", "Beta")); yield(); yield()
            assertEquals(listOf("a"), output.installed)
            assertTrue(coordinator.state.value.queue.isEmpty())
            assertFalse(coordinator.state.value.isLoading)
        } finally { gate.complete(""); coordinator.release() }
    }

    @Test fun restoreIsPausedAndSeeksOnReadyAndLibraryPersists() = runBlocking {
        val first = TrackItem("a", "Alpha", null, "https://youtube.com/watch?v=a", 10)
        val second = first.copy(id = "b", originalUrl = "https://youtube.com/watch?v=b")
        val store = LibraryStore(PlayerSettings(session = SavedSession(first, listOf(second), 7)))
        val output = Output()
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(repository(), this, output, settings = store)
        try {
            yield()
            assertEquals(first, coordinator.state.value.currentTrack)
            assertEquals(listOf(second), coordinator.state.value.queue)
            assertFalse(output.playing)
            assertTrue(output.installed.isEmpty())
            coordinator.dispatch(PlayerCommand.Play)
            coordinator.settled()
            assertTrue(output.seeks.isEmpty())
            coordinator.ready(coordinator.generation)
            assertEquals(listOf(7L), output.seeks)
            coordinator.playingChanged(true)
            coordinator.playingChanged(true)
            coordinator.dispatch(PlayerCommand.ToggleFavorite(first))
            yield()
            assertEquals(listOf(first), store.saved.listeningHistory)
            assertEquals(listOf(first), store.saved.favorites)
            assertEquals(first.originalUrl, store.saved.session?.current?.originalUrl)
        } finally { coordinator.release() }
    }

    @Test fun queueEditsAndEndTimerPauseWithoutAdvancing() = runBlocking {
        val output = Output()
        val coordinator = PlaybackCoordinator(repository(), this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
            coordinator.settled()
            coordinator.dispatch(PlayerCommand.MoveQueueItem(2, 0))
            coordinator.dispatch(PlayerCommand.RemoveQueueItem(1))
            assertEquals(listOf("d", "c", "e"), coordinator.state.value.queue.map { it.id })
            coordinator.dispatch(PlayerCommand.SetSleepTimer(SleepTimerPreset.END_OF_TRACK))
            coordinator.ended(coordinator.generation)
            assertFalse(output.playing)
            assertEquals("a", coordinator.state.value.currentTrack?.id)
            assertNull(coordinator.state.value.sleepTimer)
            coordinator.dispatch(PlayerCommand.SetSleepTimer(SleepTimerPreset.MINUTES_15))
            assertNotNull(coordinator.state.value.sleepTimerDeadlineMillis)
            coordinator.dispatch(PlayerCommand.CancelSleepTimer)
            assertNull(coordinator.state.value.sleepTimerDeadlineMillis)
        } finally { coordinator.release() }
    }
    private fun track(id: String, title: String) = """{"id":"$id","title":"$title","uploader":"Artist","url":"https://www.youtube.com/watch?v=$id","webpage_url":"https://www.youtube.com/watch?v=$id","duration":10}"""
    private fun tracks(vararg entries: Pair<String, String>) = entries.joinToString("\n") { (id, title) -> track(id, title) }
    private fun PlaybackCoordinator(extractor: ExtractorRepository, scope: CoroutineScope, output: PlaybackOutput, nowMillis: () -> Long = { System.nanoTime() / 1_000_000 }) =
        io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(extractor, scope, output, timing = Timing(nowMillis, {}), nowMillis = nowMillis)
    private suspend fun PlaybackCoordinator.settled() = withTimeout(5_000) { state.first { !it.isLoading } }
    private class Output : PlaybackOutput {
        val installed = mutableListOf<String>()
        val startPositionsMillis = mutableListOf<Long>()
        var playing = false
        val seeks = mutableListOf<Long>()
        var appliedVolume = 1f
        override suspend fun connect() = Unit
        override fun install(track: TrackItem, stream: ResolvedStream, generation: Long) { installed.add(track.id) }
        override fun install(track: TrackItem, stream: ResolvedStream, generation: Long, startPositionMillis: Long) {
            startPositionsMillis.add(startPositionMillis)
            super.install(track, stream, generation, startPositionMillis)
        }
        override fun play(ready: Boolean) { playing = ready }
        override fun stop() { playing = false }
        override fun seekTo(seconds: Long) { seeks.add(seconds) }
        override fun setVolume(volume: Float) { appliedVolume = volume }
    }

    private fun repository(stream: suspend () -> Unit = {}) = ExtractorRepository { target, args ->
        when {
            "-f" in args -> { stream(); """{"url":"https://8.8.8.8/stream","http_headers":{}}""" }
            target == "ytsearch3:bad" -> throw ExtractorError.Failed
            "--playlist-end" in args -> tracks("a" to "Alpha", "b" to "Beta", "c" to "Gamma", "d" to "Delta", "e" to "Epsilon")
            else -> track("z", "Zeta")
        }
    }

    @Test fun seekClampsToDurationAndStoppedPlaybackRejectsProgressAndSeek() = runBlocking {
        val output = Output()
        val coordinator = PlaybackCoordinator(repository(), this, output)
        try {
            coordinator.dispatch(PlayerCommand.SeekTo(5))
            assertTrue(output.seeks.isEmpty())
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            coordinator.progress(3, 12)
            assertEquals(3L, coordinator.position.value.elapsedSecs)
            assertEquals(12L, coordinator.position.value.durationSecs)
            coordinator.dispatch(PlayerCommand.SeekTo(Long.MAX_VALUE))
            assertEquals(12L, coordinator.position.value.elapsedSecs)
            coordinator.dispatch(PlayerCommand.SeekTo(-5))
            assertEquals(listOf(12L, 0L), output.seeks)
            coordinator.progress(20, 12)
            assertEquals(12L, coordinator.position.value.elapsedSecs)
            coordinator.dispatch(PlayerCommand.Stop)
            coordinator.progress(8, 12)
            coordinator.dispatch(PlayerCommand.SeekTo(4))
            assertEquals(listOf(12L, 0L), output.seeks)
            assertEquals(0L, coordinator.position.value.elapsedSecs)
            assertNull(coordinator.position.value.durationSecs)
        } finally { coordinator.release() }
    }

    @Test fun volumeClampsFiniteCommandsAndRejectsNonFiniteValues() = runBlocking {
        val output = Output()
        val coordinator = PlaybackCoordinator(repository(), this, output)
        try {
            for ((input, expected) in listOf(2f to 1f, -1f to 0f, .4f to .4f, Float.NaN to .4f, Float.POSITIVE_INFINITY to .4f)) {
                coordinator.dispatch(PlayerCommand.SetVolume(input))
                assertEquals(expected, coordinator.state.value.volume)
                assertEquals(expected, output.appliedVolume)
            }
        } finally { coordinator.release() }
    }

    @Test fun replacementStopsOutgoingOutputBeforeStreamResolution() = runBlocking {
        for (command in listOf(PlayerCommand.Next, PlayerCommand.Previous, PlayerCommand.SubmitInput("song"))) {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var block = false
            val output = Output()
            val coordinator = PlaybackCoordinator(repository { if (block) { started.complete(Unit); gate.await() } }, this, output)
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
                coordinator.settled()
                if (command == PlayerCommand.Previous) {
                    coordinator.dispatch(PlayerCommand.Next)
                    coordinator.settled()
                }
                val outgoing = coordinator.generation
                block = true
                coordinator.dispatch(command)
                started.await()
                assertFalse("Outgoing output must stop during $command", output.playing)
                coordinator.ended(outgoing)
                coordinator.activationFailed(outgoing)
                assertTrue(coordinator.state.value.isLoading)
                gate.complete(Unit)
                coordinator.settled()
                assertTrue(output.playing)
            } finally { coordinator.release() }
        }
    }

    @Test fun retiredInstallationsCannotChangeStoppedOrUnavailableSessions() = runBlocking {
        for (retirement in listOf("stop", "halt", "unavailable")) {
            for (callback in listOf("error", "end", "ready")) {
                val output = Output()
                val coordinator = PlaybackCoordinator(repository(), this, output)
                try {
                    coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
                    coordinator.settled()
                    val installed = coordinator.generation
                    when (retirement) {
                        "stop" -> coordinator.dispatch(PlayerCommand.Stop)
                        "halt" -> coordinator.activationFailed(installed)
                        else -> coordinator.unavailable("disconnected")
                    }
                    val stopped = coordinator.state.value
                    when (callback) {
                        "error" -> coordinator.activationFailed(installed)
                        "end" -> coordinator.ended(installed)
                        else -> coordinator.ready(installed)
                    }
                    coroutineContext[Job]!!.children.toList().forEach { it.join() }
                    assertEquals("$retirement / $callback", stopped, coordinator.state.value)
                    assertFalse(output.playing)
                    assertEquals(listOf("a"), output.installed)
                } finally { coordinator.release() }
            }
        }
    }

    @Test fun duplicateInstalledErrorCannotAbort403RecoveryOrSpendFailureBudget() = runBlocking {
        for (recoveryFails in listOf(false, true)) {
            val retryStarted = CompletableDeferred<Unit>()
            val retryResult = CompletableDeferred<Unit>()
            var resolutions = 0
            var failFollowing = false
            val source = repository {
                resolutions++
                if (resolutions == 3) { retryStarted.complete(Unit); retryResult.await() }
                if (failFollowing) throw ExtractorError.Failed
            }
            val recovery = PlaybackRecovery()
            val installs = mutableListOf<String>()
            var mediaId = ""
            var installedGeneration = -1L
            val output = object : PlaybackOutput {
                override suspend fun connect() = Unit
                override fun install(track: TrackItem, stream: ResolvedStream, generation: Long) {
                    installs.add(track.id)
                    mediaId = installs.size.toString()
                    installedGeneration = generation
                    recovery.start(track, generation, mediaId, stream.finalStrategy)
                }
                override fun play(ready: Boolean) = Unit
                override fun stop() = Unit
            }
            val coordinator = PlaybackCoordinator(source, this, output)
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
                coordinator.settled()
                coordinator.ended(coordinator.generation)
                coordinator.settled()
                val failedMediaId = mediaId
                fun deliver403() {
                    coordinator.playerError(installedGeneration, failedMediaId) {
                        recovery.retry(installedGeneration, failedMediaId, 403)
                    }
                }
                deliver403()
                retryStarted.await()
                deliver403()
                assertEquals("b", coordinator.state.value.currentTrack?.id)
                assertEquals(listOf("c", "d", "e"), coordinator.state.value.queue.map { it.id })
                assertTrue(coordinator.state.value.isLoading)
                failFollowing = recoveryFails
                retryResult.complete(Unit)
                coordinator.settled()
                if (recoveryFails) {
                    assertEquals(listOf("a", "b"), installs)
                    assertEquals(listOf("e"), coordinator.state.value.queue.map { it.id })
                } else {
                    assertEquals(listOf("a", "b", "b"), installs)
                    failFollowing = true
                    coordinator.playerError(installedGeneration, mediaId) { recovery.retry(installedGeneration, mediaId, 403) }
                    coordinator.settled()
                    assertEquals(listOf("e"), coordinator.state.value.queue.map { it.id })
                }
                assertEquals("Playback stopped: repeated errors", coordinator.state.value.statusMessage)
            } finally { coordinator.release() }
        }
    }

    @Test fun failedInputResumesInterruptedActivationWithItsPlaybackIntentAndOrigin() = runBlocking {
        for (navigation in listOf("next", "previous", "input", "automatic")) {
            val started = CompletableDeferred<Unit>()
            val gate = CompletableDeferred<Unit>()
            var resolutions = 0
            val output = Output()
            val coordinator = PlaybackCoordinator(repository {
                resolutions++
                if (resolutions == if (navigation == "previous") 3 else 2) {
                    started.complete(Unit)
                    gate.await()
                }
            }, this, output)
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
                coordinator.settled()
                when (navigation) {
                    "previous" -> {
                        coordinator.dispatch(PlayerCommand.Next)
                        coordinator.settled()
                        coordinator.dispatch(PlayerCommand.Previous)
                    }
                    "input" -> coordinator.dispatch(PlayerCommand.SubmitInput("song"))
                    "automatic" -> coordinator.ended(coordinator.generation)
                    else -> coordinator.dispatch(PlayerCommand.Next)
                }
                started.await()
                coordinator.dispatch(PlayerCommand.Pause)
                coordinator.dispatch(PlayerCommand.SubmitInput("bad"))
                coroutineContext[Job]!!.children.toList().forEach { it.join() }
                coordinator.settled()
                assertEquals(navigation, if (navigation == "previous") listOf("a", "b", "a") else if (navigation == "input") listOf("a", "z") else listOf("a", "b"), output.installed)
                assertFalse(output.playing)
                assertFalse(coordinator.state.value.isLoading)
                coordinator.activationFailed(coordinator.generation)
                coordinator.settled()
                assertEquals(navigation, if (navigation == "automatic") "c" else if (navigation == "previous") "a" else if (navigation == "input") "z" else "b", coordinator.state.value.currentTrack?.id)
                assertEquals(navigation, navigation == "automatic", coordinator.state.value.statusMessage == null)
            } finally { coordinator.release() }
        }
    }

    @Test fun obsoleteFailedSubmissionCannotRestoreActivationAfterStopOrNavigation() = runBlocking {
        for (command in listOf(PlayerCommand.Stop, PlayerCommand.Next, PlayerCommand.Previous)) {
            val activationStarted = CompletableDeferred<Unit>()
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupResult = CompletableDeferred<String>()
            val activationGate = CompletableDeferred<Unit>()
            var resolutions = 0
            val source = ExtractorRepository { target, args ->
                when {
                    target == "ytsearch3:pending" -> withContext(NonCancellable) {
                        lookupStarted.complete(Unit)
                        lookupResult.await()
                    }
                    "-f" in args -> {
                        resolutions++
                        if (resolutions == 2) { activationStarted.complete(Unit); activationGate.await() }
                        """{"url":"https://8.8.8.8/stream"}"""
                    }
                    else -> tracks("a" to "Alpha", "b" to "Beta", "c" to "Gamma")
                }
            }
            val output = Output()
            val coordinator = PlaybackCoordinator(source, this, output)
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
                coordinator.settled()
                coordinator.dispatch(PlayerCommand.Next)
                activationStarted.await()
                coordinator.dispatch(PlayerCommand.SubmitInput("pending"))
                lookupStarted.await()
                coordinator.dispatch(command)
                coordinator.settled()
                lookupResult.completeExceptionally(ExtractorError.Failed)
                coroutineContext[Job]!!.children.toList().forEach { it.join() }
                assertEquals(if (command == PlayerCommand.Stop) listOf("a") else if (command == PlayerCommand.Next) listOf("a", "c") else listOf("a", "a"), output.installed)
                assertEquals(if (command == PlayerCommand.Stop) null else if (command == PlayerCommand.Next) "c" else "a", coordinator.state.value.currentTrack?.id)
            } finally { coordinator.release() }
        }
    }

    @Test fun retainedTrackErrorDoesNotCancelPendingSearch() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val result = CompletableDeferred<String>()
        val source = ExtractorRepository { target, args ->
            when {
                target == "ytsearch3:pending" -> { started.complete(Unit); result.await() }
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            val oldGeneration = coordinator.generation
            val track = coordinator.state.value.currentTrack!!
            coordinator.dispatch(PlayerCommand.SubmitInput("pending"))
            withTimeout(5_000) { started.await() }
            coordinator.playerError(oldGeneration, "old") { track }
            coordinator.retry(track, oldGeneration)
            assertTrue(coordinator.state.value.isLoading)
            result.complete(track("b", "Beta"))
            withTimeout(5_000) { coordinator.settled() }
            assertEquals(listOf("a", "b"), output.installed)
            coordinator.playerError(oldGeneration, "old") { track }
            assertEquals("b", coordinator.state.value.currentTrack?.id)
            assertFalse(coordinator.state.value.isLoading)
        } finally { coordinator.release() }
    }

    @Test fun playDuringFailedSearchResumesRetainedPausedTrack() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val result = CompletableDeferred<String>()
        val source = ExtractorRepository { target, args ->
            when {
                target == "ytsearch3:pending" -> { started.complete(Unit); result.await() }
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            coordinator.dispatch(PlayerCommand.Pause)
            coordinator.dispatch(PlayerCommand.SubmitInput("pending"))
            withTimeout(5_000) { started.await() }
            coordinator.dispatch(PlayerCommand.Play)
            assertFalse(output.playing)
            result.completeExceptionally(ExtractorError.Failed)
            withTimeout(5_000) { coordinator.settled() }
            assertTrue(output.playing)
            assertEquals(listOf("a"), output.installed)
            assertEquals("a", coordinator.state.value.currentTrack?.id)
        } finally { coordinator.release() }
    }

    @Test fun failedInputPreservesQueueHistoryAndPlayingTrack() = runBlocking {
        val output = Output()
        val coordinator = PlaybackCoordinator(repository(), this, output)
        coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
        coordinator.settled()
        coordinator.dispatch(PlayerCommand.Next)
        coordinator.settled()
        coordinator.dispatch(PlayerCommand.SubmitInput("bad"))
        coordinator.settled()
        assertEquals("b", coordinator.state.value.currentTrack?.id)
        assertEquals(listOf("c", "d", "e"), coordinator.state.value.queue.map { it.id })
        assertEquals(listOf("a"), coordinator.state.value.history.map { it.id })
        assertTrue(output.playing)
        coordinator.release()
    }

    @Test fun endDuringFailedSubmissionAdvancesPreservedSessionExactlyOnce() = runBlocking {
        for (queued in listOf(true, false)) {
            val lookupStarted = CompletableDeferred<Unit>()
            val lookupResult = CompletableDeferred<String>()
            val source = ExtractorRepository { target, args ->
                when {
                    target == "ytsearch3:pending" -> { lookupStarted.complete(Unit); lookupResult.await() }
                    "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                    "--playlist-end" in args -> tracks("a" to "Alpha", "b" to "Beta", "c" to "Gamma")
                    "-I" in args -> tracks("b" to "Beta", "c" to "Gamma")
                    else -> track("a", "Alpha")
                }
            }
            val output = Output()
            val coordinator = PlaybackCoordinator(source, this, output)
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput(if (queued) "https://www.youtube.com/playlist?list=test" else "song"))
                coordinator.settled()
                val endedGeneration = coordinator.generation
                coordinator.dispatch(PlayerCommand.SubmitInput("pending"))
                withTimeout(5_000) { lookupStarted.await() }
                coordinator.dispatch(PlayerCommand.Pause)

                coordinator.ended(endedGeneration)
                coordinator.ended(endedGeneration)
                assertEquals(listOf("a"), output.installed)
                assertEquals("a", coordinator.state.value.currentTrack?.id)
                assertEquals(if (queued) listOf("b", "c") else emptyList<String>(), coordinator.state.value.queue.map { it.id })
                assertTrue(coordinator.state.value.history.isEmpty())
                lookupResult.completeExceptionally(ExtractorError.Failed)
                coroutineContext[Job]!!.children.toList().forEach { it.join() }
                coordinator.settled()

                assertEquals(listOf("a", "b"), output.installed)
                assertEquals(listOf("a"), coordinator.state.value.history.map { it.id })
                assertEquals(listOf("c"), coordinator.state.value.queue.map { it.id })
                assertEquals("a", coordinator.state.value.autoplayAnchor?.id)
                assertFalse(output.playing)
                coordinator.ended(endedGeneration)
                assertEquals("b", coordinator.state.value.currentTrack?.id)
                assertFalse(coordinator.state.value.isLoading)
            } finally { coordinator.release() }
        }
    }

    @Test fun successfulSubmissionDiscardsDeferredEndOfReplacedTrack() = runBlocking {
        val lookupStarted = CompletableDeferred<Unit>()
        val lookupResult = CompletableDeferred<String>()
        val source = ExtractorRepository { target, args ->
            when {
                target == "ytsearch3:pending" -> { lookupStarted.complete(Unit); lookupResult.await() }
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            val oldGeneration = coordinator.generation
            coordinator.dispatch(PlayerCommand.SubmitInput("pending"))
            withTimeout(5_000) { lookupStarted.await() }
            coordinator.ended(oldGeneration)
            lookupResult.complete(track("b", "Beta"))
            coordinator.settled()
            coordinator.ended(oldGeneration)
            assertEquals(listOf("a", "b"), output.installed)
            assertEquals("b", coordinator.state.value.currentTrack?.id)
            assertEquals("b", coordinator.state.value.autoplayAnchor?.id)
            assertFalse(coordinator.state.value.isLoading)
            assertFalse(coordinator.state.value.autoplayFetched)
        } finally { coordinator.release() }
    }

    @Test fun pauseDuringResolutionSurvivesInstallAndPreviousRestoresQueueFront() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val output = Output()
        val coordinator = PlaybackCoordinator(repository { gate.await() }, this, output)
        coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
        yield()
        coordinator.dispatch(PlayerCommand.Pause)
        gate.complete(Unit)
        coordinator.settled()
        assertFalse(output.playing)
        coordinator.dispatch(PlayerCommand.Next)
        coordinator.settled()
        coordinator.dispatch(PlayerCommand.Previous)
        coordinator.settled()
        assertEquals(listOf("a", "b", "a"), output.installed)
        assertEquals(listOf("b", "c", "d", "e"), coordinator.state.value.queue.map { it.id })
        coordinator.release()
    }

    @Test fun endedAdvancesButThreeAutomaticFailuresLeaveRemainingQueueUntouched() = runBlocking {
        var fail = false
        val output = Output()
        val coordinator = PlaybackCoordinator(repository { if (fail) throw ExtractorError.Failed }, this, output)
        coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
        coordinator.settled()
        fail = true
        coordinator.ended(coordinator.generation)
        coordinator.settled()
        assertEquals(listOf("a"), output.installed)
        assertEquals(listOf("e"), coordinator.state.value.queue.map { it.id })
        assertFalse(output.playing)
        assertFalse(coordinator.state.value.isLoading)
        coordinator.release()
    }

    @Test fun previousAfterFailedActivationReturnsToMostRecentAttemptedTrack() = runBlocking {
        for (automatic in listOf(false, true)) {
            var fail = false
            val output = Output()
            val coordinator = PlaybackCoordinator(repository { if (fail) throw ExtractorError.Failed }, this, output)
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
                coordinator.settled()
                fail = true
                if (automatic) coordinator.ended(coordinator.generation) else coordinator.dispatch(PlayerCommand.Next)
                coordinator.settled()
                fail = false

                coordinator.dispatch(PlayerCommand.Previous)
                coordinator.settled()

                // Rust: src/audio.rs advance_queue and pop_previous (lines 65-79).
                assertEquals(if (automatic) "c" else "a", coordinator.state.value.currentTrack?.id)
                assertEquals(if (automatic) listOf("a", "c") else listOf("a", "a"), output.installed)
                assertEquals(if (automatic) listOf("d", "e") else listOf("b", "c", "d", "e"), coordinator.state.value.queue.map { it.id })
                assertEquals(if (automatic) listOf("a", "b") else emptyList<String>(), coordinator.state.value.history.map { it.id })
            } finally { coordinator.release() }
        }
    }

    @Test fun cancelledNonCooperativeLookupCannotReplaceNewerInput() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val finished = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val source = ExtractorRepository { target, args ->
            if (target == "ytsearch3:old") withContext(NonCancellable) { entered.complete(Unit); gate.await(); finished.complete(Unit) }
            if ("-f" in args) """{"url":"https://8.8.8.8/stream"}"""
            else if (target == "ytsearch3:old") track("old", "Old")
            else track("new", "New")
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        coordinator.dispatch(PlayerCommand.SubmitInput("old"))
        entered.await()
        coordinator.dispatch(PlayerCommand.SubmitInput("new"))
        coordinator.settled()
        gate.complete(Unit)
        finished.await()
        yield()
        assertEquals(listOf("new"), output.installed)
        assertEquals("new", coordinator.state.value.currentTrack?.id)
        coordinator.release()
    }

    @Test fun exhaustedQueueLoadsOneAutoplayPoolAndFiltersTheSessionAnchor() = runBlocking {
        var relatedCalls = 0
        val source = ExtractorRepository { _, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args -> {
                    relatedCalls++
                    tracks("a" to "Alpha", "b" to "Beta")
                }
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        coordinator.dispatch(PlayerCommand.SubmitInput("song"))
        coordinator.settled()
        coordinator.ended(coordinator.generation)
        coordinator.settled()
        coordinator.ended(coordinator.generation)
        coordinator.settled()
        assertEquals(listOf("a", "b"), output.installed)
        assertEquals(2, relatedCalls)
        assertEquals("a", coordinator.state.value.autoplayAnchor?.id)
        assertTrue(coordinator.state.value.autoplayFetched)
        assertFalse(output.playing)
        coordinator.release()
    }

    @Test fun autoplayLookupIsPreparedDuringPlaybackAndConsumedOnAdvance() = runBlocking {
        var calls = 0
        val lookupDone = CompletableDeferred<Unit>()
        val source = ExtractorRepository { _, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args -> { calls++; lookupDone.complete(Unit); track("b", "Beta") }
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            coordinator.playingChanged(true)
            withTimeout(5_000) { lookupDone.await() }
            coroutineContext[Job]!!.children.toList().forEach { it.join() }
            assertEquals("a", coordinator.state.value.currentTrack?.id)
            coordinator.ended(coordinator.generation)
            coordinator.settled()
            assertEquals(listOf("a", "b"), output.installed)
            assertEquals(1, calls)
        } finally { coordinator.release() }
    }

    @Test fun failedRadioPrefetchReportsFailureAndRetriesOnAdvance() = runBlocking {
        var calls = 0
        val lines = mutableListOf<String>()
        val source = ExtractorRepository { _, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args -> if (++calls == 1) "" else track("b", "Beta")
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output, timing = Timing({ 0L }, lines::add))
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            coordinator.playingChanged(true)
            coroutineContext[Job]!!.children.toList().forEach { withTimeout(5_000) { it.join() } }
            assertEquals(listOf("stage=radio_lookup outcome=no_results elapsed_ms=0", "event=prefetch outcome=failure"), lines)
            assertFalse(coordinator.state.value.autoplayFetched)
            coordinator.ended(coordinator.generation)
            coordinator.settled()
            assertEquals(2, calls)
            assertEquals(listOf("a", "b"), output.installed)
            assertEquals("stage=radio_lookup outcome=success elapsed_ms=0", lines.last())
        } finally { coordinator.release() }
    }

    @Test fun cancelledRadioPreparationCannotReplaceNewSession() = runBlocking {
        val started = CompletableDeferred<Unit>()
        val gate = CompletableDeferred<Unit>()
        val source = ExtractorRepository { target, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args -> withContext(NonCancellable) { started.complete(Unit); gate.await(); track("b", "Beta") }
                target == "ytsearch3:new" -> track("c", "New")
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            coordinator.playingChanged(true)
            withTimeout(5_000) { started.await() }
            coordinator.dispatch(PlayerCommand.SubmitInput("new"))
            coordinator.settled()
            gate.complete(Unit)
            coroutineContext[Job]!!.children.toList().forEach { it.join() }
            assertEquals(listOf("a", "c"), output.installed)
            assertEquals("c", coordinator.state.value.currentTrack?.id)
            assertTrue(coordinator.state.value.queue.isEmpty())
        } finally { gate.complete(Unit); coordinator.release() }
    }

    @Test fun prefetchedStreamIsConsumedOnlyBeforeTtl() = runBlocking {
        val ttl = NextTrackPreparation.DEFAULT_TTL_MS
        for ((age, expectedResolutions) in listOf((ttl - 1) to 2, ttl to 3)) {
            var now = 0L
            var resolutions = 0
            val prepared = CompletableDeferred<Unit>()
            val source = repository { resolutions++; if (resolutions == 2) prepared.complete(Unit) }
            val output = Output()
            val coordinator = PlaybackCoordinator(source, this, output) { now }
            coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
            coordinator.settled()
            coordinator.playingChanged(true)
            prepared.await()
            coroutineContext[Job]!!.children.toList().forEach { it.join() }
            coordinator.playingChanged(false)
            now = age
            coordinator.dispatch(PlayerCommand.Next)
            coordinator.settled()
            assertEquals(listOf("a", "b"), output.installed)
            assertEquals(expectedResolutions, resolutions)
            coordinator.release()
        }
    }

    @Test fun prefetchMetricsDistinguishHitFromMissWithoutTrackData() = runBlocking {
        val ttl = NextTrackPreparation.DEFAULT_TTL_MS
        for ((age, outcome) in listOf((ttl - 1) to "hit", ttl to "miss")) {
            var now = 0L
            val lines = mutableListOf<String>()
            val completed = CompletableDeferred<Unit>()
            var resolutions = 0
            val source = repository { if (++resolutions == 2) completed.complete(Unit) }
            val coordinator = PlaybackCoordinator(source, this, Output(), timing = Timing({ now }, lines::add)) { now }
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/playlist?list=test"))
                coordinator.settled()
                coordinator.playingChanged(true)
                withTimeout(5_000) { completed.await() }
                coroutineContext[Job]!!.children.toList().forEach { withTimeout(5_000) { it.join() } }
                coordinator.playingChanged(false)
                now = age
                coordinator.dispatch(PlayerCommand.Next)
                coordinator.settled()
                assertEquals(listOf("event=prefetch outcome=$outcome"), lines)
            } finally { coordinator.release() }
        }
    }

    @Test fun radioLookupReportsOutcomeAndDurationWithoutInputData() = runBlocking {
        for ((response, outcome) in listOf(track("b", "Beta") to "success", "" to "no_results")) {
            var now = 10L
            val lines = mutableListOf<String>()
            val source = ExtractorRepository { _, args ->
                when {
                    "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                    "-I" in args -> { now = 42L; response }
                    else -> track("a", "Alpha")
                }
            }
            val coordinator = PlaybackCoordinator(source, this, Output(), timing = Timing({ now }, lines::add))
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("private song"))
                coordinator.settled()
                coordinator.ended(coordinator.generation)
                coordinator.settled()
                assertEquals(listOf("stage=radio_lookup outcome=$outcome elapsed_ms=32"), lines)
            } finally { coordinator.release() }
        }
    }

    @Test fun manualActivationPreservesSpecificExtractorErrorsAndPlayerDiagnosticDetail() = runBlocking {
        for ((error, expectedMessage) in listOf(
            ExtractorError.Timeout to "Request timed out",
            ExtractorError.MissingBinary to "yt-dlp is unavailable",
            ExtractorError.PrivateNetwork to "Private network addresses are not allowed",
            ExtractorError.ContentUnavailable to "This video is unavailable on YouTube",
            ExtractorError.BotBlocked to "YouTube temporarily blocked this network",
            ExtractorError.Failed to "Playback failed",
        )) {
            val source = ExtractorRepository { _, args ->
                if ("-f" in args) throw error
                track("a", "Alpha")
            }
            val coordinator = PlaybackCoordinator(source, this, Output())
            try {
                coordinator.dispatch(PlayerCommand.SubmitInput("song"))
                coordinator.settled()
                assertEquals(expectedMessage, coordinator.state.value.statusMessage)
                assertFalse(coordinator.state.value.statusDetail.isNullOrBlank())
            } finally { coordinator.release() }
        }

        val clients = mutableListOf<String>()
        val source = ExtractorRepository(newPipe = {
            io.github.stevenzektyramadhan.isle.model.StreamInfo("https://8.8.8.8/np", null)
        }) { _, args ->
            if ("-f" in args) {
                val client = args.last().substringAfter("player_client=")
                clients.add(client)
                """{"url":"https://8.8.8.8/$client"}"""
            } else track("a", "Alpha")
        }
        val coordinator = PlaybackCoordinator(source, this, Output())
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("https://www.youtube.com/watch?v=a"))
            coordinator.settled()
            val track = coordinator.state.value.currentTrack!!
            val gen = coordinator.generation
            coordinator.playerError(gen, "1", "exo:http_403") { track }
            coordinator.settled()
            assertEquals(listOf("visionos,default"), clients)
            coordinator.playerError(gen, "2", "exo:timeout") { null }
            coordinator.settled()
            assertEquals("Playback failed", coordinator.state.value.statusMessage)
            assertEquals("exo:timeout", coordinator.state.value.statusDetail)
        } finally { coordinator.release() }
    }

    @Test fun favoritesPlayAsPlaylistThenAutoplayAfterExhausted() = runBlocking {
        val a = TrackItem("a", "Alpha", "Artist", "https://youtube.com/watch?v=a", 10)
        val b = TrackItem("b", "Beta", "Artist", "https://youtube.com/watch?v=b", 10)
        val c = TrackItem("c", "Gamma", "Artist", "https://youtube.com/watch?v=c", 10)
        val radioCalls = mutableListOf<String>()
        val metadataCalls = mutableListOf<String>()
        val source = ExtractorRepository { target, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args -> { radioCalls.add(target); track("r", "Related") }
                else -> { metadataCalls.add(target); track("m", "Meta") }
            }
        }
        val store = LibraryStore(PlayerSettings(favorites = listOf(a, b, c)))
        val output = Output()
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(source, this, output, settings = store, timing = Timing({ 0L }, {}))
        try {
            yield()
            coordinator.dispatch(PlayerCommand.PlayFavorites(1))
            coordinator.settled()
            assertEquals("b", coordinator.state.value.currentTrack?.id)
            assertEquals(listOf("c"), coordinator.state.value.queue.map { it.id })
            assertTrue(metadataCalls.isEmpty())
            assertTrue(radioCalls.isEmpty())

            coordinator.ended(coordinator.generation)
            coordinator.settled()
            assertEquals("c", coordinator.state.value.currentTrack?.id)
            assertTrue(coordinator.state.value.queue.isEmpty())
            assertTrue(radioCalls.isEmpty())

            coordinator.ended(coordinator.generation)
            coordinator.settled()
            assertEquals("r", coordinator.state.value.currentTrack?.id)
            assertEquals(1, radioCalls.size)

            coordinator.dispatch(PlayerCommand.PlayFavorites(99))
            assertEquals("r", coordinator.state.value.currentTrack?.id)
        } finally { coordinator.release() }
    }

    @Test fun playNextEnqueuePlayQueueItemShuffleRepeatAndSettingsCommandsWork() = runBlocking {
        val a = TrackItem("a", "Alpha", "Artist", "https://youtube.com/watch?v=a", 10)
        val b = TrackItem("b", "Beta", "Artist", "https://youtube.com/watch?v=b", 10)
        val c = TrackItem("c", "Gamma", "Artist", "https://youtube.com/watch?v=c", 10)
        val requestedFormats = mutableListOf<String>()
        val source = ExtractorRepository { _, args ->
            if ("-f" in args) {
                requestedFormats.add(args[args.indexOf("-f") + 1])
                """{"url":"https://8.8.8.8/stream"}"""
            } else {
                track("z", "Zeta")
            }
        }
        val store = LibraryStore(PlayerSettings())
        val output = Output()
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(source, this, output, settings = store, timing = Timing({ 0L }, {}))
        try {
            yield()
            coordinator.dispatch(PlayerCommand.PlayTrack(a))
            coordinator.settled()
            coordinator.dispatch(PlayerCommand.EnqueueTrack(c))
            coordinator.dispatch(PlayerCommand.PlayNext(b))
            assertEquals(listOf("b", "c"), coordinator.state.value.queue.map { it.id })

            coordinator.dispatch(PlayerCommand.PlayQueueItem(1))
            coordinator.settled()
            assertEquals("c", coordinator.state.value.currentTrack?.id)
            assertEquals(listOf("b"), coordinator.state.value.queue.map { it.id })

            coordinator.dispatch(PlayerCommand.CycleRepeatMode)
            assertEquals(RepeatMode.ALL, coordinator.state.value.repeatMode)
            coordinator.dispatch(PlayerCommand.CycleRepeatMode)
            assertEquals(RepeatMode.ONE, coordinator.state.value.repeatMode)
            val installsBeforeRepeat = output.installed.size
            coordinator.progress(8, 10)
            coordinator.ended(coordinator.generation)
            assertEquals(installsBeforeRepeat, output.installed.size)
            assertEquals(0L, coordinator.position.value.elapsedSecs)
            assertTrue(output.playing)

            coordinator.dispatch(PlayerCommand.SetAudioQuality(AudioQuality.DATA_SAVER))
            coordinator.dispatch(PlayerCommand.SetShowArtwork(false))
            assertEquals(AudioQuality.DATA_SAVER, coordinator.state.value.audioQuality)
            assertFalse(coordinator.state.value.showArtwork)
            coordinator.dispatch(PlayerCommand.Next)
            coordinator.settled()
            assertTrue(requestedFormats.last().contains("abr<=80"))
            yield()
            assertEquals(AudioQuality.DATA_SAVER, store.saved.audioQuality)
            assertFalse(store.saved.showArtwork)
            assertEquals(RepeatMode.ONE, store.saved.repeatMode)
        } finally { coordinator.release() }
    }

    @Test fun progressMillisUpdatesBothMillisAndSecsAndSyncsWithSeekAndStop() = runBlocking {
        val output = Output()
        val coordinator = PlaybackCoordinator(repository(), this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            val stateBeforeProgress = coordinator.state.value
            coordinator.progressMillis(12_450L, 120_000L)
            assertSame(stateBeforeProgress, coordinator.state.value)
            assertEquals(12_450L, coordinator.position.value.elapsedMillis)
            assertEquals(12L, coordinator.position.value.elapsedSecs)
            assertEquals(120L, coordinator.position.value.durationSecs)

            coordinator.dispatch(PlayerCommand.SeekTo(30))
            assertEquals(30_000L, coordinator.position.value.elapsedMillis)
            assertEquals(30L, coordinator.position.value.elapsedSecs)

            coordinator.dispatch(PlayerCommand.Stop)
            assertEquals(0L, coordinator.position.value.elapsedMillis)
            assertEquals(0L, coordinator.position.value.elapsedSecs)
        } finally { coordinator.release() }
    }

    @Test fun transientVolumeSkipsPersistenceUntilCommitted() = runBlocking {
        var writes = 0
        val store = object : LibraryStore(PlayerSettings()) {
            override suspend fun setVolume(volume: Float) {
                writes++
                super.setVolume(volume)
            }
        }
        val output = Output()
        val coordinator = io.github.stevenzektyramadhan.isle.player.PlaybackCoordinator(repository(), this, output, settings = store)
        try {
            yield()
            coordinator.dispatch(PlayerCommand.SetVolume(0.5f, persist = false))
            yield()
            assertEquals(0.5f, coordinator.state.value.volume)
            assertEquals(0.5f, output.appliedVolume)
            assertEquals(0, writes)
            assertEquals(1f, store.saved.volume)

            coordinator.dispatch(PlayerCommand.SetVolume(0.6f, persist = true))
            yield()
            assertEquals(0.6f, coordinator.state.value.volume)
            assertEquals(1, writes)
            assertEquals(0.6f, store.saved.volume)
        } finally { coordinator.release() }
    }

    @Test fun backgroundAdvanceAndRetryUsePrepareTransitionInsteadOfStop() = runBlocking {
        var prepareTransitions = 0
        var stops = 0
        var playing = false
        var installedGen = -1L
        val output = object : PlaybackOutput {
            override suspend fun connect() = Unit
            override fun prepareTransition(track: TrackItem?) {
                prepareTransitions++
                playing = false
            }
            override fun install(track: TrackItem, stream: ResolvedStream, generation: Long) {
                installedGen = generation
            }
            override fun play(ready: Boolean) { playing = ready }
            override fun stop() {
                stops++
                playing = false
            }
        }
        val source = ExtractorRepository { _, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream","http_headers":{}}"""
                "-I" in args -> tracks("r1" to "Radio One")
                else -> track("a", "Alpha")
            }
        }
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            assertEquals(0, stops)
            assertEquals(1, prepareTransitions)
            assertTrue(playing)

            // End of track triggers Advance.Fetch (autoplay radio lookup)
            coordinator.ended(installedGen)
            coordinator.settled()
            assertEquals(0, stops)
            assertTrue("Expected prepareTransition on radio advance", prepareTransitions >= 2)
            assertTrue(playing)

            // HTTP 403 triggers retry()
            val recovery = PlaybackRecovery()
            recovery.start(coordinator.state.value.currentTrack!!, installedGen, "m1", false)
            coordinator.playerError(installedGen, "m1") { recovery.retry(installedGen, "m1", 403) }
            coordinator.settled()
            assertEquals(0, stops)
            assertTrue("Expected prepareTransition on retry", prepareTransitions >= 3)
            assertTrue(playing)
        } finally { coordinator.release() }
    }

    @Test fun playAfterBackgroundUnavailableReactivatesCurrentTrackWithoutRestoredPosition() = runBlocking {
        val output = Output()
        val coordinator = PlaybackCoordinator(repository(), this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            assertEquals(listOf("z"), output.installed)

            coordinator.unavailable("Background playback unavailable; open Isle and try again", "service:fgs_blocked")
            assertFalse(output.playing)
            assertEquals("z", coordinator.state.value.currentTrack?.id)
            assertEquals("service:fgs_blocked", coordinator.state.value.statusDetail)

            coordinator.dispatch(PlayerCommand.Play)
            coordinator.settled()
            assertTrue(output.playing)
            assertEquals(listOf("z", "z"), output.installed)
            assertNull(coordinator.state.value.statusMessage)
            assertNull(coordinator.state.value.statusDetail)
        } finally { coordinator.release() }
    }

    @Test fun stoppedOrLookupFailedRetainsLastTrackForReplayAndPersistsSession() = runBlocking {
        val store = LibraryStore(PlayerSettings(autoplayEnabled = false))
        val output = Output()
        val coordinator = PlaybackCoordinator(repository(), this, output, settings = store, timing = Timing({ 0L }, {}))
        try {
            yield()
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            assertEquals("z", coordinator.state.value.currentTrack?.id)

            coordinator.ended(coordinator.generation)
            coordinator.settled()
            yield()
            assertFalse(output.playing)
            assertEquals("z", coordinator.state.value.currentTrack?.id)
            assertEquals("z", store.saved.session?.current?.id)

            coordinator.dispatch(PlayerCommand.Play)
            coordinator.settled()
            assertTrue(output.playing)
            assertEquals(listOf("z", "z"), output.installed)
        } finally { coordinator.release() }

        val failingRepo = ExtractorRepository { target, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args || target.startsWith("ytsearch50:") -> throw ExtractorError.Failed
                else -> track("a", "Alpha")
            }
        }
        val store2 = LibraryStore(PlayerSettings(autoplayEnabled = true))
        val output2 = Output()
        val coordinator2 = PlaybackCoordinator(failingRepo, this, output2, settings = store2, timing = Timing({ 0L }, {}))
        try {
            yield()
            coordinator2.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator2.settled()
            assertEquals("a", coordinator2.state.value.currentTrack?.id)
            coordinator2.ended(coordinator2.generation)
            coordinator2.settled()
            withTimeout(1_000) { while (store2.saved.session?.current?.id != "a") delay(5) }
            assertFalse(output2.playing)
            assertEquals("a", coordinator2.state.value.currentTrack?.id)
            assertEquals("Autoplay lookup failed", coordinator2.state.value.statusMessage)
            assertEquals("a", store2.saved.session?.current?.id)
        } finally { coordinator2.release() }
    }

    @Test fun continuousAutoplayRefillsAcrossBatchesWhenNewTracksAvailable() = runBlocking {
        var relatedCalls = 0
        val source = ExtractorRepository { target, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/stream"}"""
                "-I" in args -> {
                    relatedCalls++
                    if (target.contains("v=a")) tracks("a" to "Alpha", "b" to "Beta")
                    else tracks("b" to "Beta", "c" to "Gamma")
                }
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("song"))
            coordinator.settled()
            coordinator.ended(coordinator.generation)
            coordinator.settled()
            assertEquals("b", coordinator.state.value.currentTrack?.id)

            coordinator.ended(coordinator.generation)
            coordinator.settled()
            assertEquals("c", coordinator.state.value.currentTrack?.id)
            assertEquals(listOf("a", "b", "c"), output.installed)
            assertEquals(2, relatedCalls)
            assertTrue(output.playing)
        } finally { coordinator.release() }
    }

    @Test fun autoAdvancedTrackRecoversMidStreamErrorAtCurrentPositionInsteadOfSkipping() = runBlocking {
        var newPipeCalls = 0
        val source = ExtractorRepository(
            newPipe = { url ->
                newPipeCalls++
                StreamInfo("https://8.8.8.8/np-$newPipeCalls-${url.substringAfter("v=")}", null)
            },
        ) { target, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/ytdlp"}"""
                "--playlist-end" in args -> tracks("a" to "Alpha", "b" to "Beta", "c" to "Gamma")
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        val recovery = PlaybackRecovery()
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("https://youtube.com/playlist?list=abc"))
            coordinator.settled()
            assertEquals("a", coordinator.state.value.currentTrack?.id)
            val genA = coordinator.generation
            recovery.start(coordinator.state.value.currentTrack!!, genA, "m1", false)
            recovery.ready("m1")
            coordinator.ready(genA)

            // Auto-advance to B (Origin.Automatic)
            coordinator.ended(genA)
            coordinator.settled()
            val trackB = coordinator.state.value.currentTrack!!
            assertEquals("b", trackB.id)
            val genB = coordinator.generation
            recovery.start(trackB, genB, "m2", false)
            recovery.ready("m2")
            coordinator.ready(genB)
            coordinator.progressMillis(95_000L, 240_000L)

            // Mid-stream 403 after ready must refresh B at 95s instead of skipping to C.
            coordinator.playerErrorPlan(genB, "m2", "exo:http_403") {
                recovery.recoverError(genB, "m2", 403, recoverableIoError = false, positionMillis = 95_000L, durationMillis = 240_000L)
            }
            coordinator.settled()
            assertEquals("b", coordinator.state.value.currentTrack?.id)
            assertEquals(listOf("a", "b", "b"), output.installed)
            assertEquals(95_000L, output.startPositionsMillis.last())
            assertTrue(output.playing)
            assertNull(coordinator.state.value.statusMessage)
            // Confirm scrubber did not flicker to 0 before ready(), and resumes normal updates after ready().
            coordinator.progressMillis(0L, 240_000L)
            assertEquals(95L, coordinator.position.value.elapsedSecs)
            coordinator.ready(genB)
            coordinator.progressMillis(96_000L, 240_000L)
            assertEquals(96L, coordinator.position.value.elapsedSecs)
        } finally { coordinator.release() }
    }

    @Test fun prematureEndRecoveryResumesCurrentTrackBeforeAllowingAdvance() = runBlocking {
        val source = ExtractorRepository(
            newPipe = { url -> StreamInfo("https://8.8.8.8/np-${url.substringAfter("v=")}", null) },
        ) { _, args ->
            when {
                "-f" in args -> """{"url":"https://8.8.8.8/ytdlp"}"""
                "--playlist-end" in args -> tracks("a" to "Alpha", "b" to "Beta", "c" to "Gamma")
                else -> track("a", "Alpha")
            }
        }
        val output = Output()
        val coordinator = PlaybackCoordinator(source, this, output)
        val recovery = PlaybackRecovery()
        try {
            coordinator.dispatch(PlayerCommand.SubmitInput("https://youtube.com/playlist?list=abc"))
            coordinator.settled()
            val genA = coordinator.generation
            coordinator.ready(genA)
            coordinator.ended(genA)
            coordinator.settled()

            val trackB = coordinator.state.value.currentTrack!!
            assertEquals("b", trackB.id)
            val genB = coordinator.generation
            recovery.start(trackB, genB, "m2", false)
            recovery.ready("m2")
            coordinator.ready(genB)

            val plan = recovery.recoverPrematureEnd(genB, "m2", 60_000L, 240_000L)!!
            coordinator.recoverPlayback(genB, "m2", plan)
            coordinator.settled()
            assertEquals("b", coordinator.state.value.currentTrack?.id)
            assertEquals(60_000L, output.startPositionsMillis.last())
            assertTrue(output.playing)

            // When refreshed stream ends naturally (or anti-loop rejects refresh), ended() advances to C.
            recovery.start(trackB, genB, "m3", false)
            recovery.ready("m3")
            coordinator.ready(genB)
            assertNull(recovery.recoverPrematureEnd(genB, "m3", 61_000L, 240_000L))
            coordinator.ended(genB)
            coordinator.settled()
            assertEquals("c", coordinator.state.value.currentTrack?.id)
        } finally { coordinator.release() }
    }
}
