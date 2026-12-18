package io.github.stevenzektyramadhan.isle.model

enum class PlayerStatusCode {
    YTDLP_UNAVAILABLE,
    REQUEST_TIMED_OUT,
    NO_TRACKS_FOUND,
    UNSUPPORTED_INPUT,
    PRIVATE_NETWORK_BLOCKED,
    CONTENT_UNAVAILABLE,
    BOT_BLOCKED,
    PLAYBACK_FAILED,
    BACKGROUND_REQUIRED,
    AUTOPLAY_STOPPED,
    YTDLP_UPDATE_FAILED,
    UNKNOWN,
}

data class PlayerStatus(val code: PlayerStatusCode, val message: String)

fun classifyPlayerStatus(message: String): PlayerStatus {
    val code = when (message) {
        "yt-dlp is unavailable" -> PlayerStatusCode.YTDLP_UNAVAILABLE
        "Request timed out" -> PlayerStatusCode.REQUEST_TIMED_OUT
        "No tracks found" -> PlayerStatusCode.NO_TRACKS_FOUND
        "This input is not supported yet" -> PlayerStatusCode.UNSUPPORTED_INPUT
        "Private network addresses are not allowed" -> PlayerStatusCode.PRIVATE_NETWORK_BLOCKED
        "This video is unavailable on YouTube" -> PlayerStatusCode.CONTENT_UNAVAILABLE
        "YouTube temporarily blocked this network" -> PlayerStatusCode.BOT_BLOCKED
        "Extraction failed", "Stream failed", "Playback failed", "Playback service unavailable", "Playback service disconnected", "Autoplay lookup failed", "Playback stopped: repeated errors" -> PlayerStatusCode.PLAYBACK_FAILED
        "Background playback unavailable; open Isle and try again" -> PlayerStatusCode.BACKGROUND_REQUIRED
        "Autoplay disabled", "Autoplay exhausted" -> PlayerStatusCode.AUTOPLAY_STOPPED
        "yt-dlp update failed" -> PlayerStatusCode.YTDLP_UPDATE_FAILED
        else -> PlayerStatusCode.UNKNOWN
    }
    return PlayerStatus(code, message)
}

enum class AudioQuality { HIGH, DATA_SAVER }

enum class RepeatMode {
    OFF,
    ALL,
    ONE;

    fun next(): RepeatMode = when (this) {
        OFF -> ALL
        ALL -> ONE
        ONE -> OFF
    }
}

data class TrackItem(
    val id: String,
    val title: String,
    val artist: String?,
    val originalUrl: String,
    val durationSecs: Long?,
    val artworkUrl: String? = null,
)

private val YOUTUBE_ID_REGEX = Regex("[A-Za-z0-9_-]{11}")

fun TrackItem.effectiveArtworkUrl(): String? {
    artworkUrl?.takeIf { it.isNotBlank() }?.let { return it }
    val host = try {
        java.net.URI(originalUrl).host?.lowercase(java.util.Locale.ROOT)?.trimEnd('.')
    } catch (_: java.net.URISyntaxException) {
        null
    }
    val isYouTube = host == "youtu.be" || host == "youtube.com" || host?.endsWith(".youtube.com") == true
    return if (isYouTube && id.matches(YOUTUBE_ID_REGEX)) {
        "https://i.ytimg.com/vi/$id/hqdefault.jpg"
    } else {
        null
    }
}

data class StreamInfo(val url: String, val userAgent: String?)
data class SavedSession(val current: TrackItem?, val queue: List<TrackItem>, val positionSecs: Long)
enum class SleepTimerPreset(val minutes: Long?) { MINUTES_15(15), MINUTES_30(30), MINUTES_45(45), MINUTES_60(60), END_OF_TRACK(null) }
data class PlaybackPosition(
    val elapsedMillis: Long = 0L,
    val durationSecs: Long? = null,
) {
    val elapsedSecs: Long get() = elapsedMillis / 1000L
}

data class PlayerState(
    val currentTrack: TrackItem? = null,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val ytdlpAvailable: Boolean? = null,
    val statusMessage: String? = null,
    val queue: List<TrackItem> = emptyList(),
    val history: List<TrackItem> = emptyList(),
    val autoplayEnabled: Boolean = true,
    val autoplayAnchor: TrackItem? = null,
    val autoplayFetched: Boolean = false,
    val volume: Float = 1f,
    val preferencesError: String? = null,
    val statusDetail: String? = null,
    val favorites: List<TrackItem> = emptyList(),
    val listeningHistory: List<TrackItem> = emptyList(),
    val sleepTimer: SleepTimerPreset? = null,
    val sleepTimerDeadlineMillis: Long? = null,
    val audioQuality: AudioQuality = AudioQuality.HIGH,
    val showArtwork: Boolean = true,
    val repeatMode: RepeatMode = RepeatMode.OFF,
) {
    val status: PlayerStatus? get() = statusMessage?.let(::classifyPlayerStatus)
}

sealed interface PlayerCommand {
    data class SubmitInput(val input: String) : PlayerCommand
    data class PlayTrack(val track: TrackItem) : PlayerCommand
    data class PlayNext(val track: TrackItem) : PlayerCommand
    data class EnqueueTrack(val track: TrackItem) : PlayerCommand
    data class PlayQueueItem(val index: Int) : PlayerCommand
    data object ShuffleQueue : PlayerCommand
    data object CycleRepeatMode : PlayerCommand
    data class SetAudioQuality(val quality: AudioQuality) : PlayerCommand
    data class SetShowArtwork(val enabled: Boolean) : PlayerCommand
    data object TogglePlayPause : PlayerCommand
    data object Stop : PlayerCommand
    data object Next : PlayerCommand
    data object Previous : PlayerCommand
    data object Play : PlayerCommand
    data object Pause : PlayerCommand
    data object ClearQueue : PlayerCommand
    data object ToggleAutoplay : PlayerCommand
    data class SetVolume(val volume: Float, val persist: Boolean = true) : PlayerCommand
    data class SeekTo(val seconds: Long) : PlayerCommand
    data class RemoveQueueItem(val index: Int) : PlayerCommand
    data class MoveQueueItem(val fromIndex: Int, val toIndex: Int) : PlayerCommand
    data class ToggleFavorite(val track: TrackItem) : PlayerCommand
    data object ClearListeningHistory : PlayerCommand
    data class SetSleepTimer(val preset: SleepTimerPreset) : PlayerCommand
    data object CancelSleepTimer : PlayerCommand
    data class PlayFavorites(val startIndex: Int = 0) : PlayerCommand
}
