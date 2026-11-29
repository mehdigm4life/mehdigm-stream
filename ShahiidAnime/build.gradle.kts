import org.gradle.api.artifacts.ExternalModuleDependency
import org.gradle.api.artifacts.FileCollectionDependency

version = 1

cloudstream {
    description = "شاهد أنمي — تصفح وبحث ومشاهدة وتحميل الأنمي المترجم والمدبلج والأفلام من Shahiid Anime."
    authors = listOf("mehdigm4life")
    language = "ar"

    // CI promotes this listing only after live playback and download smoke tests pass.
    status = 3

    tvTypes = listOf("Anime", "AnimeMovie", "OVA")
    iconUrl = "https://shahiid-anime.net/wp-content/uploads/150638l.jpg"
}

android {
    namespace = "com.shahiidanime"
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
            freeCompilerArgs.addAll("-XXLanguage:+BreakContinueInInlineLambdas", "-Xskip-metadata-version-check")
        }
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
    testImplementation("com.lagradost:cloudstream3:pre-release")
    testImplementation("dev.whyoleg.cryptography:cryptography-core:0.5.0")
    testImplementation("dev.whyoleg.cryptography:cryptography-provider-jdk:0.5.0")
}
