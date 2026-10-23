pluginManagement {
    repositories {
        google()
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}
rootProject.name = "chuckest"
include(":benchmark", ":chuckest", ":chuckest-no-op", ":chuckest-brotli", ":sample", ":baseline", ":noop-consumer")
