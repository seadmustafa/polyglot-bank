// Shared conventions for every JVM service in the monorepo.
plugins {
    alias(libs.plugins.spring.boot) apply false
    alias(libs.plugins.spring.dependency.management) apply false
    alias(libs.plugins.kotlin.jvm) apply false
    alias(libs.plugins.kotlin.spring) apply false
}

subprojects {
    group = "io.github.seadmustafa.polyglotbank"
    version = "0.1.0"

    pluginManager.withPlugin("java") {
        apply(plugin = "jacoco")

        extensions.configure<JavaPluginExtension> {
            toolchain { languageVersion = JavaLanguageVersion.of(25) }
        }

        tasks.withType<JavaCompile>().configureEach {
            options.encoding = "UTF-8"
            options.compilerArgs.addAll(listOf("-Xlint:all,-processing,-serial", "-parameters"))
        }

        tasks.withType<Test>().configureEach {
            useJUnitPlatform()
            finalizedBy("jacocoTestReport")
        }

        tasks.withType<JacocoReport>().configureEach {
            reports {
                xml.required = true
                html.required = false
            }
        }
    }
}
