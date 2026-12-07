package io.github.stevenzektyramadhan.isle.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import io.github.stevenzektyramadhan.isle.model.AudioQuality
import io.github.stevenzektyramadhan.isle.model.RepeatMode
import io.github.stevenzektyramadhan.isle.model.SavedSession
import io.github.stevenzektyramadhan.isle.model.TrackItem

private val Context.playerSettings by preferencesDataStore("player_settings")

internal data class PlayerSettings(
    val volume: Float = 1f,
    val autoplayEnabled: Boolean = true,
    val session: SavedSession? = null,
    val favorites: List<TrackItem> = emptyList(),
    val listeningHistory: List<TrackItem> = emptyList(),
    val audioQuality: AudioQuality = AudioQuality.HIGH,
    val showArtwork: Boolean = true,
    val repeatMode: RepeatMode = RepeatMode.OFF,
)

internal interface SettingsStore {
    suspend fun read(): PlayerSettings
    suspend fun setVolume(volume: Float)
    suspend fun setAutoplay(enabled: Boolean)
    suspend fun setSession(session: SavedSession?) {}
    suspend fun setFavorites(tracks: List<TrackItem>) {}
    suspend fun setListeningHistory(tracks: List<TrackItem>) {}
    suspend fun setAudioQuality(quality: AudioQuality) {}
    suspend fun setShowArtwork(enabled: Boolean) {}
    suspend fun setRepeatMode(mode: RepeatMode) {}
}

internal class DataStoreSettings(private val store: DataStore<Preferences>) : SettingsStore {
    constructor(context: Context) : this(context.applicationContext.playerSettings)

    private val volume = floatPreferencesKey("volume")
    private val autoplay = booleanPreferencesKey("autoplay")
    private val session = stringPreferencesKey("session")
    private val favorites = stringPreferencesKey("favorites")
    private val history = stringPreferencesKey("listening_history")
    private val audioQuality = stringPreferencesKey("audio_quality")
    private val showArtwork = booleanPreferencesKey("show_artwork")
    private val repeatMode = stringPreferencesKey("repeat_mode")

    override suspend fun read(): PlayerSettings {
        val values = store.data.first()
        val gain = values[volume]?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        val quality = values[audioQuality]?.let { raw -> AudioQuality.entries.firstOrNull { it.name == raw } } ?: AudioQuality.HIGH
        val repeat = values[repeatMode]?.let { raw -> RepeatMode.entries.firstOrNull { it.name == raw } } ?: RepeatMode.OFF
        return PlayerSettings(
            volume = gain,
            autoplayEnabled = values[autoplay] ?: true,
            session = values[session]?.let(::decodeSession),
            favorites = decodeTracks(values[favorites]),
            listeningHistory = decodeTracks(values[history]),
            audioQuality = quality,
            showArtwork = values[showArtwork] ?: true,
            repeatMode = repeat,
        )
    }

    override suspend fun setVolume(volume: Float) { store.edit { it[this.volume] = volume } }
    override suspend fun setAutoplay(enabled: Boolean) { store.edit { it[autoplay] = enabled } }
    override suspend fun setSession(session: SavedSession?) { store.edit { if (session == null) it.remove(this.session) else it[this.session] = encodeSession(session) } }
    override suspend fun setFavorites(tracks: List<TrackItem>) { store.edit { it[favorites] = encodeTracks(tracks) } }
    override suspend fun setListeningHistory(tracks: List<TrackItem>) { store.edit { it[history] = encodeTracks(tracks) } }
    override suspend fun setAudioQuality(quality: AudioQuality) { store.edit { it[audioQuality] = quality.name } }
    override suspend fun setShowArtwork(enabled: Boolean) { store.edit { it[showArtwork] = enabled } }
    override suspend fun setRepeatMode(mode: RepeatMode) { store.edit { it[repeatMode] = mode.name } }
}

private fun trackJson(track: TrackItem) = buildJsonObject {
    put("id", track.id); put("title", track.title); track.artist?.let { put("artist", it) }
    put("url", track.originalUrl); track.durationSecs?.let { put("duration", it) }
    track.artworkUrl?.let { put("artwork", it) }
}
private fun readTrack(value: JsonElement): TrackItem {
    val obj = value.jsonObject
    return TrackItem(
        id = obj.getValue("id").jsonPrimitive.content,
        title = obj.getValue("title").jsonPrimitive.content,
        artist = obj["artist"]?.jsonPrimitive?.contentOrNull,
        originalUrl = obj.getValue("url").jsonPrimitive.content,
        durationSecs = obj["duration"]?.jsonPrimitive?.longOrNull,
        artworkUrl = obj["artwork"]?.jsonPrimitive?.contentOrNull,
    )
}
internal fun encodeTracks(tracks: List<TrackItem>): String = JsonArray(tracks.map(::trackJson)).toString()
internal fun decodeTracks(value: String?): List<TrackItem> = try { value?.let { Json.parseToJsonElement(it).jsonArray.map(::readTrack) } ?: emptyList() } catch (_: IllegalArgumentException) { emptyList() } catch (_: NoSuchElementException) { emptyList() }
internal fun encodeSession(value: SavedSession): String = buildJsonObject {
    value.current?.let { put("current", trackJson(it)) }; put("queue", JsonArray(value.queue.map(::trackJson))); put("position", value.positionSecs)
}.toString()
internal fun decodeSession(value: String): SavedSession? = try {
    val obj = Json.parseToJsonElement(value).jsonObject
    SavedSession(obj["current"]?.takeUnless { it is JsonNull }?.let(::readTrack), obj.getValue("queue").jsonArray.map(::readTrack), obj.getValue("position").jsonPrimitive.long.coerceAtLeast(0))
} catch (_: IllegalArgumentException) { null } catch (_: NoSuchElementException) { null }
