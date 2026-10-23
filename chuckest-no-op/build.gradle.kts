plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
}
android {
    namespace = "dev.chuckest"
    compileSdk = 35
    defaultConfig {
        minSdk = 21
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        consumerProguardFiles("consumer-rules.pro")
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = false }
    publishing { singleVariant("release") { withSourcesJar() } }
    // JVM unit tests use Android stubs only for constructor plumbing;
    // release side-effect absence is verified on a device.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    api(libs.okhttp)
    implementation(libs.kotlin.stdlib)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
}
