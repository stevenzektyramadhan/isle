package io.github.stevenzektyramadhan.isle.data

import io.github.stevenzektyramadhan.isle.domain.ExtractorError
import io.github.stevenzektyramadhan.isle.Timing
import io.github.stevenzektyramadhan.isle.model.AudioQuality
import io.github.stevenzektyramadhan.isle.model.TrackItem
import io.github.stevenzektyramadhan.isle.model.StreamInfo
import org.schabi.newpipe.extractor.exceptions.ContentNotAvailableException
import org.schabi.newpipe.extractor.exceptions.SignInConfirmNotBotException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import org.junit.Assert.*
import org.junit.Test
import io.github.stevenzektyramadhan.isle.data.extractor.SpotifyResolver

class ExtractorRepositoryTest {
    private val anchor = TrackItem("anchor", "Song (Official)", "Artist", "https://www.youtube.com/watch?v=anchor", null)

    @Test fun newPipeTimingSeparatesOutcomesWithoutLeakingDetails() = runBlocking {
        for ((stream, failure, expected) in listOf(
            Triple(StreamInfo("https://8.8.8.8/secret", null), false, "success"),
            Triple(null, false, "no_results"),
            Triple(StreamInfo("http://127.0.0.1/secret", null), false, "unusable_stream"),
            Triple(null, true, "error"),
        )) {
            val lines = mutableListOf<String>()
            val repository = ExtractorRepository(Timing({ 10L }, lines::add), newPipe = {
                if (failure) throw IllegalStateException("secret")
                stream
            }) { _, _ -> """{"url":"https://8.8.8.8/fallback"}""" }
            repository.resolveStream(anchor)
            assertEquals("stage=stream_newpipe outcome=$expected elapsed_ms=0", lines.first())
            assertFalse(lines.any { it.contains("secret") })
        }
    }

    @Test fun newPipeSuccessAndFinalRecoveryUseSeparateStrategies() = runBlocking {
        var calls = 0
        val repository = ExtractorRepository(newPipe = { calls++; StreamInfo("https://8.8.8.8/audio", null) }) { _, _ ->
            """{"url":"https://8.8.8.8/final"}"""
        }
        assertEquals(StreamStrategy.NEWPIPE, repository.resolveStream(anchor).strategy)
        assertTrue(repository.resolveStream(anchor, finalOnly = true).finalStrategy)
        assertEquals(1, calls)
    }

    @Test fun newPipeFailureAndUnsafeStreamFallBackToYtDlp() = runBlocking {
        for (failure in listOf(true, false)) {
            var calls = 0
            val repository = ExtractorRepository(newPipe = {
                if (failure) throw IllegalStateException("secret")
                StreamInfo("http://127.0.0.1/private", null)
            }) { _, _ -> calls++; """{"url":"https://8.8.8.8/fallback"}""" }
            assertEquals(StreamStrategy.VISIONOS_DEFAULT, repository.resolveStream(anchor).strategy)
            assertEquals(1, calls)
        }
    }

    @Test fun newPipeCancellationNeverStartsFallback() = runBlocking {
        var calls = 0
        val lines = mutableListOf<String>()
        val repository = ExtractorRepository(Timing({ 10L }, lines::add), newPipe = { throw CancellationException() }) { _, _ -> calls++; "{}" }
        try { repository.resolveStream(anchor); fail("expected cancellation") } catch (_: CancellationException) { }
        assertEquals(0, calls)
        assertEquals(listOf("stage=stream_newpipe outcome=cancelled elapsed_ms=0"), lines)
    }

    @Test fun cancellingActiveNewPipeRequestNeverStartsFallback() = runBlocking {
        val started = CompletableDeferred<Unit>()
        var calls = 0
        val repository = ExtractorRepository(newPipe = { started.complete(Unit); awaitCancellation() }) { _, _ -> calls++; "{}" }
        val job = launch { repository.resolveStream(anchor) }
        started.await()
        job.cancelAndJoin()
        assertEquals(0, calls)
    }

