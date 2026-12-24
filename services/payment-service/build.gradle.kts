// gRPC and protobuf move together: generated code needs a protobuf runtime at least as new as protoc.
val grpcVersion = "1.86.0"
val protobufVersion = "4.37.0"

plugins {
    java
    id("com.google.protobuf") version "0.10.1"
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
}

// Tomcat 11.0.29 fixes CVE-2026-118028 (critical, RewriteValve). Drop this once the Spring Boot
// release in gradle/libs.versions.toml ships 11.0.29 or later.
extra["tomcat.version"] = "11.0.29"

sourceSets {
    main {
        proto {
            srcDir("../../contracts/proto")
        }
    }
}

protobuf {
    protoc {
        artifact = "com.google.protobuf:protoc:$protobufVersion"
    }
    plugins {
        create("grpc") {
            artifact = "io.grpc:protoc-gen-grpc-java:$grpcVersion"
        }
    }
    generateProtoTasks {
        all().configureEach {
            plugins {
                create("grpc")
            }
        }
    }
}

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    // Traces and metrics over OTLP (ADR 0013): Micrometer Observation bridged to OpenTelemetry.
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    implementation("org.springframework.boot:spring-boot-starter-validation")
    implementation("org.springframework.boot:spring-boot-starter-jdbc")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server")
    implementation("org.flywaydb:flyway-database-postgresql")
    implementation("io.grpc:grpc-netty-shaded:$grpcVersion")
    implementation("io.grpc:grpc-protobuf:$grpcVersion")
    implementation("io.grpc:grpc-stub:$grpcVersion")
    implementation("com.google.protobuf:protobuf-java:$protobufVersion")
    compileOnly("javax.annotation:javax.annotation-api:1.3.2")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    constraints {
        // gRPC pulls an older Guava with CVE-2026-102554 (denial of service); 33.7.2+ fixes it.
        implementation("com.google.guava:guava:33.8.0-jre")
    }

    testImplementation("org.springframework.boot:spring-boot-starter-test")
    // The OpenTelemetry bridge is a runtime dependency of the starter; tests build tracers with it.
    testImplementation("io.micrometer:micrometer-tracing-bridge-otel")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-oauth2-resource-server-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation(libs.archunit.junit5)
    testImplementation("io.grpc:grpc-inprocess:$grpcVersion")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

tasks.bootJar {
    archiveFileName = "app.jar"
}

tasks.jar {
    enabled = false
}
