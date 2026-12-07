package io.github.stevenzektyramadhan.isle.data.extractor

import io.github.stevenzektyramadhan.isle.model.TrackItem
import kotlin.math.abs
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject

internal object YouTubeSearch {
    private val http: SpotifyHttpClient get() = SharedHttpClient.spotifyHttp
    private val json = Json { ignoreUnknownKeys = true }

    suspend fun searchFirst(query: String): TrackItem? = search(query, limit = 1).firstOrNull()

    suspend fun search(query: String, limit: Int = 10): List<TrackItem> {
        val capped = limit.coerceAtLeast(1)
        val payload = buildJsonObject {
            putJsonObject("context") {
                putJsonObject("client") {
                    put("clientName", "WEB")
                    put("clientVersion", "2.20241120.01.00")
                }
            }
            put("query", query)
            put("params", "EgIQAQ==")
        }.toString()
        val body = http.postJson("https://www.youtube.com/youtubei/v1/search?prettyPrint=false", payload)
        return parseSearchResults(body, capped)
    }

    internal fun parseSearchJson(raw: String): TrackItem? = parseSearchResults(raw, limit = 1).firstOrNull()

    internal fun parseSearchResults(raw: String, limit: Int = 10): List<TrackItem> {
        val root = try {
            json.parseToJsonElement(raw) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return emptyList()
        return extractVideos(root, limit.coerceAtLeast(1))
    }

    internal fun parseFirstVideo(html: String): TrackItem? {
        val marker = "var ytInitialData = "
        val start = html.indexOf(marker)
        if (start == -1) return null
        val jsonStart = start + marker.length
        val end = html.indexOf(";</script>", jsonStart)
        if (end == -1) return null
        val root = try {
            json.parseToJsonElement(html.substring(jsonStart, end)) as? JsonObject
        } catch (_: IllegalArgumentException) {
            null
        } ?: return null
        return extractVideos(root, 1).firstOrNull()
    }

    private fun extractVideos(root: JsonObject, limit: Int): List<TrackItem> {
        val sections = root
            .obj("contents")
            ?.obj("twoColumnSearchResultsRenderer")
            ?.obj("primaryContents")
            ?.obj("sectionListRenderer")
            ?.arr("contents")
            ?: return emptyList()

        val results = mutableListOf<TrackItem>()
        val seenIds = mutableSetOf<String>()
        for (section in sections) {
            val items = (section as? JsonObject)
                ?.obj("itemSectionRenderer")
                ?.arr("contents")
                ?: continue
            for (item in items) {
                val video = (item as? JsonObject)?.obj("videoRenderer") ?: continue
                if (isLive(video)) continue
                val id = video.str("videoId")?.takeIf { it.isNotEmpty() } ?: continue
                if (!seenIds.add(id)) continue
                val title = extractText(video.obj("title")) ?: continue
                val artist = extractText(video.obj("ownerText"))
                    ?: extractText(video.obj("longBylineText"))
                val durationSecs = parseDurationSecs(extractText(video.obj("lengthText"))) ?: continue
                val artworkUrl = extractThumbnailUrl(video.obj("thumbnail")?.arr("thumbnails"))
                results.add(
                    TrackItem(
                        id = id,
                        title = title,
                        artist = artist,
                        originalUrl = "https://www.youtube.com/watch?v=$id",
                        durationSecs = durationSecs,
                        artworkUrl = artworkUrl,
                    ),
                )
                if (results.size >= limit) return results
            }
        }
        return results
    }

    private fun extractThumbnailUrl(thumbnails: JsonArray?): String? {
        if (thumbnails == null || thumbnails.isEmpty()) return null
        val candidates = thumbnails.mapNotNull { element ->
            val obj = element as? JsonObject ?: return@mapNotNull null
            val url = obj.str("url")?.trim()?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
                ?: return@mapNotNull null
            val width = (obj["width"] as? JsonPrimitive)?.intOrNull
            url to width
        }
        if (candidates.isEmpty()) return null
        return candidates
            .filter { it.second != null }
            .minByOrNull { abs((it.second ?: 480) - 480) }
            ?.first
            ?: candidates.last().first
    }

    private fun isLive(video: JsonObject): Boolean {
        val badges = video.arr("badges") ?: return false
        return badges.any { badge ->
            val style = (badge as? JsonObject)
                ?.obj("metadataBadgeRenderer")
                ?.str("style")
            style?.contains("LIVE", ignoreCase = true) == true
        }
    }

    private fun extractText(obj: JsonObject?): String? {
        if (obj == null) return null
        obj.str("simpleText")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
        val runs = obj.arr("runs") ?: return null
        val joined = runs.mapNotNull { (it as? JsonObject)?.str("text") }.joinToString("").trim()
        return joined.takeIf { it.isNotEmpty() }
    }

    internal fun parseDurationSecs(text: String?): Long? {
        if (text.isNullOrBlank()) return null
        val parts = text.trim().split(':').map { it.toLongOrNull() ?: return null }
        return when (parts.size) {
            2 -> parts[0] * 60 + parts[1]
            3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
            else -> null
        }
    }

    private fun JsonObject.obj(key: String): JsonObject? = get(key) as? JsonObject
    private fun JsonObject.arr(key: String): JsonArray? = get(key) as? JsonArray
    private fun JsonObject.str(key: String): String? =
        (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
}
