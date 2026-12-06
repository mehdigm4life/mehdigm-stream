plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

version = 17

cloudstream {
    description = "أنمي بالكوم (AnimeBlkom) — تصفح الأنمي ومتابعة الحلقات ومصادر المشاهدة والتنزيل الظاهرة في الموقع."
    authors = listOf("mehdigm4life")
    language = "ar"
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie", "OVA")
    iconUrl = "https://blkom.com/favicon.ico"
}

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

android {
    namespace = "com.animeblkom"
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
                "-Xskip-metadata-version-check",
            )
        }
    }
}

dependencies {
    val cloudstream by configurations
    val testImplementation by configurations

    cloudstream("com.lagradost:cloudstream3:pre-release")
    testImplementation("junit:junit:4.13.2")
}
