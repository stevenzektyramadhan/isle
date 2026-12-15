package io.github.stevenzektyramadhan.isle.data

import android.content.Context
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import io.github.stevenzektyramadhan.isle.Timing
import io.github.stevenzektyramadhan.isle.IsleApp
import io.github.stevenzektyramadhan.isle.domain.*
import io.github.stevenzektyramadhan.isle.model.*
import io.github.stevenzektyramadhan.isle.update.YtDlpUpdater
import io.github.stevenzektyramadhan.isle.update.YtDlpExecutionGate
import io.github.stevenzektyramadhan.isle.data.extractor.SpotifyResolver
import io.github.stevenzektyramadhan.isle.data.extractor.YouTubeSearch
import io.github.stevenzektyramadhan.isle.data.extractor.NewPipeResolver
import java.net.URI
import java.util.UUID
import kotlinx.coroutines.*

private const val STREAM_FORMAT = "ba[ext=m4a][protocol^=http]/ba[ext=mp3][protocol^=http]/ba[acodec^=vorbis][protocol^=http]/ba[protocol^=http]/b[protocol^=http]"
private const val DATA_SAVER_STREAM_FORMAT = "ba[abr<=80][protocol^=http]/wa[protocol^=http]/ba[ext=m4a][protocol^=http]/ba[protocol^=http]/b[protocol^=http]"
private const val MAX_AUTOPLAY_DURATION_SECS = 12 * 60L

enum class StreamStrategy(val clients: String) {
    NEWPIPE(""),
    ANDROID_WEB("android,web"),
    VISIONOS_DEFAULT("visionos,default"),
}

data class ResolvedStream(val stream: StreamInfo, val strategy: StreamStrategy) {
    val finalStrategy: Boolean get() = strategy == StreamStrategy.VISIONOS_DEFAULT
}

