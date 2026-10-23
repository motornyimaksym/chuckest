import groovy.json.JsonOutput
import org.gradle.api.artifacts.component.ModuleComponentIdentifier
import org.gradle.api.artifacts.result.UnresolvedDependencyResult
import org.gradle.api.publish.PublishingExtension
import org.gradle.api.publish.maven.MavenPublication

plugins {
    base
    alias(libs.plugins.android.library) apply false
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
}

// Deterministic archives are used by the verified-artifact publishing pipeline.
allprojects {
    tasks.withType<AbstractArchiveTask>().configureEach {
        isPreserveFileTimestamps = false
        isReproducibleFileOrder = true
    }
    group = rootProject.providers.gradleProperty("GROUP").get()
    version = rootProject.providers.gradleProperty("VERSION_NAME").get()
}

subprojects {
    plugins.withId("org.jetbrains.kotlin.android") {
        extensions.configure<org.jetbrains.kotlin.gradle.dsl.KotlinAndroidProjectExtension> {
            compilerOptions {
                // Preserve consumer metadata and bundled D8/R8 compatibility.
                languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
            }
        }
    }
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            repositories {
                maven {
                    name = "Local"
                    url = rootProject.layout.buildDirectory.dir("repository").get().asFile.toURI()
                }
            }
        }
        afterEvaluate {
            // Central requires a javadoc artifact next to every published
            // artifact. All Chuckest production sources are Kotlin, so the
            // javadoc tool has no Java sources to render; publish the
            // placeholder jar that Central explicitly allows, carrying a
            // README that points readers at the real documentation.
            val javadocJar = tasks.register<Jar>("javadocJar") {
                archiveClassifier.set("javadoc")
                from(rootProject.layout.projectDirectory.file("docs/PUBLICATIONS.md")) {
                    rename { "README.md" }
                }
            }
            extensions.configure<PublishingExtension> {
                publications.create<MavenPublication>("release") {
                    from(components["release"])
                    artifactId = project.name
                    artifact(javadocJar)
                    pom {
                        name.set("Chuckest — " + project.name)
                        description.set(when (project.name) {
                            "chuckest" -> "Chuckest. All the Chuck. Less to carry. Android HTTP inspector with zero extra runtime dependencies beyond the OkHttp baseline."
                            "chuckest-no-op" -> "Chuckest no-op release integration with the same public API and zero extra runtime dependencies beyond the OkHttp baseline."
                            "chuckest-brotli" -> "Optional Brotli decoding for Chuckest; explicitly adds org.brotli:dec."
                            else -> error("Unexpected Chuckest publication: " + project.name)
                        })
                        url.set(rootProject.providers.gradleProperty("POM_URL"))
                        licenses {
                            license {
                                name.set("Apache License, Version 2.0")
                                url.set("https://www.apache.org/licenses/LICENSE-2.0")
                            }
                        }
                        scm {
                            connection.set("scm:git:git://github.com/motornyimaksym/chuckest.git")
                            developerConnection.set("scm:git:ssh://git@github.com/motornyimaksym/chuckest.git")
                            url.set(rootProject.providers.gradleProperty("POM_URL"))
                        }
                        developers {
                            developer {
                                id.set("motornyimaksym")
                                name.set("Maksym Motornyi")
                            }
                        }
                    }
                }
            }
        }
    }
}

