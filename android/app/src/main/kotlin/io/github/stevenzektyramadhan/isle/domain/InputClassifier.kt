package io.github.stevenzektyramadhan.isle.domain

import java.net.InetAddress
import java.net.URI
import java.util.Locale

sealed interface InputKind {
    data class SearchQuery(val value: String) : InputKind
    data class DirectUrl(val value: String) : InputKind
    data class YouTubePlaylist(val value: String) : InputKind
    data class SpotifyUrl(val value: String) : InputKind
}

sealed class ExtractorError(message: String, val diagnosticName: String) : Exception(message) {
    data object EmptyInput : ExtractorError("Input is empty", "EmptyInput")
    data object PrivateNetwork : ExtractorError("Private network addresses are not allowed", "PrivateNetwork")
    data object MissingBinary : ExtractorError("yt-dlp is unavailable", "MissingBinary")
    data object Timeout : ExtractorError("Request timed out", "Timeout")
    data object NoResults : ExtractorError("No tracks found", "NoResults")
    data object Unsupported : ExtractorError("This input is not supported yet", "Unsupported")
    data object Failed : ExtractorError("Extraction failed", "Failed")
    data object ContentUnavailable : ExtractorError("This video is unavailable on YouTube", "ContentUnavailable")
    data object BotBlocked : ExtractorError("YouTube temporarily blocked this network", "BotBlocked")
}

object InputClassifier {
    @Volatile
    var lastPrivateDetail: String? = null
        private set

    fun validateStreamUrl(raw: String, resolve: (String) -> List<InetAddress> = { host ->
        try { InetAddress.getAllByName(host).toList() } catch (_: java.net.UnknownHostException) { emptyList() }
    }) {
        lastPrivateDetail = null
        val uri = try { URI(raw) } catch (_: java.net.URISyntaxException) { throw ExtractorError.Failed }
        if (uri.scheme?.lowercase() !in listOf("http", "https") || uri.host == null) throw ExtractorError.Failed
        validateHost(uri.host.trim('[', ']'), resolve, requireResolved = true)
    }

    fun classify(raw: String, resolve: (String) -> List<InetAddress> = { host ->
        try { InetAddress.getAllByName(host).toList() } catch (_: java.net.UnknownHostException) { emptyList() }
    }): InputKind {
        lastPrivateDetail = null
        val input = raw.trim()
        if (input.isEmpty()) throw ExtractorError.EmptyInput
        if (!input.startsWith("http://") && !input.startsWith("https://") && !input.startsWith("spotify:")) return InputKind.SearchQuery(input)
        if (!input.startsWith("spotify:")) {
            val uri = try { URI(input) } catch (_: Exception) { null } ?: throw ExtractorError.Unsupported
            val authority = uri.authority
            if (authority.isNullOrBlank()) throw ExtractorError.Unsupported
            val host = uri.host?.trim('[', ']')?.takeIf { it.isNotEmpty() } ?: run {
                lastPrivateDetail = "empty_host"
                throw ExtractorError.PrivateNetwork
            }
            validateHost(host, resolve)
        }
        return when {
            input.contains("open.spotify.com") || input.startsWith("spotify:") -> InputKind.SpotifyUrl(input)
            input.contains("list=") || input.contains("/playlist") -> InputKind.YouTubePlaylist(input)
            else -> InputKind.DirectUrl(input)
        }
    }

    private fun validateHost(host: String, resolve: (String) -> List<InetAddress>, requireResolved: Boolean = false) {
        val domain = host.lowercase().trimEnd('.')
        val hostLabel = if (domain.endsWith(".googlevideo.com")) "*.googlevideo.com" else domain.takeLast(32)
        if (domain == "localhost" || domain.endsWith(".localhost") || domain.endsWith(".local") || domain.endsWith(".internal")) {
            lastPrivateDetail = "$hostLabel:local_domain"
            throw ExtractorError.PrivateNetwork
        }
        val addresses = resolve(host)
        if (requireResolved && addresses.isEmpty()) {
            lastPrivateDetail = "$hostLabel:unresolved:0/0"
            throw ExtractorError.PrivateNetwork
        }
        val nonUlaBad = addresses.filter(::nonUlaPrivateAddress)
        if (nonUlaBad.isNotEmpty()) {
            val first = nonUlaBad.first()
            lastPrivateDetail = "$hostLabel:${privateReason(first)}(${ipPrefix(first)}):${nonUlaBad.size}/${addresses.size}"
            throw ExtractorError.PrivateNetwork
        }
        val ulaBad = addresses.filter(::isIpv6Ula)
        if (addresses.isNotEmpty() && ulaBad.size == addresses.size) {
            val first = ulaBad.first()
            lastPrivateDetail = "$hostLabel:ula_v6(${ipPrefix(first)}):${ulaBad.size}/${addresses.size}"
            throw ExtractorError.PrivateNetwork
        }
    }

    internal fun nonUlaPrivateAddress(address: InetAddress): Boolean {
        val bytes = address.address.map { it.toInt() and 255 }
        if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress || address.isSiteLocalAddress) return true
        return bytes.size == 4 && ((bytes[0] == 100 && bytes[1] in 64..127) || bytes.all { it == 255 })
    }

    internal fun isIpv6Ula(address: InetAddress): Boolean {
        val bytes = address.address.map { it.toInt() and 255 }
        return bytes.size == 16 && (bytes[0] and 0xfe == 0xfc)
    }

    private fun privateReason(address: InetAddress): String {
        val bytes = address.address.map { it.toInt() and 255 }
        return when {
            address.isAnyLocalAddress -> "any_local"
            address.isLoopbackAddress -> "loopback"
            address.isLinkLocalAddress -> "link_local"
            address.isSiteLocalAddress -> "site_local"
            bytes.size == 4 && bytes[0] == 100 && bytes[1] in 64..127 -> "cgnat"
            bytes.size == 4 -> "broadcast"
            else -> "ula_v6"
        }
    }

    private fun ipPrefix(address: InetAddress): String {
        val bytes = address.address.map { it.toInt() and 255 }
        return if (bytes.size == 4) "${bytes[0]}.${bytes[1]}"
        else String.format(Locale.ROOT, "%02x%02x:%02x%02x", bytes[0], bytes[1], bytes[2], bytes[3])
    }
}

fun canonicalTitle(title: String): String = title.substringBefore('(').substringBefore('[')
    .map { if (it.isLetterOrDigit()) it.lowercaseChar() else ' ' }.joinToString("").trim().split(Regex("\\s+")).joinToString(" ")