    @Test fun youtubeHostVariantsUseNewPipe() = runBlocking {
        var calls = 0
        val repository = ExtractorRepository(newPipe = { calls++; StreamInfo("https://8.8.8.8/audio", null) }) { _, _ -> fail("unexpected fallback"); "" }
        for (url in listOf("https://youtube.com/watch?v=x", "https://m.youtube.com/watch?v=x", "https://youtu.be/x")) {
            assertEquals(StreamStrategy.NEWPIPE, repository.resolveStream(anchor.copy(originalUrl = url)).strategy)
        }
        assertEquals(3, calls)
    }

    @Test fun nonYoutubeAndSearchTargetsNeverUseNewPipe() = runBlocking {
        var calls = 0
        val repository = ExtractorRepository(newPipe = { calls++; null }) { _, _ -> """{"url":"https://8.8.8.8/audio"}""" }
        for (url in listOf("https://youtube.com.example.com/watch?v=x", "https://notyoutube.com/watch?v=x", "ytsearch1:Song Official Audio")) {
            repository.resolveStream(anchor.copy(originalUrl = url))
        }
        assertEquals(0, calls)
    }

    @Test fun spotifyOembedFallbackUsesExistingYoutubeSearchAndParsesItsResult() = runBlocking {
        val repository = ExtractorRepository(spotify = SpotifyResolver { url ->
            if (url.contains("/embed/")) "bad" else """{"title":"Collection"}"""
        }) { target, args ->
            assertEquals("ytsearch3:Collection", target)
            assertTrue(args.contains("--flat-playlist"))
            """{"id":"yt","title":"Song","uploader":"Singer","url":"https://youtube.com/watch?v=yt","duration":123}"""
        }
        assertEquals(listOf(TrackItem("yt", "Song", "Singer", "https://youtube.com/watch?v=yt", 123)), repository.resolveInputs("spotify:playlist:abc"))
    }

    @Test fun invalidSpotifyResourceDoesNotReachYoutube() = runBlocking {
        val repository = ExtractorRepository { _, _ -> fail("invalid resource reached yt-dlp"); "" }
        try {
            repository.resolveInputs("spotify:track:../../../etc")
            fail("expected invalid resource rejection")
        } catch (_: ExtractorError.NoResults) { }
    }

    @Test fun streamFallbackRecordsBothAttemptsWithoutInputOrExceptionDetails() = runBlocking {
        val lines = mutableListOf<String>()
        val repository = ExtractorRepository(Timing({ 10L }, lines::add)) { _, args ->
            if (args.any { it.contains("visionos,default") }) throw ExtractorError.Failed
            """{"url":"https://8.8.8.8/stream?token=secret"}"""
        }

        assertTrue(repository.resolveStream(anchor).finalStrategy)
        assertEquals(listOf(
            "stage=stream_newpipe outcome=no_results elapsed_ms=0",
            "stage=init_wait outcome=success elapsed_ms=0",
            "stage=stream_primary outcome=error elapsed_ms=0",
            "stage=init_wait outcome=success elapsed_ms=0",
            "stage=stream_final outcome=success elapsed_ms=0",
        ), lines)
    }

    @Test fun visionosStreamIsPreferredAndLeavesAlternateAvailable() = runBlocking {
        val clients = mutableListOf<String>()
        val repository = ExtractorRepository { _, args ->
            val client = args.last().substringAfter("player_client=")
            clients.add(client)
            """{"url":"https://8.8.8.8/$client"}"""
        }
        val resolved = repository.resolveStream(anchor)
        assertEquals("https://8.8.8.8/visionos,default", resolved.stream.url)
        assertFalse(resolved.finalStrategy)
        assertEquals(listOf("visionos,default"), clients)
    }