// This resolves main runtime configurations only, never test/build classpaths.
val graphConfigurations = linkedMapOf(
    "baseline" to (":baseline" to "debugRuntimeClasspath"),
    "chuckest" to (":chuckest" to "releaseRuntimeClasspath"),
    "noop" to (":chuckest-no-op" to "releaseRuntimeClasspath"),
    "brotli" to (":chuckest-brotli" to "releaseRuntimeClasspath"),
    "sample-core-debug" to (":sample" to "coreDebugRuntimeClasspath"),
    "sample-brotli-debug" to (":sample" to "brotliDebugRuntimeClasspath"),
    "sample-core-release" to (":sample" to "coreReleaseRuntimeClasspath"),
    "sample-brotli-release" to (":sample" to "brotliReleaseRuntimeClasspath"),
)
val graphExportTasks = graphConfigurations.map { (profile, coordinates) ->
    val target = project(coordinates.first)
    val configurationName = coordinates.second
    val report = layout.buildDirectory.file("reports/dependencies/$profile.json").get().asFile
    val taskName = "exportRuntimeGraph" + profile.split('-').joinToString("") { it.replaceFirstChar(Char::uppercase) }

    target.tasks.register(taskName) {
        group = "verification"
        description = "Export the resolved runtime graph for $profile."
        outputs.file(report)
        // Always resolve again: a stale graph must never satisfy a dependency gate.
        outputs.upToDateWhen { false }
        doLast {
            val result = target.configurations.getByName(configurationName).incoming.resolutionResult
            val unresolved = result.allDependencies.filterIsInstance<UnresolvedDependencyResult>()
            check(unresolved.isEmpty()) {
                "Unresolved dependencies in " + profile + ": " + unresolved.joinToString { it.attempted.displayName }
            }
            val modules = result.allComponents.mapNotNull { component ->
                (component.id as? ModuleComponentIdentifier)?.let {
                    mapOf("group" to it.group, "name" to it.module, "version" to it.version)
                }
            }.sortedBy { it["group"] + ":" + it["name"] }
            val projects = result.allComponents.mapNotNull { component ->
                (component.id as? org.gradle.api.artifacts.component.ProjectComponentIdentifier)?.projectPath
            }.sorted()
            val payload = mapOf(
                "schema_version" to 1,
                "profile" to profile,
                "configuration" to (coordinates.first + ":" + coordinates.second),
                "modules" to modules,
                "projects" to projects,
            )
            report.parentFile.mkdirs()
            report.writeText(JsonOutput.prettyPrint(JsonOutput.toJson(payload)) + "\n")
        }
    }
}
tasks.register("exportRuntimeGraphs") {
    group = "verification"
    description = "Export resolved external modules and internal project components per profile."
    dependsOn(graphExportTasks)
}
tasks.register<Exec>("verifyRuntimeDependencies") {
    group = "verification"
    description = "Compare every inspector profile with the resolved OkHttp baseline."
    dependsOn("exportRuntimeGraphs")
    workingDir = rootDir
    commandLine("python3", "scripts/audit_dependencies.py")
}
tasks.named("check") { dependsOn("verifyRuntimeDependencies") }

// release no-op isolation (APK contents + merged manifests).
tasks.register<Exec>("verifyNoopIsolation") {
    group = "verification"
    description = "Fail when full-inspector code/components leak into release no-op APKs."
    dependsOn(
        ":sample:assembleCoreRelease",
        ":sample:assembleBrotliRelease",
    )
    workingDir = rootDir
    val apks = listOf(
        "sample/build/outputs/apk/core/release/sample-core-release-unsigned.apk",
        "sample/build/outputs/apk/brotli/release/sample-brotli-release-unsigned.apk",
    )
    val manifests = listOf(
        "sample/build/intermediates/merged_manifests/coreRelease/processCoreReleaseManifest/AndroidManifest.xml",
        "sample/build/intermediates/merged_manifests/brotliRelease/processBrotliReleaseManifest/AndroidManifest.xml",
    )
    commandLine(
        listOf("python3", "scripts/check_noop_isolation.py") +
            apks.flatMap { listOf("--apk", it) } +
            manifests.flatMap { listOf("--manifest", it) },
    )
}

// full/no-op public API parity from the built debug AARs.
tasks.register<Exec>("verifyPublicApiParity") {
    group = "verification"
    description = "Compare full and no-op public JVM API signatures from the built AARs."
    dependsOn(":chuckest:assembleDebug", ":chuckest-no-op:assembleDebug")
    workingDir = rootDir
    commandLine(
        "python3", "scripts/check_public_api.py",
        rootProject.layout.projectDirectory.dir("chuckest/build/outputs/aar/chuckest-debug.aar").asFile.path,
        rootProject.layout.projectDirectory.dir("chuckest-no-op/build/outputs/aar/chuckest-no-op-debug.aar").asFile.path,
        "--output",
        layout.buildDirectory.file("reports/api-parity/parity.json").get().asFile.path,
    )
}
