package io.github.stevenzektyramadhan.isle.player

import io.github.stevenzektyramadhan.isle.model.TrackItem
import io.github.stevenzektyramadhan.isle.data.ExtractorRepository
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PlaybackRecoveryTest {
    private val track = TrackItem("one", "One", null, "https://example.com/one", null)

    @Test fun android403UsesAlternateAndAlternate403EndsRecovery() = runBlocking {
        val clients = mutableListOf<String>()
        val repository = ExtractorRepository { _, args ->
            val client = args.last().substringAfter("player_client=")
            clients.add(client)
            """{"url":"https://8.8.8.8/$client"}"""
        }
        val recovery = PlaybackRecovery()
        val first = repository.resolveStream(track)
        recovery.start(track, 1, "first", first.finalStrategy)
        val retry = recovery.retry(1, "first", 403)
        assertEquals(track, retry)
        assertNull(recovery.retry(1, "first", 403))
        val alternate = repository.resolveStream(requireNotNull(retry), finalOnly = true)
        recovery.start(track, 1, "alternate", alternate.finalStrategy)
        assertNull(recovery.retry(1, "first", 403))
        assertNull(recovery.retry(1, "alternate", 403))
        assertEquals("https://8.8.8.8/android_vr", alternate.stream.url)
        assertEquals(listOf("visionos,default", "android_vr"), clients)
    }

    @Test fun initial403RetriesTheSameTrackOnlyOnce() {
        val recovery = PlaybackRecovery()
        recovery.start(track, 1, "item-1", false)
        assertEquals(track, recovery.retry(1, "item-1", 403))
        assertNull(recovery.retry(1, "item-1", 403))
    }

    @Test fun finalStrategyAndNon403DoNotRetry() {
        val recovery = PlaybackRecovery()
        recovery.start(track, 1, "item-1", true)
        assertNull(recovery.retry(1, "item-1", 403))
        recovery.start(track, 2, "item-2", false)
        assertNull(recovery.retry(2, "item-2", 500))
        assertEquals(track, recovery.retry(2, "item-2", 403))
    }

    @Test fun playbackAfterReadyDoesNotRetry() {
        val recovery = PlaybackRecovery()
        recovery.start(track, 1, "item-1", false)
        recovery.ready("item-1")
        assertNull(recovery.retry(1, "item-1", 403))
    }

    @Test fun staleGenerationOrMediaItemCannotRetry() {
        val recovery = PlaybackRecovery()
        recovery.start(track, 2, "item-2", false)
        assertNull(recovery.retry(1, "item-2", 403))
        assertNull(recovery.retry(2, "item-1", 403))
        assertEquals(track, recovery.retry(2, "item-2", 403))
    }

    @Test fun staleReadyDoesNotDisableCurrentRetry() {
        val recovery = PlaybackRecovery()
        recovery.start(track, 2, "item-2", false)
        recovery.ready("item-1")
        assertEquals(track, recovery.retry(2, "item-2", 403))
    }

    @Test fun midStreamErrorAfterReadyRefreshesWithSavedPositionUpToBudget() {
        val recovery = PlaybackRecovery()
        recovery.start(track, 1, "m1", false)
        recovery.ready("m1")

        // Non-IO, non-recoverable status does not refresh.
        assertNull(recovery.recoverError(1, "m1", 400, recoverableIoError = false, positionMillis = 45_000L, durationMillis = 240_000L))
        // Near-end errors skip refresh and let track end naturally.
        assertNull(recovery.recoverError(1, "m1", 403, recoverableIoError = true, positionMillis = 238_000L, durationMillis = 240_000L))

        val plan1 = recovery.recoverError(1, "m1", 403, recoverableIoError = false, positionMillis = 45_000L, durationMillis = 240_000L)
        assertEquals(RecoveryPlan(track, RecoveryMode.MID_STREAM_REFRESH, 45_000L), plan1)
        // Same mediaItem cannot re-trigger mid-stream recovery twice.
        assertNull(recovery.recoverError(1, "m1", 403, recoverableIoError = true, positionMillis = 45_000L, durationMillis = 240_000L))

        // Second refreshed mediaItem on same generation & track uses the second budget slot.
        recovery.start(track, 1, "m2", false)
        recovery.ready("m2")
        val plan2 = recovery.recoverError(1, "m2", null, recoverableIoError = true, positionMillis = 90_000L, durationMillis = 240_000L)
        assertEquals(RecoveryPlan(track, RecoveryMode.MID_STREAM_REFRESH, 90_000L), plan2)

        // Third mediaItem on same generation & track has exhausted the budget.
        recovery.start(track, 1, "m3", false)
        recovery.ready("m3")
        assertNull(recovery.recoverError(1, "m3", 403, recoverableIoError = true, positionMillis = 120_000L, durationMillis = 240_000L))

        // New generation resets the mid-stream retry budget.
        recovery.start(track, 2, "m4", false)
        recovery.ready("m4")
        val planReset = recovery.recoverError(2, "m4", 403, recoverableIoError = false, positionMillis = 15_000L, durationMillis = 240_000L)
        assertEquals(RecoveryPlan(track, RecoveryMode.MID_STREAM_REFRESH, 15_000L), planReset)
    }

    @Test fun prematureEndRefreshesOncePerPositionAndAllowsNaturalEnd() {
        val recovery = PlaybackRecovery()
        recovery.start(track, 1, "m1", false)
        recovery.ready("m1")

        // Unknown or short duration never triggers premature end refresh.
        assertNull(recovery.recoverPrematureEnd(1, "m1", 5_000L, null))
        assertNull(recovery.recoverPrematureEnd(1, "m1", 5_000L, 12_000L))

        // Ending at 60s of a 240s track triggers refresh at 60s.
        val plan = recovery.recoverPrematureEnd(1, "m1", 60_000L, 240_000L)
        assertEquals(RecoveryPlan(track, RecoveryMode.MID_STREAM_REFRESH, 60_000L), plan)

        // If refreshed stream ends again near 62s (within 5s), anti-loop guard allows natural end.
        recovery.start(track, 1, "m2", false)
        recovery.ready("m2")
        assertNull(recovery.recoverPrematureEnd(1, "m2", 62_000L, 240_000L))

        // Ending near real end (238s of 240s) is never treated as premature.
        assertNull(recovery.recoverPrematureEnd(1, "m2", 238_000L, 240_000L))
    }
}
