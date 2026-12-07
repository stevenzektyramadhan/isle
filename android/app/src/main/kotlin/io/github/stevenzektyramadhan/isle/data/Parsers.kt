package io.github.stevenzektyramadhan.isle.data

import io.github.stevenzektyramadhan.isle.model.StreamInfo
import io.github.stevenzektyramadhan.isle.model.TrackItem
import kotlinx.serialization.json.*

fun parseMetadataLine(line: String): TrackItem? = parseMetadataLine(line, "url")

fun parseMetadataLine(line: String, urlField: String): TrackItem? {
    val obj = try { Json.parseToJsonElement(line) as? JsonObject } catch (_: IllegalArgumentException) { null } ?: return null
    fun text(key: String): String? = (obj[key] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.trim()?.takeUnless { it.isEmpty() || it == "NA" }
    val id = text("id") ?: return null
    val title = text("title") ?: return null
    val url = text(urlField) ?: return null
    val duration = (obj["duration"] as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull()?.takeIf { it.isFinite() && it >= 0 }?.toLong()
    val artwork = text("thumbnail")?.takeIf { it.startsWith("https://") || it.startsWith("http://") }
    return TrackItem(id, title, text("uploader"), url, duration, artwork)
}

fun parseFlatPlaylistLine(line: String): TrackItem? = parseMetadataLine(line)?.copy(artist = null, durationSecs = null)

fun parseStreamJson(raw: String): StreamInfo? {
    for (line in raw.lineSequence().map(String::trim).filter { it.startsWith("{") }) {
        val obj = try { Json.parseToJsonElement(line) as? JsonObject } catch (_: IllegalArgumentException) { null } ?: continue
        val url = (obj["url"] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull?.takeIf(String::isNotBlank) ?: continue
        val headers = obj["http_headers"] as? JsonObject
        val agent = ((headers?.get("User-Agent") ?: headers?.get("user-agent")) as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
        return StreamInfo(url, agent)
    }
    return raw.lineSequence().map(String::trim).firstOrNull { it.startsWith("https://") || it.startsWith("http://") }?.let { StreamInfo(it, null) }
}
