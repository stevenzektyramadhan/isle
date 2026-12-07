package io.github.stevenzektyramadhan.isle.data

import io.github.stevenzektyramadhan.isle.domain.ExtractorError
import io.github.stevenzektyramadhan.isle.model.TrackItem
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class LyricsRepositoryTest {
    @Test fun parsesLrcTimestampsIncludingMultiTagAndDecimalVariants() {
        val lrc = """
            [ar:Coldplay]
            [ti:Yellow]
            [00:12.5]First line
            [01:02.34][02:05.000]Repeated chorus
            [00:05]Intro line
            [00:20.00]
        """.trimIndent()
        val parsed = LyricsRepository().parseLrc(lrc)
        assertEquals(4, parsed.size)
        assertEquals(5_000L to "Intro line", parsed[0].timeMillis to parsed[0].text)
        assertEquals(12_500L to "First line", parsed[1].timeMillis to parsed[1].text)
        assertEquals(62_340L to "Repeated chorus", parsed[2].timeMillis to parsed[2].text)
        assertEquals(125_000L to "Repeated chorus", parsed[3].timeMillis to parsed[3].text)
        assertEquals(62L, parsed[2].timeSecs)
    }

    @Test fun cleansYoutubeNoiseAndSplitsArtistDashTitle() {
        val repo = LyricsRepository()
        val (title1, artist1) = repo.cleanTrackMetadata("Coldplay - Yellow (Official Video) [4K]", "Coldplay - Topic")
        assertEquals("Yellow", title1)
        assertEquals("Coldplay", artist1)

        val (title2, artist2) = repo.cleanTrackMetadata("NIKI - Every Summertime (Official Music Video) | Shang-Chi", "88rising")
        assertEquals("Every Summertime", title2)
        assertEquals("NIKI", artist2)
    }

    @Test fun cachesFoundAndNotFoundButAllowsRetryAfterError() = runBlocking {
        var calls = 0
        var failNext = true
        val repo = LyricsRepository { url ->
            calls++
            if (failNext) throw ExtractorError.Timeout
            if (url.contains("/api/get")) {
                """{"syncedLyrics":"[00:10.00]Hello world","plainLyrics":"Hello world","instrumental":false}"""
            } else {
                "[]"
            }
        }
        val track = TrackItem("id1", "Yellow", "Coldplay", "https://youtube.com/watch?v=id1", 260)
        assertEquals(LyricsFetchResult.Error, repo.fetchLyrics(track))
        failNext = false
        val found = repo.fetchLyrics(track) as LyricsFetchResult.Found
        assertEquals("Hello world", found.data.synced.single().text)
        val callsAfterFound = calls
        assertEquals(found, repo.fetchLyrics(track))
        assertEquals(callsAfterFound, calls)
    }

    @Test fun searchResponsePrefersSyncedLyricsAndClosestDuration() {
        val raw = """
            [
              {"duration": 200, "plainLyrics": "Plain only"},
              {"duration": 400, "syncedLyrics": "[00:01.00]Wrong length"},
              {"duration": 204, "syncedLyrics": "[00:01.00]Best match"}
            ]
        """.trimIndent()
        val data = LyricsRepository().parseLrclibSearchResponse(raw, targetDurationSecs = 200L)
        assertEquals("Best match", data?.synced?.singleOrNull()?.text)
    }

    @Test fun parsesLrcOffsetHeaderInBothDirections() {
        val advanced = """
            [offset:500]
            [00:10.00]Line A
            [00:00.20]Intro
        """.trimIndent()
        val parsedAdvanced = LyricsRepository().parseLrc(advanced)
        assertEquals(0L, parsedAdvanced[0].timeMillis)
        assertEquals(9_500L, parsedAdvanced[1].timeMillis)

        val delayed = """
            [offset:-500]
            [00:10.00]Line B
        """.trimIndent()
        val parsedDelayed = LyricsRepository().parseLrc(delayed)
        assertEquals(10_500L, parsedDelayed.single().timeMillis)
    }

    @Test fun parallelLookupFallsBackToSearchWhenGetFailsOrReturnsEmpty() = runBlocking {
        val repo = LyricsRepository { url ->
            if (url.contains("/api/get")) throw ExtractorError.Failed
            """[{"duration": 200, "syncedLyrics": "[00:05.00]From search"}]"""
        }
        val track = TrackItem("id2", "Yellow", "Coldplay", "https://youtube.com/watch?v=id2", 200)
        val result = repo.fetchLyrics(track) as LyricsFetchResult.Found
        assertEquals("From search", result.data.synced.single().text)
    }

    @Test fun stripsLeadingAtFromArtistAndReturnsDistinctCandidateVersions() {
        val repo = LyricsRepository()
        val (title, artist) = repo.cleanTrackMetadata("@coldplay - Yellow (Lyrics)", "Dan Music")
        assertEquals("Yellow", title)
        assertEquals("coldplay", artist)

        val raw = """
            [
              {"duration": 268, "syncedLyrics": "[00:34.89] Version A"},
              {"duration": 268, "syncedLyrics": "[00:34.95] Version A duplicate"},
              {"duration": 272, "syncedLyrics": "[00:33.43] Version B"},
              {"duration": 270, "syncedLyrics": "[00:35.66] Version C"}
            ]
        """.trimIndent()
        val versions = repo.parseLrclibSearchCandidates(raw, targetDurationSecs = 268L)
        assertEquals(3, versions.size)
        assertEquals("Version A", versions[0].synced.single().text)
        assertEquals("Version C", versions[1].synced.single().text)
        assertEquals("Version B", versions[2].synced.single().text)
    }
}
