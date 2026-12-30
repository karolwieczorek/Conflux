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

rootProject.name = "conflux-remote"
include(":android", ":horizon-os", ":shared")

// The node for Android lives with the other nodes and is built here, because it
// uses the shared module and the same tools.
include(":node-android")
project(":node-android").projectDir = file("../node/android")
