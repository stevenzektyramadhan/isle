package io.github.stevenzektyramadhan.isle.data.extractor

import io.github.stevenzektyramadhan.isle.model.AudioQuality
import io.github.stevenzektyramadhan.isle.model.StreamInfo
import io.github.stevenzektyramadhan.isle.model.TrackItem
import java.io.IOException
import java.net.Proxy
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okio.Buffer
import org.schabi.newpipe.extractor.Image
import org.schabi.newpipe.extractor.InfoItem
import org.schabi.newpipe.extractor.MediaFormat
import org.schabi.newpipe.extractor.NewPipe
import org.schabi.newpipe.extractor.ServiceList
import org.schabi.newpipe.extractor.downloader.Downloader
import org.schabi.newpipe.extractor.downloader.Request
import org.schabi.newpipe.extractor.downloader.Response
import org.schabi.newpipe.extractor.playlist.PlaylistInfo
import org.schabi.newpipe.extractor.stream.AudioStream
import org.schabi.newpipe.extractor.stream.DeliveryMethod
import org.schabi.newpipe.extractor.stream.StreamInfo as NewPipeStreamInfo
import org.schabi.newpipe.extractor.stream.StreamInfoItem
import org.schabi.newpipe.extractor.stream.StreamType

internal object NewPipeResolver {
    private const val STREAM_CACHE_TTL_MS = 30_000L
    private const val RELATED_CACHE_MAX_ENTRIES = 16
    private const val MAX_PLAYLIST_PAGES = 5

    private data class CachedStream(val url: String, val quality: AudioQuality, val stream: StreamInfo, val cachedAtMs: Long)

