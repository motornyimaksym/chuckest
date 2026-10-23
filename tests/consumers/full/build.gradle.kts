plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.consumer.full"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

val publicationVersion = providers.gradleProperty("consumerVersion").orElse(
    rootProject.file("../../gradle.properties").readLines().first { it.startsWith("VERSION_NAME=") }.substringAfter('='))

dependencies {
    // FULL profile: the real inspector plus the optional Brotli decoder,
    // resolved exclusively from the local Maven repository.
    api("io.github.motornyimaksym:chuckest:${publicationVersion.get()}")
    api("io.github.motornyimaksym:chuckest-brotli:${publicationVersion.get()}")
    testImplementation("junit:junit:4.13.2")
}
