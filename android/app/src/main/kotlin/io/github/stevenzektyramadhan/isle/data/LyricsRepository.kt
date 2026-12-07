package io.github.stevenzektyramadhan.isle.data

import io.github.stevenzektyramadhan.isle.data.extractor.SharedHttpClient
import io.github.stevenzektyramadhan.isle.domain.ExtractorError
import io.github.stevenzektyramadhan.isle.model.TrackItem
import kotlin.math.abs
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import okhttp3.HttpUrl.Companion.toHttpUrl

data class LyricLine(val timeMillis: Long, val text: String) {
    val timeSecs: Long get() = timeMillis / 1000L
}

data class LyricsData(
    val synced: List<LyricLine>,
    val plain: String?,
    val instrumental: Boolean = false,
    val alternatives: List<LyricsData> = emptyList(),
) {
    fun allVersions(): List<LyricsData> = listOf(this) + alternatives
}

sealed interface LyricsFetchResult {
    data class Found(val data: LyricsData) : LyricsFetchResult
    data object NotFound : LyricsFetchResult
    data object Error : LyricsFetchResult
}

internal object LyricsStore {
    val repository = LyricsRepository()
    private val offsets = mutableMapOf<String, Long>()
    private val versions = mutableMapOf<String, Int>()

    fun getOffset(url: String): Long = synchronized(offsets) { offsets[url] ?: 0L }

    fun setOffset(url: String, millis: Long) {
        synchronized(offsets) {
            if (millis == 0L) offsets.remove(url) else offsets[url] = millis
        }
    }

    fun getVersionIndex(url: String): Int = synchronized(versions) { versions[url] ?: 0 }

    fun setVersionIndex(url: String, index: Int) {
        synchronized(versions) {
            if (index <= 0) versions.remove(url) else versions[url] = index
        }
    }
}

