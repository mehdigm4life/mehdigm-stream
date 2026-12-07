version = 17

cloudstream {
    description = "انمي فور اب (Anime4Up) — مشاهدة وتحميل أحدث مسلسلات وأفلام الأنمي والكرتون المترجمة والمدبلجة بجودة عالية مع جميع سيرفرات المشاهدة والتحميل."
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

    iconUrl = "https://raw.githubusercontent.com/mehdigm4life/mehdigm-stream/main/build/Anime4Up.png"
}

dependencies {
    val testImplementation by configurations
    testImplementation("junit:junit:4.13.2")
}
