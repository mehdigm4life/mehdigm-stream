package com.faselhd

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/** Identifies the site's Fasel Plus subscription/promotion card, not catalog content. */
internal fun isFaselPlusPromotionalCard(title: String, href: String): Boolean {
    val normalizedTitle = title.replace(Regex("\\s+"), " ").trim().lowercase()
    val decodedHref = runCatching {
        URLDecoder.decode(href, StandardCharsets.UTF_8.name())
    }.getOrDefault(href).lowercase()

    return normalizedTitle.contains("فاصل بلس") ||
        normalizedTitle.contains("fasel plus") ||
        normalizedTitle.contains("faselplus") ||
        decodedHref.contains("fasel-plus") ||
        decodedHref.contains("faselplus") ||
        decodedHref.contains("فاصل-بلس") ||
        decodedHref.contains("فاصل بلس")
}