internal class LyricsRepository(
    private val fetch: suspend (String) -> String = SharedHttpClient.spotifyHttp::get,
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val cache = object : LinkedHashMap<String, LyricsFetchResult>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsFetchResult>?): Boolean = size > 50
    }

    suspend fun fetchLyrics(track: TrackItem): LyricsFetchResult {
        synchronized(cache) { cache[track.originalUrl] }?.let { return it }
        return withContext(Dispatchers.IO) {
            val (cleanTitle, cleanArtist) = cleanTrackMetadata(track.title, track.artist)
            if (cleanTitle.isBlank()) return@withContext LyricsFetchResult.NotFound

            val query = listOfNotNull(cleanArtist?.takeIf { it.isNotBlank() }, cleanTitle).joinToString(" ")
            val searchUrl = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
                .addQueryParameter("q", query)
                .build()
                .toString()

            if (!cleanArtist.isNullOrBlank()) {
                val getUrl = "https://lrclib.net/api/get".toHttpUrl().newBuilder()
                    .addQueryParameter("track_name", cleanTitle)
                    .addQueryParameter("artist_name", cleanArtist)
                    .apply { track.durationSecs?.takeIf { it > 0 }?.let { addQueryParameter("duration", it.toString()) } }
                    .build()
                    .toString()

                coroutineScope {
                    val getDeferred = async {
                        try {
                            Result.success(parseLrclibGetResponse(fetch(getUrl)))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Result.failure(error)
                        }
                    }
                    val searchDeferred = async {
                        try {
                            Result.success(parseLrclibSearchCandidates(fetch(searchUrl), track.durationSecs))
                        } catch (error: CancellationException) {
                            throw error
                        } catch (error: Exception) {
                            Result.failure(error)
                        }
                    }

                    val getResult = getDeferred.await()
                    val searchResult = searchDeferred.await()
                    val exactMatch = getResult.getOrNull()
                    val searchCandidates = searchResult.getOrNull().orEmpty()

                    if (exactMatch != null) {
                        val combined = combineVersions(listOf(exactMatch) + searchCandidates)
                        val found = LyricsFetchResult.Found(combined)
                        synchronized(cache) { cache[track.originalUrl] = found }
                        return@coroutineScope found
                    }

                    if (searchCandidates.isNotEmpty()) {
                        val combined = combineVersions(searchCandidates)
                        val found = LyricsFetchResult.Found(combined)
                        synchronized(cache) { cache[track.originalUrl] = found }
                        return@coroutineScope found
                    }

                    if (getResult.isFailure && searchResult.isFailure) {
                        return@coroutineScope LyricsFetchResult.Error
                    }
                    synchronized(cache) { cache[track.originalUrl] = LyricsFetchResult.NotFound }
                    return@coroutineScope LyricsFetchResult.NotFound
                }
            } else {
                try {
                    val candidates = parseLrclibSearchCandidates(fetch(searchUrl), track.durationSecs)
                    val result = if (candidates.isNotEmpty()) {
                        LyricsFetchResult.Found(combineVersions(candidates))
                    } else {
                        LyricsFetchResult.NotFound
                    }
                    synchronized(cache) { cache[track.originalUrl] = result }
                    return@withContext result
                } catch (error: CancellationException) {
                    throw error
                } catch (_: ExtractorError) {
                    return@withContext LyricsFetchResult.Error
                } catch (_: Exception) {
                    return@withContext LyricsFetchResult.Error
                }
            }
        }
    }

    private fun combineVersions(versions: List<LyricsData>): LyricsData {
        val primary = versions.first()
        val seen = mutableSetOf(versionKey(primary))
        val extras = mutableListOf<LyricsData>()
        for (candidate in versions.drop(1)) {
            if (extras.size >= 4) break
            if (seen.add(versionKey(candidate))) {
                extras.add(candidate.copy(alternatives = emptyList()))
            }
        }
        return primary.copy(alternatives = extras)
    }

    private fun versionKey(data: LyricsData): Triple<Long?, Int, String?> =
        Triple(data.synced.firstOrNull()?.timeMillis?.div(250L), data.synced.size, data.plain?.take(40))

    internal fun cleanTrackMetadata(title: String, artist: String?): Pair<String, String?> {
        var cleanedTitle = title
            .replace(TRAILING_PIPE_REGEX, "")
            .replace(BRACKET_NOISE_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .trim('-', '–', '—')
            .trim()

        var cleanedArtist = artist
            ?.replace(TOPIC_SUFFIX_REGEX, "")
            ?.replace(MULTI_SPACE_REGEX, " ")
            ?.trim()
            ?.takeIf { it.isNotEmpty() }

        val dashParts = cleanedTitle.split(DASH_SPLIT_REGEX, limit = 2)
        if (dashParts.size == 2) {
            val left = dashParts[0].trim().trimStart('@').trim()
            val right = dashParts[1].trim()
            if (left.isNotEmpty() && right.isNotEmpty()) {
                if (cleanedArtist == null || !cleanedTitle.contains(cleanedArtist, ignoreCase = true) || left.equals(cleanedArtist, ignoreCase = true)) {
                    cleanedArtist = left
                    cleanedTitle = right
                }
            }
        }
        cleanedArtist = cleanedArtist?.trimStart('@')?.trim()?.takeIf { it.isNotEmpty() }

        return cleanedTitle to cleanedArtist
    }

    internal fun parseLrclibGetResponse(raw: String): LyricsData? {
        val obj = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        return parseLyricsObject(obj)
    }

    internal fun parseLrclibSearchResponse(raw: String, targetDurationSecs: Long?): LyricsData? =
        parseLrclibSearchCandidates(raw, targetDurationSecs).firstOrNull()

    internal fun parseLrclibSearchCandidates(raw: String, targetDurationSecs: Long?): List<LyricsData> {
        val array = try {
            json.parseToJsonElement(raw) as? JsonArray
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()
        val candidates = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val data = parseLyricsObject(obj) ?: return@mapNotNull null
            val duration = (obj["duration"] as? JsonPrimitive)?.doubleOrNull?.toLong()
            Triple(data, duration, data.synced.isNotEmpty())
        }
        if (candidates.isEmpty()) return emptyList()

        val durationMatched = if (targetDurationSecs != null && targetDurationSecs > 0) {
            candidates.filter { (_, dur, _) -> dur == null || abs(dur - targetDurationSecs) <= 15L }
                .ifEmpty { candidates }
        } else {
            candidates
        }

        val sorted = durationMatched
            .sortedWith(
                compareByDescending<Triple<LyricsData, Long?, Boolean>> { it.third }
                    .thenBy { (_, dur, _) ->
                        if (targetDurationSecs != null && dur != null) abs(dur - targetDurationSecs) else Long.MAX_VALUE
                    },
            )
            .map { it.first }

        val seen = mutableSetOf<Triple<Long?, Int, String?>>()
        val distinct = mutableListOf<LyricsData>()
        for (item in sorted) {
            if (distinct.size >= 5) break
            if (seen.add(versionKey(item))) {
                distinct.add(item)
            }
        }
        return distinct
    }

    private fun parseLyricsObject(obj: JsonObject): LyricsData? {
        val instrumental = (obj["instrumental"] as? JsonPrimitive)?.booleanOrNull == true
        val syncedRaw = (obj["syncedLyrics"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val plainRaw = (obj["plainLyrics"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
        val synced = syncedRaw?.let(::parseLrc).orEmpty()
        if (synced.isEmpty() && plainRaw == null && !instrumental) return null
        return LyricsData(synced = synced, plain = plainRaw, instrumental = instrumental && synced.isEmpty() && plainRaw == null)
    }

    internal fun parseLrc(raw: String): List<LyricLine> {
        val headerOffsetMs = LRC_OFFSET_REGEX.find(raw)?.groupValues?.getOrNull(1)?.toLongOrNull() ?: 0L
        val lines = mutableListOf<LyricLine>()
        for (rawLine in raw.lineSequence()) {
            val trimmed = rawLine.trim()
            if (trimmed.isEmpty()) continue
            val timestamps = LRC_TIME_REGEX.findAll(trimmed).toList()
            if (timestamps.isEmpty()) continue
            val text = LRC_TIME_REGEX.replace(trimmed, "").trim()
            if (text.isEmpty()) continue
            for (match in timestamps) {
                val mins = match.groupValues[1].toLongOrNull() ?: continue
                val secs = match.groupValues[2].toLongOrNull() ?: continue
                val frac = match.groupValues[3]
                val millisPart = when (frac.length) {
                    0 -> 0L
                    1 -> (frac.toLongOrNull() ?: 0L) * 100L
                    2 -> (frac.toLongOrNull() ?: 0L) * 10L
                    else -> frac.take(3).toLongOrNull() ?: 0L
                }
                val totalMillis = mins * 60_000L + secs * 1000L + millisPart
                val adjustedMillis = (totalMillis - headerOffsetMs).coerceAtLeast(0L)
                lines.add(LyricLine(adjustedMillis, text))
            }
        }
        return lines.sortedBy { it.timeMillis }
    }

    private companion object {
        val LRC_TIME_REGEX = Regex("""\[(\d{1,3}):(\d{2})(?:\.(\d{1,3}))?]""")
        val LRC_OFFSET_REGEX = Regex("""\[offset:\s*([+-]?\d+)\s*]""", RegexOption.IGNORE_CASE)
        val TRAILING_PIPE_REGEX = Regex("""\s*\|.*$""")
        val BRACKET_NOISE_REGEX = Regex(
            """\s*[\(\[]\s*(?:official\s*(?:music\s*)?(?:video|audio|lyric\s*video|visualizer|mv)|lyric\s*video|lyrics?|audio|visualizer|hd|4k|uhd|m/?v|live(?:\s+at\b[^\)\]]*)?|remastered(?:\s+\d{4})?|explicit|clean|feat\.?[^\)\]]*|ft\.?[^\)\]]*)\s*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
        val TOPIC_SUFFIX_REGEX = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)
        val DASH_SPLIT_REGEX = Regex("""\s+[-–—]\s+""")
        val MULTI_SPACE_REGEX = Regex("""\s{2,}""")
    }
}
