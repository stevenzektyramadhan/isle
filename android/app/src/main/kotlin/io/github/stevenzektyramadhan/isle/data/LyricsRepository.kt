package io.github.stevenzektyramadhan.isle.data

import io.github.stevenzektyramadhan.isle.data.extractor.SharedHttpClient
import io.github.stevenzektyramadhan.isle.domain.ExtractorError
import io.github.stevenzektyramadhan.isle.model.TrackItem
import java.text.Normalizer
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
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

    private data class CleanedMetadata(
        val title: String,
        val artist: String?,
        val artistFromTitle: Boolean,
    )

    private data class SearchCandidate(
        val data: LyricsData,
        val duration: Long?,
        val durationDiff: Long?,
        val hasTrackMetadata: Boolean,
        val titleScore: Int,
        val artistScore: Int?,
    )

    suspend fun fetchLyrics(track: TrackItem): LyricsFetchResult {
        synchronized(cache) { cache[track.originalUrl] }?.let { return it }
        return withContext(Dispatchers.IO) {
            val meta = extractTrackMetadata(track.title, track.artist)
            val cleanTitle = meta.title
            val cleanArtist = meta.artist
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
                            Result.success(
                                parseLrclibSearchCandidates(
                                    raw = fetch(searchUrl),
                                    targetDurationSecs = track.durationSecs,
                                    targetTitle = cleanTitle,
                                    targetArtist = cleanArtist,
                                ),
                            )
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

                    val targetDuration = track.durationSecs?.takeIf { it > 0 }
                    if (!meta.artistFromTitle && targetDuration != null && (cleanTitle.length >= 5 || cleanTitle.contains(' '))) {
                        val titleSearchUrl = "https://lrclib.net/api/search".toHttpUrl().newBuilder()
                            .addQueryParameter("q", cleanTitle)
                            .build()
                            .toString()
                        val fallbackCandidates = try {
                            parseLrclibSearchCandidates(
                                raw = fetch(titleSearchUrl),
                                targetDurationSecs = targetDuration,
                                targetTitle = cleanTitle,
                                targetArtist = null,
                                strictDurationOnly = true,
                            )
                        } catch (error: CancellationException) {
                            throw error
                        } catch (_: Exception) {
                            emptyList()
                        }
                        if (fallbackCandidates.isNotEmpty()) {
                            val combined = combineVersions(fallbackCandidates)
                            val found = LyricsFetchResult.Found(combined)
                            synchronized(cache) { cache[track.originalUrl] = found }
                            return@coroutineScope found
                        }
                    }

                    synchronized(cache) { cache[track.originalUrl] = LyricsFetchResult.NotFound }
                    return@coroutineScope LyricsFetchResult.NotFound
                }
            } else {
                try {
                    val candidates = parseLrclibSearchCandidates(
                        raw = fetch(searchUrl),
                        targetDurationSecs = track.durationSecs,
                        targetTitle = cleanTitle,
                        targetArtist = null,
                    )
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

    internal fun cleanTrackMetadata(title: String, artist: String?): Pair<String, String?> =
        extractTrackMetadata(title, artist).let { it.title to it.artist }

    private fun extractTrackMetadata(title: String, artist: String?): CleanedMetadata {
        var cleanedTitle = title
            .replace(TRAILING_PIPE_REGEX, "")
            .replace(TRAILING_SLASH_REGEX, "")
            .replace(BRACKET_NOISE_REGEX, "")
            .replace(MULTI_SPACE_REGEX, " ")
            .trim()
            .trim('-', '–', '—')
            .trim()

        var cleanedArtist = artist
            ?.replace(TOPIC_SUFFIX_REGEX, "")
            ?.replace(OFFICIAL_SUFFIX_REGEX, "")
            ?.replace(MULTI_SPACE_REGEX, " ")
            ?.trim()
            ?.let { if (it.length >= 7 && it.endsWith("VEVO", ignoreCase = true)) it.dropLast(4).trim() else it }
            ?.takeIf { it.isNotEmpty() }

        var artistFromTitle = false
        val dashParts = cleanedTitle.split(DASH_SPLIT_REGEX, limit = 2)
        if (dashParts.size == 2) {
            val left = dashParts[0].trim().trimStart('@').trim()
            val right = dashParts[1].trim()
            if (left.isNotEmpty() && right.isNotEmpty()) {
                val normArtist = cleanedArtist?.let(::normalizeForMatch)
                val normLeft = normalizeForMatch(left)
                val normRight = normalizeForMatch(right)
                val rightMatchesArtist = normArtist != null &&
                    (normRight == normArtist || (normRight.length >= 3 && normArtist.contains(normRight) && (normLeft.isEmpty() || !normArtist.contains(normLeft))))
                if (rightMatchesArtist && normLeft != normArtist) {
                    cleanedTitle = left
                    artistFromTitle = true
                } else if (cleanedArtist == null || !cleanedTitle.contains(cleanedArtist, ignoreCase = true) || left.equals(cleanedArtist, ignoreCase = true)) {
                    cleanedArtist = left
                    cleanedTitle = right
                    artistFromTitle = true
                }
            }
        }
        val withoutFeat = cleanedTitle.replace(TRAILING_FEAT_REGEX, "").trim()
        if (withoutFeat.isNotEmpty()) cleanedTitle = withoutFeat
        cleanedArtist = cleanedArtist?.trimStart('@')?.trim()?.takeIf { it.isNotEmpty() }

        return CleanedMetadata(cleanedTitle, cleanedArtist, artistFromTitle)
    }

    internal fun normalizeForMatch(raw: String): String =
        Normalizer.normalize(raw, Normalizer.Form.NFKD)
            .replace(DIACRITICS_REGEX, "")
            .lowercase(Locale.ROOT)
            .replace(BRACKET_NOISE_REGEX, " ")
            .replace(TRAILING_FEAT_REGEX, " ")
            .replace(NON_ALNUM_REGEX, " ")
            .trim()

    internal fun titleSimilarity(target: String, candidate: String): Int {
        val normTarget = normalizeForMatch(target)
        if (normTarget.isEmpty()) return 0
        val normCandidate = normalizeForMatch(candidate)
        val normStrippedCandidate = normalizeForMatch(candidate.replace(CANDIDATE_EDITION_SUFFIX_REGEX, "").trim())
        return max(
            scoreNormalizedTitle(normTarget, normCandidate),
            scoreNormalizedTitle(normTarget, normStrippedCandidate),
        )
    }

    private fun scoreNormalizedTitle(target: String, candidate: String): Int {
        if (target.isEmpty() || candidate.isEmpty()) return 0
        if (target == candidate) return 100
        val shorter = if (target.length <= candidate.length) target else candidate
        val longer = if (target.length <= candidate.length) candidate else target
        val wholeWordContained = " $longer ".contains(" $shorter ")
        val proportionalSubstring = shorter.length >= 4 &&
            shorter.length.toDouble() / longer.length >= 0.5 &&
            longer.contains(shorter)
        if (wholeWordContained || proportionalSubstring) return 80

        val targetTokens = target.split(' ').toSet()
        val candidateTokens = candidate.split(' ').toSet()
        val overlap = targetTokens.intersect(candidateTokens).size
        if (overlap == 0) return 0
        val f1 = (2.0 * overlap) / (targetTokens.size + candidateTokens.size)
        return (f1 * 100.0).toInt()
    }

    internal fun artistSimilarity(target: String, candidate: String): Int {
        val normTarget = normalizeForMatch(target)
        val normCandidate = normalizeForMatch(candidate)
        if (normTarget.isEmpty() || normCandidate.isEmpty()) return 0
        if (normTarget == normCandidate) return 100
        val shorter = if (normTarget.length <= normCandidate.length) normTarget else normCandidate
        val longer = if (normTarget.length <= normCandidate.length) normCandidate else normTarget
        if (shorter.length >= 3 && longer.contains(shorter)) return 85

        val targetTokens = normTarget.split(' ').toSet()
        val candidateTokens = normCandidate.split(' ').toSet()
        val overlap = targetTokens.intersect(candidateTokens).size
        val ratio = overlap.toDouble() / min(targetTokens.size, candidateTokens.size)
        return if (ratio >= 0.5) (ratio * 80.0).toInt() else 0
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

    internal fun parseLrclibSearchCandidates(
        raw: String,
        targetDurationSecs: Long?,
        targetTitle: String? = null,
        targetArtist: String? = null,
        strictDurationOnly: Boolean = false,
    ): List<LyricsData> {
        val array = try {
            json.parseToJsonElement(raw) as? JsonArray
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()

        val hasTargetDuration = targetDurationSecs != null && targetDurationSecs > 0
        val candidates = array.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val data = parseLyricsObject(obj) ?: return@mapNotNull null
            val duration = (obj["duration"] as? JsonPrimitive)?.doubleOrNull?.toLong()
            val durationDiff = if (hasTargetDuration && duration != null) abs(duration - targetDurationSecs!!) else null
            val candTrack = ((obj["trackName"] ?: obj["name"]) as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }
            val candArtist = (obj["artistName"] as? JsonPrimitive)?.contentOrNull?.takeIf { it.isNotBlank() }

            if (targetTitle != null && candTrack != null) {
                val minTitleScore = if (strictDurationOnly) 80 else 50
                var titleScore = titleSimilarity(targetTitle, candTrack)
                var artistScore = if (!targetArtist.isNullOrBlank() && candArtist != null) {
                    artistSimilarity(targetArtist, candArtist)
                } else {
                    null
                }

                if (titleScore < minTitleScore || (artistScore != null && artistScore < 50)) {
                    if (!targetArtist.isNullOrBlank() && candArtist != null) {
                        val swappedTitle = titleSimilarity(targetArtist, candTrack)
                        val swappedArtist = titleSimilarity(targetTitle, candArtist)
                        if (swappedTitle >= 60 && swappedArtist >= 60) {
                            titleScore = swappedTitle
                            artistScore = swappedArtist
                        } else {
                            return@mapNotNull null
                        }
                    } else {
                        return@mapNotNull null
                    }
                }

                if (strictDurationOnly && hasTargetDuration && (durationDiff == null || durationDiff > 15L)) {
                    return@mapNotNull null
                }

                if (!strictDurationOnly && durationDiff != null && durationDiff > 45L) {
                    val exactMatch = titleScore == 100 &&
                        (targetArtist.isNullOrBlank() || candArtist == null || (artistScore ?: 0) >= 85)
                    if (!exactMatch) return@mapNotNull null
                }

                SearchCandidate(
                    data = data,
                    duration = duration,
                    durationDiff = durationDiff,
                    hasTrackMetadata = true,
                    titleScore = titleScore,
                    artistScore = artistScore,
                )
            } else {
                SearchCandidate(
                    data = data,
                    duration = duration,
                    durationDiff = durationDiff,
                    hasTrackMetadata = false,
                    titleScore = 0,
                    artistScore = null,
                )
            }
        }
        if (candidates.isEmpty()) return emptyList()

        val anyMetadataChecked = targetTitle != null && candidates.any { it.hasTrackMetadata }
        val pool = if (hasTargetDuration && !anyMetadataChecked) {
            candidates.filter { it.durationDiff == null || it.durationDiff <= 15L }.ifEmpty { candidates }
        } else {
            candidates
        }

        val sorted = pool
            .sortedWith(
                compareByDescending<SearchCandidate> { candidate ->
                    if (!candidate.hasTrackMetadata || targetTitle == null) {
                        2
                    } else if (candidate.titleScore >= 90 && (candidate.artistScore == null || candidate.artistScore >= 80)) {
                        2
                    } else {
                        1
                    }
                }
                    .thenByDescending { it.durationDiff == null || it.durationDiff <= 15L }
                    .thenByDescending { it.data.synced.isNotEmpty() }
                    .thenByDescending { it.titleScore + (it.artistScore ?: 0) }
                    .thenBy { it.durationDiff ?: Long.MAX_VALUE },
            )
            .map { it.data }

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
        val TRAILING_SLASH_REGEX = Regex("""\s+//.*$""")
        val BRACKET_NOISE_REGEX = Regex(
            """\s*[\(\[]\s*(?:official(?:\s+(?:(?:music|album)\s*)?(?:video|audio|lyric\s*video|visualizer|mv|clip))?|music\s*video|lyrics?\s*video|(?:[a-z0-9]+\s+)?lirik(?:\s+(?:lagu|video|terjemahan))?(?:\s*(?:&|dan|\+)\s*terjemahan(?:\s+indonesia)?)?|terjemahan(?:\s+indonesia)?|indo(?:nesia)?\s+sub|sub\s+indo|color\s+coded[^\)\]]*|(?:with|w/)\s+lyrics|lyrics?|audio|visualizer|hd|4k|uhd|m/?v|karaoke|cover(?:\s+by[^\)\]]*)?|slowed(?:\s*(?:\+|&|and)\s*reverb)?|sped\s*up|speed\s*up|nightcore|8d(?:\s+audio)?|bass\s*boosted|acoustic(?:\s+version)?|ost[^\)\]]*|full\s*(?:album|song|audio|version)?|live(?:\s+at\b[^\)\]]*)?|remastered(?:\s+\d{4})?|explicit|clean|prod\.?[^\)\]]*|feat\.?[^\)\]]*|ft\.?[^\)\]]*)\s*[\)\]]""",
            RegexOption.IGNORE_CASE,
        )
        val TRAILING_FEAT_REGEX = Regex("""\s+(?:feat\.?|ft\.?)\s+.+$""", RegexOption.IGNORE_CASE)
        val TOPIC_SUFFIX_REGEX = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)
        val OFFICIAL_SUFFIX_REGEX = Regex("""\s+official(?:\s+(?:channel|music))?$""", RegexOption.IGNORE_CASE)
        val CANDIDATE_EDITION_SUFFIX_REGEX = Regex("""\s*[-–—]\s*(?:remastered(?:\s+\d{4})?|radio\s+edit|live(?:\s+.*)?|acoustic(?:\s+version)?)$""", RegexOption.IGNORE_CASE)
        val DASH_SPLIT_REGEX = Regex("""\s+[-–—~]\s+""")
        val MULTI_SPACE_REGEX = Regex("""\s{2,}""")
        val DIACRITICS_REGEX = Regex("""\p{Mn}+""")
        val NON_ALNUM_REGEX = Regex("""[^\p{L}\p{N}]+""")
    }
}
