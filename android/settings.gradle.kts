pluginManagement {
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
        google()
        mavenCentral()
    }
}

rootProject.name = "WebMusic"
include(":app")
include(":tv")
include(":core:model")
include(":core:network")
include(":core:database")
include(":core:playback")
include(":core:video")
include(":core:video-vlc")
include(":core:media")
include(":core:ui")
