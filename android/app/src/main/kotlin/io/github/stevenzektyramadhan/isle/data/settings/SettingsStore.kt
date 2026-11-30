package io.github.stevenzektyramadhan.isle.data.settings

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.*
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*
import io.github.stevenzektyramadhan.isle.model.SavedSession
import io.github.stevenzektyramadhan.isle.model.TrackItem

private val Context.playerSettings by preferencesDataStore("player_settings")

internal data class PlayerSettings(val volume: Float = 1f, val autoplayEnabled: Boolean = true, val session: SavedSession? = null, val favorites: List<TrackItem> = emptyList(), val listeningHistory: List<TrackItem> = emptyList())

internal interface SettingsStore {
    suspend fun read(): PlayerSettings
    suspend fun setVolume(volume: Float)
    suspend fun setAutoplay(enabled: Boolean)
    suspend fun setSession(session: SavedSession?) {}
    suspend fun setFavorites(tracks: List<TrackItem>) {}
    suspend fun setListeningHistory(tracks: List<TrackItem>) {}
}

internal class DataStoreSettings(private val store: DataStore<Preferences>) : SettingsStore {
    constructor(context: Context) : this(context.applicationContext.playerSettings)

    private val volume = floatPreferencesKey("volume")
    private val autoplay = booleanPreferencesKey("autoplay")
    private val session = stringPreferencesKey("session")
    private val favorites = stringPreferencesKey("favorites")
    private val history = stringPreferencesKey("listening_history")

    override suspend fun read(): PlayerSettings {
        val values = store.data.first()
        val gain = values[volume]?.takeIf { it.isFinite() }?.coerceIn(0f, 1f) ?: 1f
        return PlayerSettings(gain, values[autoplay] ?: true, values[session]?.let(::decodeSession), decodeTracks(values[favorites]), decodeTracks(values[history]))
    }

    override suspend fun setVolume(volume: Float) { store.edit { it[this.volume] = volume } }
    override suspend fun setAutoplay(enabled: Boolean) { store.edit { it[autoplay] = enabled } }
    override suspend fun setSession(session: SavedSession?) { store.edit { if (session == null) it.remove(this.session) else it[this.session] = encodeSession(session) } }
    override suspend fun setFavorites(tracks: List<TrackItem>) { store.edit { it[favorites] = encodeTracks(tracks) } }
    override suspend fun setListeningHistory(tracks: List<TrackItem>) { store.edit { it[history] = encodeTracks(tracks) } }
}

private fun trackJson(track: TrackItem) = buildJsonObject {
    put("id", track.id); put("title", track.title); track.artist?.let { put("artist", it) }
    put("url", track.originalUrl); track.durationSecs?.let { put("duration", it) }
}
private fun readTrack(value: JsonElement): TrackItem {
    val obj = value.jsonObject
    return TrackItem(obj.getValue("id").jsonPrimitive.content, obj.getValue("title").jsonPrimitive.content, obj["artist"]?.jsonPrimitive?.contentOrNull, obj.getValue("url").jsonPrimitive.content, obj["duration"]?.jsonPrimitive?.longOrNull)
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
