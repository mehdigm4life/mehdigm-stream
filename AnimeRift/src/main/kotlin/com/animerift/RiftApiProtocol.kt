package com.animerift

/** Wire contract observed in the AnimeRift 3.16.1 HAR. */
internal object RiftApiProtocol {
    const val API_VERSION = "v5"
    const val APP_VERSION = "3.16.1"
    const val CLIENT_USER_AGENT = "Dart/3.13 (dart:io)"
    const val INSTALL_SOURCE = "IS_INSTALLED_FROM_OTHER_SOURCE"
    const val ANONYMOUS_AUTHORIZATION = "Bearer null"
    const val DEVICE_OS_ID = "UQ1A.240205.004"
    const val REGISTER_DEVICE_PATH = "/auth/register/device?restore_session=1"

    val gateways = listOf("https://gateway.kindlewick.xyz/api/$API_VERSION")

    fun isRegisteredForCurrentApi(registered: Boolean, registeredApiVersion: String?): Boolean =
        registered && registeredApiVersion == API_VERSION

    /** Maps captured routes, plus the extension's library-list route, to their `x-scope`. */
    fun scopeFor(path: String): String? {
        val endpoint = path.substringBefore('?').substringBefore('#').removePrefix("/api/$API_VERSION")
        return when {
            endpoint == "/auth/register/device" -> "USER.AUTH.DEVICE.REGISTER"
            endpoint.startsWith("/library/home_content") -> "ANIME.LIBRARY.HOME_CONTENT"
            endpoint.startsWith("/library/search") -> "ANIME.LIBRARY.SEARCH"
            endpoint.startsWith("/library/details/") -> "ANIME.LIBRARY.DETAILS"
            endpoint.startsWith("/library/episodes/") -> "ANIME.LIBRARY.EPISODES.ALL"
            endpoint.startsWith("/library/episode/sources") -> "ANIME.LIBRARY.EPISODES.SOURCES.ALL"
            endpoint.startsWith("/library/episode/source/can_play") ->
                "ANIME.LIBRARY.EPISODES.SOURCES.CHECK_AVAILABILITY"
            endpoint.startsWith("/library/episode/source/direct_link") ->
                "ANIME.LIBRARY.EPISODES.SOURCES.DIRECT_LINK"
            endpoint.startsWith("/library/all") -> "ANIME.LIBRARY.ALL" // not present in the supplied HAR
            else -> null
        }
    }

    fun registrationBody(
        firebaseInstallationId: String,
        deviceId: String,
        deviceInfoJson: String,
    ): Map<String, Any?> = mapOf(
        "deviceId" to deviceId,
        "current_app_version" to APP_VERSION,
        "device_os" to "android",
        "device_environment" to "production",
        "device_info" to deviceInfoJson,
        "install_source" to INSTALL_SOURCE,
        "deviceOsId" to DEVICE_OS_ID,
        "firebaseInstallationId" to firebaseInstallationId,
        "apn_token" to null,
        "install_mode" to 2,
    )
}