    @Test fun visionosExtractionFailureOrEmptyResultUsesAndroidVrAlternate() = runBlocking {
        for (failure in listOf(ExtractorError.Timeout, ExtractorError.Failed, null)) {
            val clients = mutableListOf<String>()
            val repository = ExtractorRepository { _, args ->
                val client = args.last().substringAfter("player_client=")
                clients.add(client)
                if (client == "visionos,default") {
                    if (failure != null) throw failure
                    "{}"
                } else """{"url":"https://8.8.8.8/alternate"}"""
            }
            val resolved = repository.resolveStream(anchor)
            assertEquals("https://8.8.8.8/alternate", resolved.stream.url)
            assertTrue(resolved.finalStrategy)
            assertEquals(listOf("visionos,default", "android_vr"), clients)
        }
    }

    @Test fun finalOnlyNeverReentersVisionosStrategy() = runBlocking {
        val clients = mutableListOf<String>()
        val repository = ExtractorRepository { _, args ->
            val client = args.last().substringAfter("player_client=")
            clients.add(client)
            """{"url":"https://8.8.8.8/$client"}"""
        }
        val resolved = repository.resolveStream(anchor, finalOnly = true)
        assertEquals("https://8.8.8.8/android_vr", resolved.stream.url)
        assertTrue(resolved.finalStrategy)
        assertEquals(listOf("android_vr"), clients)
    }

    @Test fun tvhtml5IsRejectedFromAllYtDlpStrategies() = runBlocking {
        val repository = ExtractorRepository { _, _ -> """{"url":"https://8.8.8.8/stream?c=TVHTML5"}""" }
        try {
            repository.resolveStream(anchor)
            fail("visionos TVHTML5 stream must be rejected")
        } catch (_: ExtractorError.NoResults) { }
        assertTrue(repository.lastStreamDiagnostic.orEmpty().contains("visionos=tvhtml5;android_vr=tvhtml5"))
        try {
            repository.resolveStream(anchor, finalOnly = true)
            fail("android_vr TVHTML5 stream must be rejected")
        } catch (_: ExtractorError.NoResults) { }
    }

    @Test fun playlistReturnsValidEntriesAndRequestsBoundedFlatExtraction() = runBlocking {
        val repository = ExtractorRepository { _, args ->
            assertTrue(args.containsAll(listOf("--flat-playlist", "--playlist-end", "200")))
            """{"id":"one","title":"First","url":"https://youtube.com/watch?v=one"}
broken
{"id":"two","title":"Second","url":"https://youtube.com/watch?v=two"}"""
        }
        assertEquals(listOf("one", "two"), repository.resolveInputs("https://youtube.com/playlist?list=abc").map { it.id })
    }

    @Test fun searchUsesFlatUrlAndPlaylistCapsResults() = runBlocking {
        val repository = ExtractorRepository { target, args ->
            assertTrue(args.containsAll(listOf("--flat-playlist", "-j")))
            if (target.startsWith("ytsearch3:")) {
                """{"id":"id","title":"歌曲 ::: \"Song\"","uploader":"歌手 ::: \"Artist\"","url":"https://youtube.com/flat","webpage_url":"https://youtube.com/other","duration":12.9}"""
            } else {
                (1..205).joinToString("\n") { """{"id":"$it","title":"Track $it","url":"https://youtube.com/$it"}""" }
            }
        }
        val track = repository.resolveInputs("song").single()
        assertEquals("歌曲 ::: \"Song\"", track.title)
        assertEquals("歌手 ::: \"Artist\"", track.artist)
        assertEquals("https://youtube.com/flat", track.originalUrl)
        assertEquals(12L, track.durationSecs)
        assertEquals(200, repository.resolveInputs("https://youtube.com/playlist?list=abc").size)
    }

    @Test fun relatedMixFailureFallsBackAndFiltersDuplicatesAndLimitsResults() = runBlocking {
        val repository = ExtractorRepository { target, _ ->
            if (target.startsWith("https://www.youtube.com/watch")) throw ExtractorError.Failed
            assertEquals("ytsearch50:Song (Official) Artist audio", target)
            (listOf("""{"id":"anchor","title":"Other","url":"https://youtube.com/a"}""", """{"id":"x","title":"Song [Live]","url":"https://youtube.com/x"}""", """{"id":"a","title":"First","url":"https://youtube.com/a"}""", """{"id":"a","title":"Different","url":"https://youtube.com/a"}""", """{"id":"b","title":"First (Video)","url":"https://youtube.com/b"}""") +
                (1..55).map { """{"id":"id$it","title":"Unique $it","url":"https://youtube.com/$it"}""" }).joinToString("\n")
        }
        val result = repository.fetchRelated(anchor)
        assertEquals(50, result.size)
        assertEquals("a", result.first().id)
        assertEquals("id49", result.last().id)
    }

