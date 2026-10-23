plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    `maven-publish`
    jacoco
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
    // platform behavior is verified on devices in later phases.
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
    buildTypes {
        getByName("debug") {
            // device (instrumented) coverage via JaCoCo offline agent so
            // platform-dependent classes (SQLite, UI, graphics) contribute to
            // the same core/critical reports instead of being excluded.
            enableAndroidTestCoverage = true
        }
    }
}
kotlin { jvmToolchain(17) }

// JaCoCo coverage scopes.
//
// Core = all production logic outside the Android UI and the platform-bound
// surfaces (UI rendering, SQLite storage, notification/provider/shortcut,
// window insets, drawable painting) — those are verified by the device suites
// (connectedDebugAndroidTest, sample UI), not by JVM unit tests. Everything
// else is pure/reachable logic that must meet high unit coverage.
// Critical = the engineering-critical subset: stream ownership, bounded
// capture/decompression, redaction, URI/path validation, formatting, export,
// search and network metadata.
val jacocoCore = fileTree("build/tmp/kotlin-classes/debug") {
    include("dev/chuckest/internal/capture/**")
    include("dev/chuckest/internal/decoding/**")
    include("dev/chuckest/internal/format/**")
    include("dev/chuckest/internal/export/**")
    include("dev/chuckest/internal/search/**")
    include("dev/chuckest/internal/collection/**")
    include("dev/chuckest/internal/model/**")
    include("dev/chuckest/internal/support/**")
    exclude("dev/chuckest/internal/support/EdgeToEdge*")
    exclude("dev/chuckest/internal/support/ChuckestRuntime*")
    exclude("dev/chuckest/internal/export/ExportProvider*")
    exclude("dev/chuckest/internal/export/ExportShare*")
    exclude("dev/chuckest/internal/export/ExportFiles*")
    // Android span/graphics rendering: verified by device tests.
    exclude("dev/chuckest/internal/search/SearchHighlighter*")
    exclude("dev/chuckest/internal/format/JsonHighlighter*")
    include("dev/chuckest/api/**")
    exclude("dev/chuckest/api/ChuckestInterceptor*")
}
val jacocoCritical = fileTree("build/tmp/kotlin-classes/debug") {
    include("dev/chuckest/internal/capture/**")
    include("dev/chuckest/internal/decoding/**")
    include("dev/chuckest/internal/format/**")
    include("dev/chuckest/internal/export/**")
    include("dev/chuckest/internal/search/**")
    include("dev/chuckest/internal/collection/**")
    include("dev/chuckest/internal/model/**")
    include("dev/chuckest/internal/support/**")
    exclude("dev/chuckest/internal/support/EdgeToEdge*")
    exclude("dev/chuckest/internal/support/ChuckestRuntime*")
    exclude("dev/chuckest/internal/export/ExportProvider*")
    exclude("dev/chuckest/internal/export/ExportShare*")
    exclude("dev/chuckest/internal/export/ExportFiles*")
    exclude("dev/chuckest/internal/search/SearchHighlighter*")
    exclude("dev/chuckest/internal/format/JsonHighlighter*")
}
val jacocoExecutionData = fileTree(layout.buildDirectory) {
    include("jacoco/*.exec")
    // Device coverage: merged.ec produced by connectedDebugAndroidTest.
    include("outputs/code_coverage/debugAndroidTest/connected/**/*.ec")
}

fun registerJacocoReport(name: String, out: String, scope: FileTree): TaskProvider<JacocoReport> =
    tasks.register<JacocoReport>(name) {
        group = "verification"
        // Both unit-test variants write build/jacoco/*.exec, which the
        // executionData fileTree below consumes; Gradle requires the producer
        // tasks to be declared as inputs of this report.
        dependsOn("testDebugUnitTest", "testReleaseUnitTest")
        if (providers.gradleProperty("archivedDeviceCoverage").orNull != "true") {
            dependsOn(":chuckest:connectedDebugAndroidTest")
        } else {
            val archived = rootProject.fileTree("reports/device/api-35/chuckest") { include("**/*.ec") }
            executionData.setFrom(jacocoExecutionData, archived)
            doFirst { check(!archived.isEmpty) { "Archived API 35 device coverage is required" } }
        }
        reports {
            xml.required.set(true)
            xml.outputLocation.set(layout.buildDirectory.file("reports/coverage/$out"))
            html.required.set(false)
        }
        classDirectories.setFrom(scope)
        sourceDirectories.setFrom(files("src/main/kotlin"))
        if (providers.gradleProperty("archivedDeviceCoverage").orNull != "true") executionData.setFrom(jacocoExecutionData)
    }

val jacocoCoreReport = registerJacocoReport("jacocoCoreReport", "core.xml", jacocoCore)
val jacocoCriticalReport = registerJacocoReport("jacocoCriticalReport", "critical.xml", jacocoCritical)

dependencies {
    api(libs.okhttp)
    implementation(libs.kotlin.stdlib)
    testImplementation(libs.junit)
    testImplementation(libs.mockwebserver)
    // JVM-only JSON parsing for HAR export contract tests (test tooling only).
    testImplementation("org.json:json:20231013")
    // Test-only: the FULL-profile Brotli chain tests run against the real
    // decoder. Test classpaths are never exported to the production runtime
    // graph, so the CORE dependency contract (verifyRuntimeDependencies) is
    // unaffected.
    testImplementation(project(":chuckest-brotli"))
    androidTestImplementation(libs.androidx.test.runner)
    androidTestImplementation(libs.androidx.test.junit)
    androidTestImplementation(libs.mockwebserver)
}
