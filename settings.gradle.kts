rootProject.name = "polyglot-bank"

// JVM services build together; Go, Rust, Python and TypeScript use their own tools.
include(":services:ledger-service")
include(":services:payment-service")
include(":services:customer-service")