    @Test fun cancellationDoesNotTriggerRelatedFallback() = runBlocking {
        var calls = 0
        val repository = ExtractorRepository { _, _ -> calls++; throw CancellationException("cancel") }
        try { repository.fetchRelated(anchor); fail("expected cancellation") } catch (_: CancellationException) { }
        assertEquals(1, calls)
    }

    @Test fun privateInputAndUnsafeMixIdNeverReachExtractor() = runBlocking {
        val targets = mutableListOf<String>()
        val repository = ExtractorRepository { target, _ -> targets.add(target); """{"id":"id","title":"Title","url":"https://youtube.com/id"}""" }
        try { repository.resolveInputs("http://127.0.0.1/playlist?list=x"); fail("expected rejection") } catch (_: ExtractorError.PrivateNetwork) { }
        repository.fetchRelated(anchor.copy(id = "a&list=evil"))
        assertEquals(listOf("ytsearch50:Song (Official) Artist audio"), targets)
    }

    @Test fun directYoutubeUrlPrefersNewPipeTrackAndFallsBackToYtDlp() = runBlocking {
        val publicTrack = TrackItem("abc123", "Direct Title", "Channel", "https://www.youtube.com/watch?v=abc123", 180)
        var ytDlpCalls = 0
        val fastRepo = ExtractorRepository(newPipeTrack = { publicTrack }) { _, _ -> ytDlpCalls++; "" }
        assertEquals(listOf(publicTrack), fastRepo.resolveInputs("https://youtu.be/abc123"))
        assertEquals(0, ytDlpCalls)

        val fallbackRepo = ExtractorRepository(newPipeTrack = { throw IllegalStateException("newpipe error") }) { _, _ ->
            ytDlpCalls++
            """{"id":"abc123","title":"Fallback Title","uploader":"Artist","url":"https://incorrect.example/stream","webpage_url":"https://www.youtube.com/watch?v=abc123","duration":200}"""
        }
        val resolved = fallbackRepo.resolveInputs("https://youtu.be/abc123")
        assertEquals(1, ytDlpCalls)
        assertEquals("Fallback Title", resolved.single().title)
        assertEquals("https://www.youtube.com/watch?v=abc123", resolved.single().originalUrl)
    }

    @Test fun skipNewPipeTriesVisionosBeforeAndroidVrAndRecordsSafeDiagnostics() = runBlocking {
        val clients = mutableListOf<String>()
        val repository = ExtractorRepository(newPipe = { throw IllegalStateException("https://secret.example/token") }) { _, args ->
            val client = args.last().substringAfter("player_client=")
            clients.add(client)
            throw ExtractorError.Timeout
        }
        try {
            repository.resolveStream(anchor)
            fail("expected timeout")
        } catch (_: ExtractorError.Timeout) { }
        assertEquals(listOf("visionos,default", "android_vr"), clients)
        val diag = repository.lastStreamDiagnostic.orEmpty()
        assertTrue(diag.contains("newpipe=IllegalStateException"))
        assertTrue(diag.contains("visionos=Timeout"))
        assertTrue(diag.contains("android_vr=Timeout"))
        assertFalse(diag.contains("secret.example"))

        clients.clear()
        val recovering = ExtractorRepository(newPipe = { StreamInfo("https://8.8.8.8/newpipe", null) }) { _, args ->
            val client = args.last().substringAfter("player_client=")
            clients.add(client)
            """{"url":"https://8.8.8.8/$client"}"""
        }
        val retried = recovering.resolveStream(anchor, finalOnly = false, skipNewPipe = true)
        assertEquals(StreamStrategy.VISIONOS_DEFAULT, retried.strategy)
        assertEquals(listOf("visionos,default"), clients)
        assertNull(recovering.lastStreamDiagnostic)
    }

