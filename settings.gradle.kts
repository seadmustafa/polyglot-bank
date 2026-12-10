rootProject.name = "polyglot-bank"

dependencyResolutionManagement {
    repositoriesMode = RepositoriesMode.FAIL_ON_PROJECT_REPOS
    repositories {
        mavenCentral()
    }
}

// JVM services build together; Go, Rust, Python and TypeScript use their own tools.
include(":services:ledger-service")
include(":services:payment-service")
include(":services:customer-service")
