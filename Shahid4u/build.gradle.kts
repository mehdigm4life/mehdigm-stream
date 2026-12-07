version = 19

cloudstream {
    description = "شاهد فور يو — إعادة بناء شاملة من الصفر مع تجاوز Cloudflare ودعم جميع سيرفرات المشاهدة والتحميل وكافة الجودات."
    authors = listOf("mehdigm4life")
    language = "ar"

    status = 1

    tvTypes = listOf(
        "TvSeries",
        "Movie",
        "Anime",
        "AnimeMovie"
    )

    iconUrl = "https://github.com/mehdigm4life/mehdigm-stream/raw/refs/heads/main/build/Shahid4u.png"
}

android {
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val testImplementation by configurations
    val compileOnly by configurations

    compileOnly.dependencies.withType<FileCollectionDependency>().all {
        testImplementation(files)
    }
    compileOnly.dependencies.withType<ExternalModuleDependency>().all {
        if (!(group == "com.lagradost" && name == "cloudstream3")) {
            testImplementation("$group:$name:${version.orEmpty()}")
        }
    }

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
}
