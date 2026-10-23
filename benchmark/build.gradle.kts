plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}
android {
    namespace = "dev.chuckest.benchmark"
    compileSdk = 35
    defaultConfig {
        applicationId = "dev.chuckest.benchmark"
        minSdk = 21
        targetSdk = 35
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SOURCE_COMMIT", "\"${providers.gradleProperty("benchmarkCommit").orElse("development").get()}\"")
        buildConfigField("int", "BENCHMARK_SAMPLES", providers.gradleProperty("benchmarkSamples").orElse("3").get())
    }
    flavorDimensions += "profile"
    productFlavors {
        listOf("baseline", "core", "full", "noop").forEach { profile ->
            create(profile) {
                dimension = "profile"
                applicationIdSuffix = ".$profile"
                buildConfigField("String", "PROFILE", "\"$profile\"")
            }
        }
    }
    testBuildType = "release"
    buildTypes {
        release {
            signingConfig = signingConfigs.getByName("debug")
            isMinifyEnabled = false
        }
    }
    buildFeatures { buildConfig = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin { jvmToolchain(17) }
dependencies {
    implementation(libs.okhttp)
    implementation(libs.kotlin.stdlib)
    add("coreImplementation", project(":chuckest"))
    add("fullImplementation", project(":chuckest"))
    add("fullImplementation", project(":chuckest-brotli"))
    add("noopImplementation", project(":chuckest-no-op"))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.mockwebserver)
}
