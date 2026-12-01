plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

version = 5

cloudstream {
    description = "أنمي رِفت (AnimeRift) — التطبيق الرسمي: مترجم ومدبلج عربي بجميع الجودات ومصادر المشاهدة والتحميل."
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

    iconUrl = "https://www.anime-rift.com/logo.png"
}

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

android {
    namespace = "com.animerift"
    compileSdk = 34
    defaultConfig {
        minSdk = 21
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    kotlin {
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_11)
            freeCompilerArgs.addAll(
                "-XXLanguage:+BreakContinueInInlineLambdas",
                "-Xskip-metadata-version-check"
            )
        }
    }
}

dependencies {
    val cloudstream by configurations
    val testImplementation by configurations
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.room:room-ktx:2.8.0")
    cloudstream("com.lagradost:cloudstream3:pre-release")
    testImplementation("junit:junit:4.13.2")
}
