pluginManagement {
    plugins {
        id("org.jetbrains.kotlin.android") version providers.gradleProperty("consumerKotlinVersion").orElse("2.4.21").get()
    }
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // The ONLY source for the inspector artifacts under test: the local
        // Maven repository produced by the local publication tasks.
        maven { url = uri("../../build/repository") }
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
    }
}

rootProject.name = "chuckest-publication-consumer"
include(":full", ":noop")
