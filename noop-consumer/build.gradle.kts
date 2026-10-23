import com.android.build.gradle.internal.dsl.SigningConfig

plugins {
    id("com.android.application")
    kotlin("android")
}

kotlin { jvmToolchain(17) }

/** release-only no-op consumer used to prove isolation on a real APK. */
android {
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    namespace = "dev.chuckest.noop.consumer"
    compileSdk = 35

    defaultConfig {
        applicationId = "dev.chuckest.noop.consumer"
        minSdk = 21
        targetSdk = 35
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    buildTypes {
        getByName("release") {
            // the release no-op consumer is R8-minified so the
            // r8_consumer isolation assertion is proven on a real shrunken APK.
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // The androidTest APK is also R8-minified; give it the same rules.
            testProguardFiles("proguard-rules.pro")
            // Test-only: release instrumentation needs a signing config.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    testBuildType = "release"
    testOptions {
        animationsDisabled = true
    }
    sourceSets {
        getByName("androidTest") {
            manifest.srcFile("src/androidTest/AndroidManifest.xml")
        }
    }
}

dependencies {
    implementation(project(":chuckest-no-op"))
    // Kotlin stdlib is a runtime dependency of the no-op module (it is written
    // in Kotlin); kept here so R8-compiled consumer APKs retain it.
    implementation(libs.kotlin.stdlib)
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.mockwebserver)
    // Test-only: androidx.test references these annotations; R8 needs them on
    // the androidTest classpath when minifying the test APK.
    androidTestImplementation("com.google.errorprone:error_prone_annotations:2.36.0")
}
