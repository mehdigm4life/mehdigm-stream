package com.faselhd

private val whitespacePattern = Regex("\\s+")

private val trailingRatingPattern = Regex(
    """(?iu)\s*(?:[-–—|:：•]\s*)?(?:\(|\[)?\s*(?:(?:imdb|rating|rated|التقييم|تقييم)\s*[:：]?\s*)?(?:10(?:[.,٫]0+)?|[0-9٠-٩۰-۹](?:[.,٫][0-9٠-٩۰-۹]+)?)\s*(?:/\s*(?:10|١٠|۱۰)|من\s*(?:10|١٠|۱۰))\s*(?:\)|\])?\s*(?:[|•:：–—-]\s*)?$""",
)

/** Removes a trailing score such as "8.4 /10" from a FaselHD work title. */
internal fun stripFaselHDRating(title: String): String {
    var normalized = title.replace(whitespacePattern, " ").trim()

    while (true) {
        val withoutRating = trailingRatingPattern.replace(normalized, "").trim()
        if (withoutRating == normalized) return normalized
        normalized = withoutRating
    }
}