    private val lock = Any()
    private var cached: CachedStream? = null
    private val relatedCache = object : LinkedHashMap<String, List<TrackItem>>(RELATED_CACHE_MAX_ENTRIES + 1, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<TrackItem>>?): Boolean =
            size > RELATED_CACHE_MAX_ENTRIES
    }

    private val initialized by lazy {
        NewPipe.init(NewPipeDownloader())
    }

    suspend fun resolve(url: String, quality: AudioQuality = AudioQuality.HIGH): StreamInfo? {
        takeCachedStream(url, quality)?.let { return it }
        return runInterruptible(Dispatchers.IO) {
            initialized
            val info = NewPipeStreamInfo.getInfo(url)
            val canonicalUrl = info.url?.takeIf { it.isNotBlank() } ?: url
            cacheRelated(canonicalUrl, url, info.relatedItems)
            selectAudioStream(info.audioStreams, quality)
                ?.let { StreamInfo(it.content, null) }
        }
    }

    suspend fun resolveTrack(url: String, quality: AudioQuality = AudioQuality.HIGH): TrackItem? = runInterruptible(Dispatchers.IO) {
        initialized
        val info = NewPipeStreamInfo.getInfo(url)
        if (info.streamType == StreamType.LIVE_STREAM || info.streamType == StreamType.AUDIO_LIVE_STREAM) return@runInterruptible null
        val id = info.id?.takeIf { it.isNotBlank() } ?: return@runInterruptible null
        val title = info.name?.takeIf { it.isNotBlank() } ?: return@runInterruptible null
        val canonicalUrl = info.url?.takeIf { it.isNotBlank() } ?: url
        cacheRelated(canonicalUrl, url, info.relatedItems)
        selectAudioStream(info.audioStreams, quality)?.let { audio ->
            synchronized(lock) {
                cached = CachedStream(canonicalUrl, quality, StreamInfo(audio.content, null), System.nanoTime() / 1_000_000)
            }
        }
        TrackItem(
            id = id,
            title = title,
            artist = info.uploaderName?.takeIf { it.isNotBlank() },
            originalUrl = canonicalUrl,
            durationSecs = info.duration.takeIf { it > 0 },
            artworkUrl = selectThumbnailUrl(info.thumbnails),
        )
    }

    suspend fun fetchRelated(url: String): List<TrackItem> {
        synchronized(relatedCache) { relatedCache[url] }?.let { return it }
        return runInterruptible(Dispatchers.IO) {
            synchronized(relatedCache) { relatedCache[url] }?.let { return@runInterruptible it }
            initialized
            val info = NewPipeStreamInfo.getInfo(url)
            val canonicalUrl = info.url?.takeIf { it.isNotBlank() } ?: url
            cacheRelated(canonicalUrl, url, info.relatedItems)
        }
    }

    suspend fun resolvePlaylist(url: String, limit: Int = 200): List<TrackItem> = runInterruptible(Dispatchers.IO) {
        val capped = limit.coerceAtLeast(1)
        initialized
        val info = PlaylistInfo.getInfo(url)
        val results = mutableListOf<TrackItem>()
        val seenIds = mutableSetOf<String>()
        fun append(items: List<StreamInfoItem>) {
            for (track in mapStreamItems(items)) {
                if (results.size >= capped) break
                if (seenIds.add(track.id)) results.add(track)
            }
        }
        append(info.relatedItems)
        var nextPage = if (results.size < capped && info.hasNextPage()) info.nextPage else null
        var pages = 0
        while (nextPage != null && results.size < capped && pages < MAX_PLAYLIST_PAGES) {
            pages++
            val page = PlaylistInfo.getMoreItems(ServiceList.YouTube, url, nextPage)
            append(page.items)
            nextPage = if (results.size < capped && page.hasNextPage()) page.nextPage else null
        }
        results
    }

    private fun cacheRelated(canonicalUrl: String, requestedUrl: String, items: List<InfoItem>): List<TrackItem> {
        val mapped = mapStreamItems(items)
        if (mapped.isNotEmpty()) {
            synchronized(relatedCache) {
                relatedCache[canonicalUrl] = mapped
                if (requestedUrl != canonicalUrl) {
                    relatedCache[requestedUrl] = mapped
                }
            }
        }
        return mapped
    }

    private fun mapStreamItems(items: List<InfoItem>): List<TrackItem> = items.mapNotNull { raw ->
        val item = raw as? StreamInfoItem ?: return@mapNotNull null
        if (item.streamType == StreamType.LIVE_STREAM || item.streamType == StreamType.AUDIO_LIVE_STREAM) return@mapNotNull null
        val itemUrl = item.url?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val id = extractYoutubeVideoId(itemUrl) ?: return@mapNotNull null
        val title = item.name?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        TrackItem(
            id = id,
            title = title,
            artist = item.uploaderName?.takeIf { it.isNotBlank() },
            originalUrl = itemUrl,
            durationSecs = item.duration.takeIf { it > 0 },
            artworkUrl = selectThumbnailUrl(item.thumbnails),
        )
    }

    internal fun extractYoutubeVideoId(rawUrl: String): String? {
        val uri = try { java.net.URI(rawUrl) } catch (_: java.net.URISyntaxException) { return null }
        val host = uri.host?.lowercase(java.util.Locale.ROOT)?.trimEnd('.') ?: return null
        val path = uri.path.orEmpty()
        val candidate = when {
            host == "youtu.be" -> path.trim('/').substringBefore('/')
            host == "youtube.com" || host.endsWith(".youtube.com") -> {
                val queryParam = uri.rawQuery.orEmpty().split('&')
                    .firstOrNull { it.startsWith("v=") }
                    ?.removePrefix("v=")
                    ?.substringBefore('&')
                when {
                    !queryParam.isNullOrBlank() -> queryParam
                    path.startsWith("/shorts/") -> path.removePrefix("/shorts/").substringBefore('/')
                    path.startsWith("/live/") -> path.removePrefix("/live/").substringBefore('/')
                    else -> null
                }
            }
            else -> null
        }
        return candidate?.takeIf { it.matches(YOUTUBE_ID_REGEX) }
    }

    private val YOUTUBE_ID_REGEX = Regex("[A-Za-z0-9_-]{11}")

    private fun selectThumbnailUrl(thumbnails: List<Image>): String? {
        val valid = thumbnails.filter { it.url.startsWith("https://") || it.url.startsWith("http://") }
        if (valid.isEmpty()) return null
        return valid.filter { it.width in 240..720 }
            .minByOrNull { abs(it.width - 480) }
            ?.url
            ?: valid.filter { it.width > 0 }.minByOrNull { abs(it.width - 480) }?.url
            ?: valid.first().url
    }

    private fun takeCachedStream(url: String, quality: AudioQuality): StreamInfo? = synchronized(lock) {
        val entry = cached ?: return@synchronized null
        cached = null
        val ageMs = (System.nanoTime() / 1_000_000) - entry.cachedAtMs
        if (entry.url == url && entry.quality == quality && ageMs in 0..STREAM_CACHE_TTL_MS) entry.stream else null
    }

    internal fun selectAudioStream(streams: List<AudioStream>, quality: AudioQuality = AudioQuality.HIGH): AudioStream? {
        val urlStreams = streams.filter { it.isUrl }
        val progressive = urlStreams.filter { it.deliveryMethod == DeliveryMethod.PROGRESSIVE_HTTP }
        val pool = progressive.ifEmpty { urlStreams }
        return when (quality) {
            AudioQuality.HIGH -> {
                pool.filter { it.format == MediaFormat.M4A || it.format == MediaFormat.MP3 }
                    .maxByOrNull { it.averageBitrate }
                    ?: pool.maxByOrNull { it.averageBitrate }
            }
            AudioQuality.DATA_SAVER -> {
                pool.filter { it.averageBitrate in 32..80 }
                    .maxByOrNull { it.averageBitrate }
                    ?: pool.filter { it.averageBitrate > 0 }.minByOrNull { it.averageBitrate }
                    ?: pool.firstOrNull()
            }
        }
    }
}

