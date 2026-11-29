import org.gradle.api.tasks.bundling.Zip

version = 18

android {
    namespace = "com.stardima"

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

cloudstream {
    description = "StarDima — ستارديما | أفلام ومسلسلات وكرتون مدبلج ومترجم."
    authors = listOf("mehdigm4life")
    language = "ar"

    status = 1

    tvTypes = listOf(
        "Movie",
        "TvSeries",
        "Anime",
        "Cartoon",
        "AnimeMovie"
    )

    iconUrl = "https://stardima.app/logo.png"
}

tasks.named<Zip>("make") {
    from("src/main/assets/native") {
        into("native")
    }
}

dependencies {
    val testImplementation by configurations
    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
