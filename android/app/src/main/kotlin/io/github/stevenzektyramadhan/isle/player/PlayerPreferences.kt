package io.github.stevenzektyramadhan.isle.player

import io.github.stevenzektyramadhan.isle.data.settings.SettingsStore
import io.github.stevenzektyramadhan.isle.data.settings.PlayerSettings
import io.github.stevenzektyramadhan.isle.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import java.io.IOException

/** Confined to the engine's main scope. Each field's user intent wins over a late restore. */
internal class PlayerPreferences(
    private val store: SettingsStore,
    scope: CoroutineScope,
    private val target: Target,
) {
    interface Target {
        fun restoreVolume(volume: Float)
        fun restoreAutoplay(enabled: Boolean)
        fun preferencesFailed(message: String)
        fun restoreLibrary(settings: PlayerSettings, session: Boolean, favorites: Boolean, history: Boolean) {}
        fun restoreAudioQuality(quality: AudioQuality) {}
        fun restoreShowArtwork(enabled: Boolean) {}
        fun restoreRepeatMode(mode: RepeatMode) {}
    }

    private var volumeChanged = false
    private var autoplayChanged = false
    private var audioQualityChanged = false
    private var showArtworkChanged = false
    private var repeatModeChanged = false
    private var restored = false
    private val pending = mutableListOf<() -> Unit>()
    private sealed interface Write {
        data class Volume(val value: Float) : Write
        data class Autoplay(val value: Boolean) : Write
        data class Session(val value: SavedSession?) : Write
        data class Favorites(val value: List<TrackItem>) : Write
        data class History(val value: List<TrackItem>) : Write
        data class Quality(val value: AudioQuality) : Write
        data class ShowArtwork(val value: Boolean) : Write
        data class Repeat(val value: RepeatMode) : Write
    }
    private val writes = Channel<Write>(Channel.UNLIMITED)
    private val restore = scope.launch {
        try {
            val saved = store.read()
            if (!volumeChanged) target.restoreVolume(saved.volume)
            if (!autoplayChanged) target.restoreAutoplay(saved.autoplayEnabled)
            if (!audioQualityChanged) target.restoreAudioQuality(saved.audioQuality)
            if (!showArtworkChanged) target.restoreShowArtwork(saved.showArtwork)
            if (!repeatModeChanged) target.restoreRepeatMode(saved.repeatMode)
            target.restoreLibrary(saved, true, true, true)
        } catch (error: IOException) { target.preferencesFailed("Could not read playback preferences: ${error.message}") }
        restored = true
        pending.toList().also { pending.clear() }.forEach { it() }
    }
    private val writer = CoroutineScope(scope.coroutineContext.minusKey(Job)).launch {
        for (write in writes) {
            try {
                restore.join()
                when (write) {
                    is Write.Volume -> store.setVolume(write.value)
                    is Write.Autoplay -> store.setAutoplay(write.value)
                    is Write.Session -> store.setSession(write.value)
                    is Write.Favorites -> store.setFavorites(write.value)
                    is Write.History -> store.setListeningHistory(write.value)
                    is Write.Quality -> store.setAudioQuality(write.value)
                    is Write.ShowArtwork -> store.setShowArtwork(write.value)
                    is Write.Repeat -> store.setRepeatMode(write.value)
                }
            } catch (error: IOException) { target.preferencesFailed("Could not save playback preferences: ${error.message}") }
        }
    }

    fun volume(volume: Float) { volumeChanged = true; check(writes.trySend(Write.Volume(volume)).isSuccess) }
    fun autoplay(enabled: Boolean) { autoplayChanged = true; check(writes.trySend(Write.Autoplay(enabled)).isSuccess) }
    fun audioQuality(quality: AudioQuality) { audioQualityChanged = true; check(writes.trySend(Write.Quality(quality)).isSuccess) }
    fun showArtwork(enabled: Boolean) { showArtworkChanged = true; check(writes.trySend(Write.ShowArtwork(enabled)).isSuccess) }
    fun repeatMode(mode: RepeatMode) { repeatModeChanged = true; check(writes.trySend(Write.Repeat(mode)).isSuccess) }
    fun afterRestore(action: () -> Unit): Boolean {
        if (restored) return false
        pending.add(action)
        return true
    }
    fun isRestored() = restored
    fun session(value: SavedSession?) { check(writes.trySend(Write.Session(value)).isSuccess) }
    fun favorites(value: List<TrackItem>) { check(writes.trySend(Write.Favorites(value)).isSuccess) }
    fun history(value: List<TrackItem>) { check(writes.trySend(Write.History(value)).isSuccess) }
    fun close() { restore.cancel(); writes.close() }
}
