import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.FileCollectionDependency

plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

version = 14

cloudstream {
    description = "أنيمركو — مشاهدة وتحميل الأنمي والأفلام المترجمة مع المواسم والحلقات وجميع السيرفرات المتاحة."
    authors = listOf("mehdigm4life")
    language = "ar"
    status = 1
    tvTypes = listOf("Anime", "AnimeMovie", "Movie", "TvSeries", "OVA")
    iconUrl = "https://jet.animerco.org/wp-content/uploads/2022/09/New-Logo-1.png"
}

repositories {
    mavenCentral()
    maven { url = uri("https://jitpack.io") }
}

android {
    namespace = "com.animerco"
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
    val compileOnly by configurations
    val testImplementation by configurations
    implementation("com.google.android.material:material:1.13.0")
    implementation("androidx.browser:browser:1.9.0")
    implementation("androidx.room:room-ktx:2.8.0")
    cloudstream("com.lagradost:cloudstream3:pre-release")
    compileOnly.dependencies.withType<FileCollectionDependency>().all {
        testImplementation(files)
    }
    compileOnly.dependencies.withType<ExternalModuleDependency>().all {
        if (!(group == "com.lagradost" && name == "cloudstream3")) {
            testImplementation("$group:$name:${version.orEmpty()}")
        }
    }
    testImplementation("junit:junit:4.13.2")
}
