package io.github.stevenzektyramadhan.isle.data.settings

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import kotlinx.coroutines.*
import io.github.stevenzektyramadhan.isle.model.AudioQuality
import io.github.stevenzektyramadhan.isle.model.RepeatMode
import io.github.stevenzektyramadhan.isle.model.SavedSession
import io.github.stevenzektyramadhan.isle.model.TrackItem
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DataStoreSettingsTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test fun libraryAndSessionSurviveRestart() = runBlocking {
        val file = temporary.root.resolve("library.preferences_pb")
        val track = TrackItem("id", "Title", "Artist", "https://youtube.com/watch?v=id", 42)
        val saved = SavedSession(track, listOf(track.copy(id = "next")), 12)
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = DataStoreSettings(PreferenceDataStoreFactory.create(scope = firstScope) { file })
        first.setSession(saved); first.setFavorites(listOf(track)); first.setListeningHistory(listOf(track))
        firstScope.coroutineContext[Job]!!.cancelAndJoin()
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val result = DataStoreSettings(PreferenceDataStoreFactory.create(scope = secondScope) { file }).read()
            assertEquals(saved, result.session)
            assertEquals(listOf(track), result.favorites)
            assertEquals(listOf(track), result.listeningHistory)
        } finally { secondScope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun preferencesSurviveStoreRestart() = runBlocking {
        val file = temporary.root.resolve("player.preferences_pb")
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = DataStoreSettings(PreferenceDataStoreFactory.create(scope = firstScope) { file })
        try {
            assertEquals(PlayerSettings(), first.read())
            first.setVolume(.35f)
            first.setAutoplay(false)
        } finally { firstScope.coroutineContext[Job]!!.cancelAndJoin() }
        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val second = DataStoreSettings(PreferenceDataStoreFactory.create(scope = secondScope) { file })
            assertEquals(PlayerSettings(.35f, false), second.read())
        } finally { secondScope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun invalidStoredVolumeCannotEscapePlayerRange() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val store = PreferenceDataStoreFactory.create(scope = scope) { temporary.root.resolve("invalid.preferences_pb") }
        try {
            for ((input, expected) in listOf(-2f to 0f, 4f to 1f, Float.NaN to 1f)) {
                store.edit { it[floatPreferencesKey("volume")] = input }
                assertEquals(expected, DataStoreSettings(store).read().volume)
            }
        } finally { scope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun audioQualityShowArtworkRepeatModeAndTrackArtworkSurviveRestart() = runBlocking {
        val file = temporary.root.resolve("extended.preferences_pb")
        val track = TrackItem("id", "Title", "Artist", "https://youtube.com/watch?v=id", 42, "https://example.com/cover.jpg")
        val firstScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val first = DataStoreSettings(PreferenceDataStoreFactory.create(scope = firstScope) { file })
        try {
            first.setAudioQuality(AudioQuality.DATA_SAVER)
            first.setShowArtwork(false)
            first.setRepeatMode(RepeatMode.ALL)
            first.setFavorites(listOf(track))
        } finally { firstScope.coroutineContext[Job]!!.cancelAndJoin() }

        val secondScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        try {
            val loaded = DataStoreSettings(PreferenceDataStoreFactory.create(scope = secondScope) { file }).read()
            assertEquals(AudioQuality.DATA_SAVER, loaded.audioQuality)
            assertFalse(loaded.showArtwork)
            assertEquals(RepeatMode.ALL, loaded.repeatMode)
            assertEquals(listOf(track), loaded.favorites)
        } finally { secondScope.coroutineContext[Job]!!.cancelAndJoin() }
    }

    @Test fun decodesLegacyTrackJsonWithoutArtworkField() {
        val legacyJson = """[{"id":"abc","title":"Song","artist":"Singer","url":"https://youtube.com/watch?v=abc","duration":120}]"""
        val decoded = decodeTracks(legacyJson)
        assertEquals(listOf(TrackItem("abc", "Song", "Singer", "https://youtube.com/watch?v=abc", 120, null)), decoded)
    }
}
