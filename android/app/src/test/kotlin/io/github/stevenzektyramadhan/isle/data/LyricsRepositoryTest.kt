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

    @Test fun rejectsWrongSongAndWrongArtistSearchCandidates() = runBlocking {
        val repo = LyricsRepository { url ->
            if (url.contains("/api/get")) {
                "null"
            } else {
                """
                [
                  {"trackName": "Completely Different Song", "artistName": "Coldplay", "duration": 200, "syncedLyrics": "[00:05.00]Wrong track"},
                  {"trackName": "Yellow", "artistName": "Other Band", "duration": 200, "syncedLyrics": "[00:05.00]Wrong artist"}
                ]
                """.trimIndent()
            }
        }
        val track = TrackItem("id3", "Coldplay - Yellow", "Coldplay", "https://youtube.com/watch?v=id3", 200)
        assertEquals(LyricsFetchResult.NotFound, repo.fetchLyrics(track))
    }

    @Test fun prefersMatchingTitleAndArtistOverUnrelatedSyncedOrCloserDuration() {
        val raw = """
            [
              {"trackName": "Wrong Song", "artistName": "Wrong Artist", "duration": 200, "syncedLyrics": "[00:05.00]Wrong synced"},
              {"trackName": "Yellow", "artistName": "Coldplay", "duration": 208, "plainLyrics": "Look at the stars"},
              {"trackName": "Yellow", "artistName": "Coldplay", "duration": 210, "syncedLyrics": "[00:10.00]Look at the stars"}
            ]
        """.trimIndent()
        val candidates = LyricsRepository().parseLrclibSearchCandidates(
            raw = raw,
            targetDurationSecs = 200L,
            targetTitle = "Yellow",
            targetArtist = "Coldplay",
        )
        assertEquals(2, candidates.size)
        assertEquals("Look at the stars", candidates.first().synced.single().text)
    }

    @Test fun cleansReversedYoutubeTitleIndonesianNoiseAndArtistSuffixes() {
        val repo = LyricsRepository()
        val (title1, artist1) = repo.cleanTrackMetadata("Yellow - Coldplay (Official Lyric Video)", "Coldplay - Topic")
        assertEquals("Yellow", title1)
        assertEquals("Coldplay", artist1)

        val (title2, artist2) = repo.cleanTrackMetadata("Tulus - Hati-Hati di Jalan (Lirik Lagu & Terjemahan) [Slowed + Reverb]", "Lirik Channel")
        assertEquals("Hati-Hati di Jalan", title2)
        assertEquals("Tulus", artist2)

        val (title3, artist3) = repo.cleanTrackMetadata("Fix You feat. Someone // Live", "ColdplayVEVO")
        assertEquals("Fix You", title3)
        assertEquals("Coldplay", artist3)

        val (title4, artist4) = repo.cleanTrackMetadata("Every Summertime", "NIKI Official")
        assertEquals("Every Summertime", title4)
        assertEquals("NIKI", artist4)
    }

    @Test fun uploaderChannelFallbackSearchesTitleOnlyWithStrictDuration() = runBlocking {
        val requestedUrls = mutableListOf<String>()
        val repo = LyricsRepository { url ->
            requestedUrls.add(url)
            when {
                url.contains("/api/get") -> "null"
                url.contains("Lirik") -> "[]"
                else -> """
                    [
                      {"trackName": "Hati-Hati di Jalan", "artistName": "Tulus", "duration": 320, "syncedLyrics": "[00:10.00]Wrong duration"},
                      {"trackName": "Hati-Hati di Jalan", "artistName": "Tulus", "duration": 242, "syncedLyrics": "[00:10.00]Perjalanan ini"}
                    ]
                """.trimIndent()
            }
        }
        val track = TrackItem("id4", "Hati-Hati di Jalan (Lirik Lagu)", "Lirik Indo Channel", "https://youtube.com/watch?v=id4", 240)
        val found = repo.fetchLyrics(track) as LyricsFetchResult.Found
        assertEquals("Perjalanan ini", found.data.synced.single().text)
        assertTrue(requestedUrls.any { it.contains("/api/search") && !it.contains("Lirik") })

        val badDurationOnlyRepo = LyricsRepository { url ->
            if (url.contains("/api/get") || url.contains("Lirik")) "null"
            else """[{"trackName": "Hati-Hati di Jalan", "artistName": "Tulus", "duration": 320, "syncedLyrics": "[00:10.00]Wrong duration"}]"""
        }
        val track2 = TrackItem("id5", "Hati-Hati di Jalan (Lirik Lagu)", "Lirik Indo Channel", "https://youtube.com/watch?v=id5", 240)
        assertEquals(LyricsFetchResult.NotFound, badDurationOnlyRepo.fetchLyrics(track2))
    }

    @Test fun matchesReversedTitleArtistFromUnrelatedChannelAndCleansRealDevicePatterns() = runBlocking {
        val repo = LyricsRepository { url ->
            if (url.contains("/api/get")) "null"
            else """[{"trackName": "Nuansa Bening", "artistName": "Vidi Aldiano", "duration": 269, "syncedLyrics": "[00:12.00]Oh tiada yang hebat"}]"""
        }
        val track = TrackItem("id6", "Nuansa Bening - Vidi Aldiano | Lirik Video", "YourLyrics", "https://youtube.com/watch?v=id6", 269)
        val found = repo.fetchLyrics(track) as LyricsFetchResult.Found
        assertEquals("Oh tiada yang hebat", found.data.synced.single().text)

        assertEquals("About You" to "The 1975", repo.cleanTrackMetadata("The 1975 - About You (Official)", "The 1975"))
        assertEquals("Halu" to "Feby Putri NC", repo.cleanTrackMetadata("Halu - Feby Putri (Official Lyric Video)", "Feby Putri NC"))
        assertEquals("Symphoni Yang Indah" to "Once", repo.cleanTrackMetadata("Once ~ Symphoni Yang Indah (POD LIRIK)", "POD Lirik"))
    }
}
