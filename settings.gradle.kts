pluginManagement {
    repositories {
        google()
        // Avoid losing CI builds to Maven Central rate limiting on shared runners.
        if (System.getenv("GITHUB_ACTIONS") == "true")
            maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        // Avoid losing CI builds to Maven Central rate limiting on shared runners.
        if (System.getenv("GITHUB_ACTIONS") == "true")
            maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        google()
    }
}

rootProject.name = "AiChat"
include(":app")
include(":lib")

include(":diskengine")
