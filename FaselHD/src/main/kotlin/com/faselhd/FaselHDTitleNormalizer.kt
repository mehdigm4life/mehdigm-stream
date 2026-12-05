package com.faselhd

private val whitespacePattern = Regex("\\s+")

private val trailingRatingPattern = Regex(
    """(?iu)\s*(?:[-–—|:：•]\s*)?(?:\(|\[)?\s*(?:(?:imdb|rating|rated|التقييم|تقييم)\s*[:：]?\s*)?((?:10(?:[.,٫]0+)?|[0-9٠-٩۰-۹](?:[.,٫][0-9٠-٩۰-۹]+)?))\s*(?:/\s*(?:10|١٠|۱۰)|من\s*(?:10|١٠|۱۰))\s*(?:\)|\])?\s*(?:[|•:：–—-]\s*)?$""",
)

internal data class FaselHDTitleInfo(
    val title: String,
    val rating: Double?,
)

/** Parses a trailing FaselHD rating and removes it from the displayed title. */
internal fun parseFaselHDTitle(title: String): FaselHDTitleInfo {
    var normalized = title.replace(whitespacePattern, " ").trim()
    var rating: Double? = null

    while (true) {
        val match = trailingRatingPattern.find(normalized)
            ?: return FaselHDTitleInfo(normalized, rating)
        if (rating == null) {
            rating = match.groups[1]?.value?.let(::parseFaselHDRatingValue)
        }
        normalized = normalized.removeRange(match.range).trim()
    }
}

internal fun stripFaselHDRating(title: String): String = parseFaselHDTitle(title).title

private fun parseFaselHDRatingValue(value: String): Double? {
    val normalized = buildString(value.length) {
        value.forEach { character ->
            when (character) {
                in '٠'..'٩' -> append(('0'.code + character.code - '٠'.code).toChar())
                in '۰'..'۹' -> append(('0'.code + character.code - '۰'.code).toChar())
                '٫', ',' -> append('.')
                else -> append(character)
            }
        }
    }
    return normalized.toDoubleOrNull()?.takeIf { it in 0.0..10.0 }
}
