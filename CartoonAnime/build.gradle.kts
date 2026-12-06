version = 7

cloudstream {
    description = "مسلسلات كرتون وأنمي — مشاهدة المسلسلات والأفلام المترجمة والمدبلجة."
    authors = listOf("mehdigm4life")
    language = "ar"

    status = 1

    tvTypes = listOf(
        "Anime",
        "TvSeries",
        "Movie",
        "Cartoon"
    )

    iconUrl = "https://apps-anime.com/favicon.ico"
}

android {
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val testImplementation by configurations
    testImplementation("junit:junit:4.13.2")
}
