plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "dev.chuckest.sample"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.chuckest.sample"
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = project.version.toString()
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }
    flavorDimensions += "decoder"
    productFlavors {
        create("core") { dimension = "decoder" }
        create("brotli") {
            dimension = "decoder"
            applicationIdSuffix = ".brotli"
        }
    }
    // Create the combined source set before declaring its optional dependency.
    sourceSets.maybeCreate("brotliDebug")
    buildTypes {
        debug { applicationIdSuffix = ".debug" }
        release {
            isMinifyEnabled = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures { buildConfig = true }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(libs.okhttp)
    implementation(libs.kotlin.stdlib)
    debugImplementation(project(":chuckest"))
    add("brotliDebugImplementation", project(":chuckest-brotli"))
    releaseImplementation(project(":chuckest-no-op"))
    testImplementation(libs.junit)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    // Test-only: local HTTP endpoints for the inspector UI fixtures.
    // Never exported to the app runtime graph (verifyRuntimeDependencies).
    androidTestImplementation(libs.mockwebserver)
}