    @Test fun dataSaverUsesBoundedBitrateFormatAndSearchTracksReturnsMultipleResults() = runBlocking {
        val formats = mutableListOf<String>()
        val repository = ExtractorRepository { target, args ->
            if ("-f" in args) {
                formats.add(args[args.indexOf("-f") + 1])
                """{"url":"https://8.8.8.8/audio"}"""
            } else {
                assertEquals("ytsearch5:lofi", target)
                """{"id":"1","title":"One","url":"https://youtube.com/watch?v=1"}
                {"id":"2","title":"Two","url":"https://youtube.com/watch?v=2"}"""
            }
        }
        repository.resolveStream(anchor, quality = AudioQuality.DATA_SAVER)
        assertTrue(formats.single().contains("abr<=80"))
        val found = repository.searchTracks("lofi", limit = 5)
        assertEquals(listOf("1", "2"), found.map { it.id })
    }

    @Test fun youtubePlaylistPrefersNewPipeAndFallsBackToYtDlp() = runBlocking {
        val nativeTracks = listOf(
            TrackItem("one", "First", "Artist", "https://www.youtube.com/watch?v=one", 120),
            TrackItem("two", "Second", "Artist", "https://www.youtube.com/watch?v=two", 180),
        )
        var ytDlpCalls = 0
        val fastRepo = ExtractorRepository(newPipePlaylist = { _, _ -> nativeTracks }) { _, _ ->
            ytDlpCalls++
            ""
        }
        assertEquals(nativeTracks, fastRepo.resolveInputs("https://www.youtube.com/playlist?list=abc"))
        assertEquals(0, ytDlpCalls)

        val fallbackRepo = ExtractorRepository(newPipePlaylist = { _, _ -> throw IllegalStateException("playlist failed") }) { _, _ ->
            ytDlpCalls++
            """{"id":"three","title":"Third","url":"https://youtube.com/watch?v=three"}"""
        }
        assertEquals(listOf("three"), fallbackRepo.resolveInputs("https://www.youtube.com/playlist?list=abc").map { it.id })
        assertEquals(1, ytDlpCalls)
    }

    @Test fun relatedTracksPreferNewPipeWithDeduplicationAndFallBackToYtDlp() = runBlocking {
        var ytDlpCalls = 0
        val fastRepo = ExtractorRepository(newPipeRelated = {
            listOf(
                anchor,
                TrackItem("dupTitle", "Song (Lyric Video)", "Artist", "https://www.youtube.com/watch?v=dupTitle", 100),
                TrackItem("rel1", "Next Song", "Artist", "https://www.youtube.com/watch?v=rel1", 200),
                TrackItem("rel1", "Next Song Duplicate Id", "Artist", "https://www.youtube.com/watch?v=rel1", 200),
                TrackItem("rel2", "Next Song (Official)", "Artist", "https://www.youtube.com/watch?v=rel2", 210),
            )
        }) { _, _ -> ytDlpCalls++; "" }
        assertEquals(listOf("rel1"), fastRepo.fetchRelated(anchor).map { it.id })
        assertEquals(0, ytDlpCalls)

        val fallbackRepo = ExtractorRepository(newPipeRelated = { throw IllegalStateException("related failed") }) { _, _ ->
            ytDlpCalls++
            """{"id":"fb1","title":"Fallback Related","url":"https://www.youtube.com/watch?v=fb1"}"""
        }
        assertEquals(listOf("fb1"), fallbackRepo.fetchRelated(anchor).map { it.id })
        assertEquals(1, ytDlpCalls)
    }