internal class NewPipeDownloader(
    private val dns: SpotifyDns = SharedHttpClient.dns,
    builder: OkHttpClient.Builder = SharedHttpClient.newBuilder(),
) : Downloader() {
    private val client = builder.dns(dns).proxy(Proxy.NO_PROXY).followRedirects(false)
        .followSslRedirects(false).retryOnConnectionFailure(false).callTimeout(30, TimeUnit.SECONDS).build()

    override fun execute(request: Request): Response {
        var url = request.url().toHttpUrlOrNull() ?: throw IOException("Invalid URL")
        var method = request.httpMethod()
        var body = request.dataToSend()?.toRequestBody()
            ?: if (method == "POST") ByteArray(0).toRequestBody() else null
        var includeCredentials = true
        repeat(11) { hop ->
            val host = url.host.lowercase().trimEnd('.')
            if (url.username.isNotEmpty() || url.password.isNotEmpty() || host == "localhost" ||
                host.endsWith(".localhost") || host.endsWith(".local") || host.endsWith(".internal")) throw IOException("Unsafe address")
            if (host.contains(':') || host.all { it.isDigit() || it == '.' }) dns.lookup(host)
            val builder = okhttp3.Request.Builder().url(url)
            request.headers().forEach { (name, values) ->
                if (includeCredentials || !name.equals("Authorization", true) && !name.equals("Cookie", true) && !name.equals("Proxy-Authorization", true)) {
                    values.forEach { builder.addHeader(name, it) }
                }
            }
            client.newCall(builder.method(method, body).build()).execute().use { response ->
                if (response.code in listOf(301, 302, 303, 307, 308)) {
                    if (hop == 10) throw IOException("Too many redirects")
                    val next = response.header("Location")?.let(url::resolve) ?: throw IOException("Invalid redirect")
                    if (url.scheme == "https" && next.scheme != "https") throw IOException("Unsafe redirect")
                    if (url.scheme != next.scheme || url.host != next.host || url.port != next.port) includeCredentials = false
                    if (response.code == 303 && method != "HEAD" || response.code in listOf(301, 302) && method == "POST") {
                        method = "GET"
                        body = null
                    }
                    url = next
                } else {
                    val source = response.body.source()
                    val buffer = Buffer()
                    val limit = 2L * 1024 * 1024
                    while (buffer.size <= limit && source.read(buffer, minOf(8192, limit + 1 - buffer.size)) != -1L) { }
                    if (buffer.size > limit) throw IOException("Response too large")
                    val charset = response.body.contentType()?.charset(Charsets.UTF_8) ?: Charsets.UTF_8
                    return Response(response.code, response.message, response.headers.toMultimap(), buffer.readString(charset), url.toString())
                }
            }
        }
        throw IOException("Too many redirects")
    }
}
