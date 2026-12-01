version = 5

cloudstream {
    description = "مسلسلات وأفلام الكرتون والأنمي من موقع كرتوني"
    authors = listOf("mehdigm4life")
    language = "ar"

    status = 1

    tvTypes = listOf(
        "Anime",
        "AnimeMovie",
        "TvSeries",
        "Movie",
        "Cartoon"
    )

    iconUrl = "https://cartoony.net/assets/img/logo.webp?brand=main"
}

android {
    namespace = "com.cartoony"

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}
