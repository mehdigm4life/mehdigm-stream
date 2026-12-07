version = 13

cloudstream {
    description = "مشاهدة وتحميل الأفلام والمسلسلات الأجنبية والآسيوية والأنمي مع دعم كل سيرفرات الموقع."
    authors = listOf("mehdigm4life")
    language = "ar"

    status = 1

    tvTypes = listOf(
        "TvSeries",
        "Movie",
        "Anime"
    )

    iconUrl = "https://topcinemaa.here/wp-content/uploads/2023/05/cropped-icon-192x192.png"
}

dependencies {
    val testImplementation by configurations
    testImplementation("junit:junit:4.13.2")
}