class ExtractorRepository private constructor(
    private val ready: Deferred<Unit>,
    private val availability: () -> Boolean,
    private val invocation: (suspend (String, List<String>) -> String)?,
    private val timing: Timing,
    private val spotify: SpotifyResolver = SpotifyResolver(),
    private val newPipe: suspend (String, AudioQuality) -> StreamInfo? = { url, quality -> NewPipeResolver.resolve(url, quality) },
    private val newPipeTrack: suspend (String) -> TrackItem? = NewPipeResolver::resolveTrack,
    private val newPipePlaylist: suspend (String, Int) -> List<TrackItem>? = { url, limit -> NewPipeResolver.resolvePlaylist(url, limit) },
    private val newPipeRelated: suspend (String) -> List<TrackItem>? = { url -> NewPipeResolver.fetchRelated(url) },
    private val searchFirstForStream: suspend (String) -> TrackItem? = { query -> YouTubeSearch.searchFirst(query) },
    private val onInitRequested: (() -> Unit)? = null,
) {
    private constructor(
        context: Context,
        scope: CoroutineScope,
        available: BooleanArray,
        initTrigger: CompletableDeferred<Unit>,
    ) : this(
        ready = scope.async<Unit>(Dispatchers.IO) {
            try {
                initTrigger.await()
                YtDlpExecutionGate.withUpdate { YoutubeDL.init(context.applicationContext) }
                available[0] = true
                YtDlpExecutionGate.enableManualUpdates()
                scope.launch(Dispatchers.IO) {
                    if (!YtDlpUpdater(context).check()) {
                        scope.launch(Dispatchers.Main.immediate) {
                            (context.applicationContext as IsleApp).playerEngine.noteStatus("yt-dlp update failed")
                        }
                    }
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                android.util.Log.e("ExtractorRepository", "yt-dlp init failed", error)
            } catch (error: LinkageError) {
                android.util.Log.e("ExtractorRepository", "yt-dlp init failed", error)
            }
        }.also {
            scope.launch {
                delay(1_500L)
                initTrigger.complete(Unit)
            }
        },
        availability = { available[0] },
        invocation = null,
        timing = Timing.android,
        onInitRequested = { initTrigger.complete(Unit) },
    )

    @Volatile
    var lastStreamDiagnostic: String? = null
        private set

    constructor(context: Context, scope: CoroutineScope) : this(context, scope, booleanArrayOf(false), CompletableDeferred())

    internal constructor(
        timing: Timing = Timing({ System.nanoTime() / 1_000_000 }, {}),
        spotify: SpotifyResolver = SpotifyResolver(),
        newPipe: suspend (String) -> StreamInfo? = { null },
        newPipeTrack: suspend (String) -> TrackItem? = { null },
        newPipePlaylist: suspend (String, Int) -> List<TrackItem>? = { _, _ -> null },
        newPipeRelated: suspend (String) -> List<TrackItem>? = { null },
        searchFirstForStream: suspend (String) -> TrackItem? = { null },
        invocation: suspend (String, List<String>) -> String,
    ) : this(
        ready = CompletableDeferred(Unit),
        availability = { true },
        invocation = invocation,
        timing = timing,
        spotify = spotify,
        newPipe = { url, _ -> newPipe(url) },
        newPipeTrack = newPipeTrack,
        newPipePlaylist = newPipePlaylist,
        newPipeRelated = newPipeRelated,
        searchFirstForStream = searchFirstForStream,
    )

    suspend fun isAvailable(): Boolean { ready.await(); return availability() }

    suspend fun resolveInput(input: String): TrackItem = resolveInputs(input).first()

    suspend fun searchTracks(query: String, limit: Int = 10): List<TrackItem> = timing.measure(Timing.Stage.METADATA) {
        withContext(Dispatchers.IO) {
            val trimmed = query.trim()
            if (trimmed.isEmpty()) throw ExtractorError.EmptyInput
            val capped = limit.coerceAtLeast(1)
            if (invocation == null) {
                try {
                    val direct = YouTubeSearch.search(trimmed, capped)
                    if (direct.isNotEmpty()) return@withContext direct
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    // Fall back to yt-dlp search if direct HTTP search fails.
                }
            }
            run("ytsearch$capped:$trimmed", listOf("--flat-playlist", "--match-filter", "live_status!=is_live", "-j"))
                .lineSequence()
                .mapNotNull(::parseMetadataLine)
                .take(capped)
                .toList()
                .ifEmpty { throw ExtractorError.NoResults }
        }
    }

    private suspend fun searchFirstTrack(query: String): List<TrackItem> {
        if (invocation == null) {
            try {
                YouTubeSearch.searchFirst(query)?.let { return listOf(it) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                // Fall back to yt-dlp search if direct HTTP search fails.
            }
        }
        return listOfNotNull(run("ytsearch3:$query", listOf("--flat-playlist", "--match-filter", "live_status!=is_live", "-j")).lineSequence().mapNotNull(::parseMetadataLine).firstOrNull())
    }

    private suspend fun resolveDirectUrl(url: String): List<TrackItem> {
        if (isYouTubeUrl(url)) {
            try {
                newPipeTrack(url)?.let { return listOf(it) }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
        return listOfNotNull(run(url, listOf("--no-playlist", "-j")).lineSequence().mapNotNull { parseMetadataLine(it, "webpage_url") }.firstOrNull())
    }

    private suspend fun resolveYouTubePlaylist(url: String): List<TrackItem> {
        if (isYouTubeUrl(url)) {
            try {
                val native = newPipePlaylist(url, 200)
                if (!native.isNullOrEmpty()) return native.take(200)
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }
        return run(url, listOf("--flat-playlist", "--playlist-end", "200", "-j"))
            .lineSequence()
            .mapNotNull(::parseFlatPlaylistLine)
            .take(200)
            .toList()
    }

    suspend fun resolveInputs(input: String): List<TrackItem> = timing.measure(Timing.Stage.METADATA) { withContext(Dispatchers.IO) {
        when (val kind = InputClassifier.classify(input)) {
            is InputKind.SearchQuery -> searchFirstTrack(kind.value)
            is InputKind.DirectUrl -> resolveDirectUrl(kind.value)
            is InputKind.YouTubePlaylist -> resolveYouTubePlaylist(kind.value)
            is InputKind.SpotifyUrl -> spotify.resolve(kind.value) { query -> searchFirstTrack(query) }
        }.ifEmpty { throw ExtractorError.NoResults }
    } }

    suspend fun fetchRelated(
        anchor: TrackItem,
        excludeIds: Set<String> = emptySet(),
        excludeTitles: Set<String> = emptySet(),
    ): List<TrackItem> = withContext(Dispatchers.IO) {
        val titles = (excludeTitles + canonicalTitle(anchor.title)).toMutableSet()
        val ids = excludeIds.toMutableSet()
        fun filterUnique(candidates: Sequence<TrackItem>): List<TrackItem> {
            val deduplicated = candidates.filter { track ->
                val title = canonicalTitle(track.title)
                track.id != anchor.id && title.isNotEmpty() && title !in titles && ids.add(track.id) && titles.add(title)
            }.take(50).toList()
            val singleTrackLength = deduplicated.filter { track ->
                track.durationSecs == null || track.durationSecs in 1..MAX_AUTOPLAY_DURATION_SECS
            }
            return singleTrackLength.ifEmpty { deduplicated }
        }

        val youtube = isYouTubeUrl(anchor.originalUrl)
        if (youtube) {
            try {
                val native = newPipeRelated(anchor.originalUrl)
                if (!native.isNullOrEmpty()) {
                    val filtered = filterUnique(native.asSequence())
                    if (filtered.isNotEmpty()) return@withContext filtered
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
            }
        }

        val search = "ytsearch50:${anchor.title} ${anchor.artist ?: ""} audio"
        val searchArgs = listOf("--flat-playlist", "--match-filter", "live_status!=is_live", "-j")
        val safeId = anchor.id.matches(Regex("[A-Za-z0-9_-]+"))
        if (youtube && safeId) {
            try {
                val rdRaw = run("https://www.youtube.com/watch?v=${anchor.id}&list=RD${anchor.id}", listOf("--flat-playlist", "-I", "2:50", "-j"))
                val rdFiltered = filterUnique(rdRaw.lineSequence().mapNotNull(::parseMetadataLine))
                if (rdFiltered.isNotEmpty()) return@withContext rdFiltered
            } catch (_: ExtractorError) {
            }
        }
        val raw = run(search, searchArgs)
        filterUnique(raw.lineSequence().mapNotNull(::parseMetadataLine)).ifEmpty { throw ExtractorError.NoResults }
    }

    suspend fun resolveStream(
        track: TrackItem,
        finalOnly: Boolean = false,
        skipNewPipe: Boolean = false,
        quality: AudioQuality = AudioQuality.HIGH,
    ): ResolvedStream {
        lastStreamDiagnostic = null
        val diagnostics = mutableListOf<String>()
        try {
            withContext(Dispatchers.IO) { InputClassifier.classify(track.originalUrl) }
        } catch (error: ExtractorError) {
            lastStreamDiagnostic = if (error is ExtractorError.PrivateNetwork) {
                "track:${InputClassifier.lastPrivateDetail ?: "private"}"
            } else {
                "track:${error::class.simpleName ?: "err"}"
            }
            throw error
        }
        val isYtSearchTarget = track.originalUrl.startsWith("ytsearch1:")
        if (!finalOnly && !skipNewPipe && (isYouTubeUrl(track.originalUrl) || isYtSearchTarget)) {
            val started = timing.start()
            var outcome = Timing.Outcome.ERROR
            try {
                val targetUrl = if (isYtSearchTarget) {
                    val query = track.originalUrl.removePrefix("ytsearch1:").trim()
                    val resolved = if (query.isNotEmpty()) searchFirstForStream(query) else null
                    resolved?.originalUrl?.takeIf(::isYouTubeUrl)
                } else {
                    track.originalUrl
                }
                val stream = if (targetUrl != null) newPipe(targetUrl, quality) else null
                if (stream != null) {
                    outcome = Timing.Outcome.UNUSABLE_STREAM
                    withContext(Dispatchers.IO) { InputClassifier.validateStreamUrl(stream.url) }
                    outcome = Timing.Outcome.SUCCESS
                    lastStreamDiagnostic = null
                    return ResolvedStream(stream, StreamStrategy.NEWPIPE)
                }
                outcome = Timing.Outcome.NO_RESULTS
                diagnostics.add("newpipe=empty")
            } catch (error: CancellationException) { outcome = Timing.Outcome.CANCELLED; throw error }
            catch (error: Exception) {
                if (!currentCoroutineContext().isActive) outcome = Timing.Outcome.CANCELLED
                currentCoroutineContext().ensureActive()
                diagnostics.add("newpipe=${error::class.simpleName ?: "err"}")
            }
            finally { timing.record(Timing.Stage.STREAM_NEWPIPE, outcome, started) }
        }
        val formatSpec = if (quality == AudioQuality.DATA_SAVER) DATA_SAVER_STREAM_FORMAT else STREAM_FORMAT
        val common = listOf("-j", "-f", formatSpec, "--no-playlist")
        var lastError: ExtractorError? = null
        // finalOnly is the one remaining strategy after an initial playback 403.
        val strategies = if (finalOnly) listOf(StreamStrategy.VISIONOS_DEFAULT) else listOf(StreamStrategy.ANDROID_WEB, StreamStrategy.VISIONOS_DEFAULT)
        for (strategy in strategies) {
            val stage = when (strategy) {
                StreamStrategy.NEWPIPE -> error("NewPipe is resolved separately")
                StreamStrategy.ANDROID_WEB -> Timing.Stage.STREAM_PRIMARY
                StreamStrategy.VISIONOS_DEFAULT -> Timing.Stage.STREAM_FINAL
            }
            val label = if (strategy == StreamStrategy.ANDROID_WEB) "android" else "visionos"
            val started = timing.start()
            var outcome = Timing.Outcome.ERROR
            try {
                val stream = parseStreamJson(run(track.originalUrl, common + listOf("--extractor-args", "youtube:player_client=${strategy.clients}")))
                if (stream != null && (strategy == StreamStrategy.ANDROID_WEB || !stream.url.contains("c=TVHTML5"))) {
                    withContext(Dispatchers.IO) { InputClassifier.validateStreamUrl(stream.url) }
                    outcome = Timing.Outcome.SUCCESS
                    lastStreamDiagnostic = null
                    return ResolvedStream(stream, strategy)
                }
                outcome = if (stream == null) Timing.Outcome.NO_RESULTS else Timing.Outcome.UNUSABLE_STREAM
                diagnostics.add("$label=${if (stream == null) "empty" else "tvhtml5"}")
            } catch (error: CancellationException) { outcome = Timing.Outcome.CANCELLED; throw error }
            catch (error: ExtractorError) {
                lastError = error
                diagnostics.add("$label=${error::class.simpleName ?: "err"}")
            }
            finally { timing.record(stage, outcome, started) }
        }
        lastStreamDiagnostic = diagnostics.joinToString(";").takeIf { it.isNotEmpty() }
        throw lastError ?: ExtractorError.NoResults
    }

    private fun isYouTubeUrl(raw: String): Boolean {
        val host = try { URI(raw).host?.lowercase(java.util.Locale.ROOT)?.trimEnd('.') } catch (_: java.net.URISyntaxException) { null }
        return host == "youtu.be" || host == "youtube.com" || host?.endsWith(".youtube.com") == true
    }

    private suspend fun run(target: String, args: List<String>): String {
        onInitRequested?.invoke()
        timing.measure(Timing.Stage.INIT_WAIT) {
            if (!isAvailable()) throw ExtractorError.MissingBinary
        }
        invocation?.let { return it(target, args) }
        val id = UUID.randomUUID().toString()
        val request = YoutubeDLRequest(target)
        val options = listOf("--socket-timeout", "10", "--retries", "1", "--extractor-retries", "1") + args
        var index = 0
        while (index < options.size) {
            val option = options[index++]
            if (index < options.size && !options[index].startsWith("-")) request.addOption(option, options[index++]) else request.addOption(option)
        }
        return withTimeoutOrNull(30_000) {
            try {
                YtDlpExecution { YoutubeDL.destroyProcessById(id) }.execute { YoutubeDL.execute(request, id).out }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                timing.extractionException(error)
                throw ExtractorError.Failed
            }
        } ?: run { timing.extractionTimeout(); throw ExtractorError.Timeout }
    }
}
