package io.github.stevenzektyramadhan.isle.domain

import java.net.URI

object SharedInput {
    private const val SEND_ACTION = "android.intent.action.SEND"

    fun coldStart(action: String?, type: String?, text: String?, recreated: Boolean): String? =
        if (recreated || action != SEND_ACTION || type != "text/plain") null else extract(text)

    fun warmDelivery(action: String?, type: String?, text: String?): String? =
        if (action == SEND_ACTION && type == "text/plain") extract(text) else null

    fun extract(text: String?): String? {
        if (text.isNullOrBlank()) return null
        val candidates = Regex("(?i)(?:https?://[^\\s<>\\\"']+|spotify:(?:track|album|playlist|artist|episode|show):[a-z0-9]+)")
            .findAll(text)
            .map { it.value.trimEnd('.', ',', ';', ')', ']', '}') }
            .filter(::isSupportedLink)
            .distinct()
            .take(2)
            .toList()
        return candidates.singleOrNull()
    }

    private fun isSupportedLink(value: String): Boolean = value.startsWith("spotify:", ignoreCase = true) || try {
        val uri = URI(value)
        (uri.scheme.equals("http", ignoreCase = true) || uri.scheme.equals("https", ignoreCase = true)) && !uri.host.isNullOrBlank()
    } catch (_: Exception) {
        false
    }
}
