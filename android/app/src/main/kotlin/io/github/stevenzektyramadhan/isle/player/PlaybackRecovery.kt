package io.github.stevenzektyramadhan.isle.player

import io.github.stevenzektyramadhan.isle.model.TrackItem

internal enum class RecoveryMode { STARTUP_ALTERNATE, MID_STREAM_REFRESH }

internal data class RecoveryPlan(
    val track: TrackItem,
    val mode: RecoveryMode,
    val resumePositionMillis: Long = 0L,
)

internal class PlaybackRecovery(private val maxMidStreamRetries: Int = MAX_MID_STREAM_RETRIES) {
    private data class Attempt(
        val track: TrackItem,
        val generation: Long,
        val mediaId: String,
        var startupEligible: Boolean,
        var wasReady: Boolean = false,
        var midStreamConsumed: Boolean = false,
    )

    private var attempt: Attempt? = null
    private var budgetGeneration = Long.MIN_VALUE
    private var budgetTrackId: String? = null
    private var midStreamRemaining = 0
    private var lastPrematureEndPosMs = -1L

    fun start(track: TrackItem, generation: Long, mediaId: String, finalStrategy: Boolean) {
        if (generation != budgetGeneration || track.id != budgetTrackId) {
            budgetGeneration = generation
            budgetTrackId = track.id
            midStreamRemaining = maxMidStreamRetries
            lastPrematureEndPosMs = -1L
        }
        attempt = Attempt(track, generation, mediaId, startupEligible = !finalStrategy)
    }

    fun ready(mediaId: String?) {
        attempt?.takeIf { it.mediaId == mediaId }?.let {
            it.startupEligible = false
            it.wasReady = true
        }
    }

    fun retry(generation: Long, mediaId: String?, status: Int?): TrackItem? {
        val current = attempt ?: return null
        if (!current.startupEligible || current.generation != generation || current.mediaId != mediaId || status != 403) return null
        current.startupEligible = false
        return current.track
    }

    fun recoverError(
        generation: Long,
        mediaId: String?,
        status: Int?,
        recoverableIoError: Boolean,
        positionMillis: Long,
        durationMillis: Long?,
    ): RecoveryPlan? {
        retry(generation, mediaId, status)?.let { track ->
            return RecoveryPlan(track, RecoveryMode.STARTUP_ALTERNATE, 0L)
        }
        val current = attempt ?: return null
        if (!current.wasReady || current.midStreamConsumed || current.generation != generation || current.mediaId != mediaId || midStreamRemaining <= 0) {
            return null
        }
        val isRecoverableStatus = status in RECOVERABLE_HTTP_CODES || (status != null && status >= 500)
        if (!isRecoverableStatus && !recoverableIoError) return null
        val clampedPos = positionMillis.coerceAtLeast(0L)
        if (durationMillis != null && durationMillis > 0L && clampedPos >= durationMillis - NEAR_END_MARGIN_MS) return null
        current.midStreamConsumed = true
        midStreamRemaining--
        return RecoveryPlan(current.track, RecoveryMode.MID_STREAM_REFRESH, clampedPos)
    }

    fun recoverPrematureEnd(
        generation: Long,
        mediaId: String?,
        positionMillis: Long,
        durationMillis: Long?,
    ): RecoveryPlan? {
        val current = attempt ?: return null
        if (!current.wasReady || current.midStreamConsumed || current.generation != generation || current.mediaId != mediaId || midStreamRemaining <= 0) {
            return null
        }
        if (durationMillis == null || durationMillis < MIN_PREMATURE_END_DURATION_MS) return null
        val clampedPos = positionMillis.coerceAtLeast(0L)
        if (clampedPos !in MIN_PREMATURE_END_POSITION_MS..(durationMillis - PREMATURE_END_MARGIN_MS)) return null
        if (lastPrematureEndPosMs >= 0L && clampedPos <= lastPrematureEndPosMs + 5_000L) return null
        current.midStreamConsumed = true
        midStreamRemaining--
        lastPrematureEndPosMs = clampedPos
        return RecoveryPlan(current.track, RecoveryMode.MID_STREAM_REFRESH, clampedPos)
    }

    companion object {
        const val MAX_MID_STREAM_RETRIES = 2
        private const val NEAR_END_MARGIN_MS = 3_000L
        private const val MIN_PREMATURE_END_DURATION_MS = 15_000L
        private const val MIN_PREMATURE_END_POSITION_MS = 1_000L
        private const val PREMATURE_END_MARGIN_MS = 8_000L
        private val RECOVERABLE_HTTP_CODES = setOf(403, 404, 408, 410, 429)
    }
}