    @Test fun ytSearchTargetResolvesViaYouTubeSearchAndNewPipeBeforeYtDlpFallback() = runBlocking {
        val searchTrack = TrackItem("dQw4w9WgXcQ", "Song", "Artist", "https://www.youtube.com/watch?v=dQw4w9WgXcQ", 210)
        var ytDlpCalls = 0
        val fastRepo = ExtractorRepository(
            newPipe = { url ->
                assertEquals(searchTrack.originalUrl, url)
                StreamInfo("https://8.8.8.8/newpipe-spotify", null)
            },
            searchFirstForStream = { query ->
                assertEquals("Song Artist Official Audio", query)
                searchTrack
            },
        ) { _, _ -> ytDlpCalls++; "" }

        val resolved = fastRepo.resolveStream(TrackItem("sp1", "Song", "Artist", "ytsearch1:Song Artist Official Audio", 210))
        assertEquals(StreamStrategy.NEWPIPE, resolved.strategy)
        assertEquals("https://8.8.8.8/newpipe-spotify", resolved.stream.url)
        assertEquals(0, ytDlpCalls)

        val fallbackRepo = ExtractorRepository(
            newPipe = { throw IllegalStateException("newpipe failed") },
            searchFirstForStream = { searchTrack },
        ) { _, _ ->
            ytDlpCalls++
            """{"url":"https://8.8.8.8/ytdlp-spotify"}"""
        }
        val fallback = fallbackRepo.resolveStream(TrackItem("sp1", "Song", "Artist", "ytsearch1:Song Artist Official Audio", 210))
        assertEquals(StreamStrategy.VISIONOS_DEFAULT, fallback.strategy)
        assertEquals("https://8.8.8.8/ytdlp-spotify", fallback.stream.url)
        assertEquals(1, ytDlpCalls)
    }

    @Test fun relatedTracksSkipLongCompilationsUnlessNoShortTracksExist() = runBlocking {
        val longTrack = TrackItem("long1", "1 Hour Mix", "DJ", "https://www.youtube.com/watch?v=long1", 3600)
        val shortTrack = TrackItem("short1", "Single Song", "Artist", "https://www.youtube.com/watch?v=short1", 210)
        val mixedRepo = ExtractorRepository(newPipeRelated = { listOf(longTrack, shortTrack) }) { _, _ -> "" }
        assertEquals(listOf("short1"), mixedRepo.fetchRelated(anchor).map { it.id })

        val longOnlyRepo = ExtractorRepository(newPipeRelated = { listOf(longTrack) }) { _, _ -> "" }
        assertEquals(listOf("long1"), longOnlyRepo.fetchRelated(anchor).map { it.id })
    }

    @Test fun fetchRelatedFallsBackWhenNativeRelatedItemsAreAlreadyExcluded() = runBlocking {
        val seenTrack = TrackItem("seen1", "Seen Song", "Artist", "https://www.youtube.com/watch?v=seen1", 200)
        val targets = mutableListOf<String>()
        val repo = ExtractorRepository(
            newPipeRelated = { listOf(seenTrack) },
        ) { target, _ ->
            targets.add(target)
            if (target.contains("list=RD")) {
                """{"id":"fresh1","title":"Fresh Song","uploader":"Artist","url":"https://www.youtube.com/watch?v=fresh1","duration":210}"""
            } else {
                ""
            }
        }
        val result = repo.fetchRelated(anchor, excludeIds = setOf("seen1"))
        assertEquals(listOf("fresh1"), result.map { it.id })
        assertTrue(targets.any { it.contains("list=RD") })
    }

    @Test fun newPipeContentNotAvailableFallsBackToAndroidVrWhenVisionosFails() = runBlocking {
        val clients = mutableListOf<String>()
        val repository = ExtractorRepository(newPipe = {
            throw ContentNotAvailableException("Video unavailable")
        }) { _, args ->
            val client = args.last().substringAfter("player_client=")
            clients.add(client)
            if (client == "visionos,default") throw ExtractorError.Failed
            """{"url":"https://8.8.8.8/android_vr"}"""
        }
        val resolved = repository.resolveStream(anchor)
        assertEquals(StreamStrategy.ANDROID_VR, resolved.strategy)
        assertTrue(resolved.finalStrategy)
        assertNull(repository.lastStreamDiagnostic)
        assertEquals(listOf("visionos,default", "android_vr"), clients)
    }

