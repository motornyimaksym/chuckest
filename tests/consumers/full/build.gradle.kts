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

dependencies {
    // FULL profile: the real inspector plus the optional Brotli decoder,
    // resolved exclusively from the local Maven repository.
    api("io.github.motornyimaksym:chuckest:0.1.0")
    api("io.github.motornyimaksym:chuckest-brotli:0.1.0")
    testImplementation("junit:junit:4.13.2")
}
