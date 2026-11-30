version = 25

cloudstream {
    description = "ويت أنمي (WitAnime) — أنمي مترجم ومدبلج وأفلام أنمي بجودة عالية."
    authors = listOf("mehdigm4life")
    language = "ar"

    status = 1

    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "OVA",
        "TvSeries",
        "Movie",
        "Cartoon"
    )

    iconUrl = "https://witanime.site/favicon.ico"
}

android {
    namespace = "com.witanime"

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val testImplementation by configurations
    testImplementation("com.lagradost:cloudstream3:pre-release")
    testImplementation("junit:junit:4.13.2")
}
