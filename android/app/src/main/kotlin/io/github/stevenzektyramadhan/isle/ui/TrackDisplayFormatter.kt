package io.github.stevenzektyramadhan.isle.ui

private val NOISE_TAG_BODY = listOf(
    """official(?:\s+(?:music|lyric|lyrics|audio|hd|4k|uhd|live))?\s+(?:video|audio|visualizer|m/?v|clip|track)""",
    """(?:music|lyric|lyrics)\s*video""",
    """lyrics?""",
    """audio(?:\s+only)?""",
    """visualizer""",
    """studio\s+session""",
    """official""",
    """m/?v""",
    """hd|4k|uhd|hq""",
    """remastered(?:\s+\d{4})?""",
).joinToString("|")

private val BRACKETED_NOISE_REGEX = Regex(
    """\s*(?:\(\s*(?:$NOISE_TAG_BODY)\s*\)|\[\s*(?:$NOISE_TAG_BODY)\s*\]|【\s*(?:$NOISE_TAG_BODY)\s*】)""",
    RegexOption.IGNORE_CASE,
)

private val TRAILING_PIPE_NOISE_REGEX = Regex(
    """\s*\|\s*(?:$NOISE_TAG_BODY)\s*$""",
    RegexOption.IGNORE_CASE,
)

private val MULTI_SPACE_REGEX = Regex("""\s{2,}""")
private val DANGLING_SUFFIX_REGEX = Regex("""[\s\-–—|]+$""")
private val TOPIC_SUFFIX_REGEX = Regex("""\s*-\s*Topic$""", RegexOption.IGNORE_CASE)

/**
 * Cleans common video/upload noise from a track title for display purposes only,
 * leaving the underlying `TrackItem` data untouched.
 */
fun cleanDisplayTitle(rawTitle: String): String {
    val trimmed = rawTitle.trim()
    if (trimmed.isEmpty()) return trimmed

    var cleaned = trimmed
    var previous: String
    do {
        previous = cleaned
        cleaned = BRACKETED_NOISE_REGEX.replace(cleaned, " ")
        cleaned = TRAILING_PIPE_NOISE_REGEX.replace(cleaned, "")
        cleaned = MULTI_SPACE_REGEX.replace(cleaned, " ").trim()
        cleaned = DANGLING_SUFFIX_REGEX.replace(cleaned, "").trim()
    } while (cleaned != previous)

    return cleaned.ifEmpty { trimmed }
}

/**
 * Cleans channel-style artifacts (e.g., `Artist - Topic` or `@handle`) for display.
 */
fun cleanDisplayArtist(rawArtist: String?): String? {
    val trimmed = rawArtist?.trim().orEmpty()
    if (trimmed.isEmpty()) return null
    val cleaned = TOPIC_SUFFIX_REGEX.replace(trimmed, "")
        .removePrefix("@")
        .trim()
    return cleaned.ifEmpty { trimmed }
}
