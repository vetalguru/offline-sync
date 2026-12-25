rootProject.name = "offline-sync"

pluginManagement {
    repositories {
        // Google's mirror of Maven Central first: parallel CI jobs on a cold
        // cache get HTTP 429 from repo.maven.apache.org.
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/") { name = "MavenCentralMirror" }
        mavenCentral()
    }
}

include(":core", ":jdbc", ":testkit", ":webdav", ":smb", ":android")
