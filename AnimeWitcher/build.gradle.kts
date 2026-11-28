version = 1

cloudstream {
    description = "Anime Witcher — تصفح وابحث عن الأنمي، واستعرض الحلقات ومصادر التشغيل المتاحة."
    authors = listOf("mehdigm4life")
    language = "ar"
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie", "OVA", "TvSeries")
    iconUrl = "https://raw.githubusercontent.com/mehdigm4life/mehdigm-stream/main/AnimeWitcher/src/main/assets/icon.png"
}

android {
    namespace = "com.animewitcher"

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val testImplementation by configurations
    testImplementation("junit:junit:4.13.2")
}