    @Test fun unavailableVideoSurfacesContentUnavailableWithSafeDiagnostics() = runBlocking {
        val repository = ExtractorRepository(newPipe = {
            throw ContentNotAvailableException("This video has been removed by the uploader https://secret.example/id")
        }) { _, _ -> throw ExtractorError.Failed }
        try {
            repository.resolveStream(anchor)
            fail("expected ContentUnavailable")
        } catch (_: ExtractorError.ContentUnavailable) { }
        val diag = repository.lastStreamDiagnostic.orEmpty()
        assertEquals("newpipe=ContentNotAvailableException(removed);visionos=Failed;android_vr=Failed", diag)
        assertFalse(diag.contains("secret.example"))
    }

    @Test fun botBlockedAndReasonClassifierArePrivacySafe() = runBlocking {
        assertEquals("bot", classifyExtractionReason(SignInConfirmNotBotException("https://secret.example/watch?v=123")))
        assertEquals("bot", classifyExtractionReasonMessage("Sign in to confirm you're not a bot https://secret.example/abc"))
        assertEquals("age", classifyExtractionReasonMessage("Sign in to confirm your age"))
        assertEquals("private", classifyExtractionReasonMessage("This video is private"))
        assertEquals("members", classifyExtractionReasonMessage("Join this channel to get access to members-only content"))
        assertEquals("geo", classifyExtractionReasonMessage("The uploader has not made this video available in your country"))
        assertEquals("removed", classifyExtractionReasonMessage("Video has been removed due to a copyright claim"))
        assertEquals("unavailable", classifyExtractionReasonMessage("This video is unavailable"))
        assertEquals("reload", classifyExtractionReasonMessage("The page needs to be reloaded"))
        assertEquals("no_format", classifyExtractionReasonMessage("Requested format is not available"))
        assertEquals("http_429", classifyExtractionReasonMessage("HTTP Error 429: Too Many Requests"))
        assertEquals("http_403", classifyExtractionReasonMessage("HTTP Error 403: Forbidden"))
        assertEquals("network", classifyExtractionReasonMessage("Failed to resolve 'www.youtube.com'"))
        assertNull(classifyExtractionReasonMessage("arbitrary error with https://secret.example/token"))

        assertEquals(
            mapOf(
                ExtractorError.EmptyInput to "EmptyInput",
                ExtractorError.PrivateNetwork to "PrivateNetwork",
                ExtractorError.MissingBinary to "MissingBinary",
                ExtractorError.Timeout to "Timeout",
                ExtractorError.NoResults to "NoResults",
                ExtractorError.Unsupported to "Unsupported",
                ExtractorError.Failed to "Failed",
                ExtractorError.ContentUnavailable to "ContentUnavailable",
                ExtractorError.BotBlocked to "BotBlocked",
            ),
            listOf(
                ExtractorError.EmptyInput,
                ExtractorError.PrivateNetwork,
                ExtractorError.MissingBinary,
                ExtractorError.Timeout,
                ExtractorError.NoResults,
                ExtractorError.Unsupported,
                ExtractorError.Failed,
                ExtractorError.ContentUnavailable,
                ExtractorError.BotBlocked,
            ).associateWith { it.diagnosticName },
        )

        val botRepo = ExtractorRepository(newPipe = {
            throw SignInConfirmNotBotException("Sign in to confirm you're not a bot https://secret.example/watch?v=123")
        }) { _, _ -> throw ExtractorError.Failed }
        try {
            botRepo.resolveStream(anchor)
            fail("expected BotBlocked")
        } catch (_: ExtractorError.BotBlocked) { }
        val diag = botRepo.lastStreamDiagnostic.orEmpty()
        assertEquals("newpipe=SignInConfirmNotBotException(bot);visionos=Failed;android_vr=Failed", diag)
        assertFalse(diag.contains("secret.example"))
    }
}
