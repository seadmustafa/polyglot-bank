// Google's official Maven Central mirror comes first: repo.maven.apache.org rate-limits (HTTP 429)
// bursts of parallel CI builds. Same artifacts, verified by the same checksums.
pluginManagement {
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        gradlePluginPortal()
        mavenCentral()
    }
}

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        maven("https://maven-central.storage-download.googleapis.com/maven2/")
        mavenCentral()
    }
}

rootProject.name = "polyglot-bank"

// JVM services build together; Go, Rust, Python and TypeScript use their own tools.
include(":services:ledger-service")
include(":services:payment-service")
include(":services:customer-service")
