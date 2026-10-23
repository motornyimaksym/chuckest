plugins {
    id("com.android.library")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "dev.consumer.noop"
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
    // NOOP profile: the inert published artifact, resolved from the local
    // Maven repository. The identical public facade must compile and behave
    // side-effect-free without the real inspector classes on the classpath.
    api("io.github.motornyimaksym:chuckest-no-op:${publicationVersion.get()}")
    testImplementation("junit:junit:4.13.2")
}
