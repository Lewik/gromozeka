plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.kotlin.serialization)
}

val javaVersion = libs.versions.java.get().toInt()

kotlin {
    jvmToolchain(javaVersion)
    jvm {}
    
    sourceSets {
        val jvmMain by getting {
            dependencies {
                implementation(project(":domain"))  // Transitively provides :shared

                // PostgreSQL + Exposed
                implementation(libs.postgresql.jdbc)
                implementation(libs.hikaricp)
                implementation(libs.exposed.core)
                implementation(libs.exposed.dao)
                implementation(libs.exposed.jdbc)
                implementation(libs.exposed.kotlin.datetime)
                implementation(libs.exposed.migration.core)
                implementation(libs.exposed.migration.jdbc)
                implementation(libs.flyway.core)
                implementation(libs.flyway.database.postgresql)

                // Spring Boot
                implementation(libs.spring.boot.starter)
                implementation(libs.kotlinx.coroutines.reactor)
                implementation(libs.reactor.kotlin.extensions)
                
                // Serialization
                implementation(libs.kotlinx.serialization.json)
                
                // Logging
                implementation(libs.klog)
                
                // Ktor Client for HTTP-based infrastructure services
                implementation(libs.ktor.client.core)
                implementation(libs.ktor.client.cio)
                implementation(libs.ktor.client.content.negotiation)
                implementation(libs.ktor.serialization.kotlinx.json)
            }
        }

        val jvmTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.datetime)
                implementation(libs.kotlinx.serialization.json)
            }
        }
    }
}

tasks.named<Test>("jvmTest") {
    inputs.property(
        "postgresRuntimeTestEnabled",
        providers.environmentVariable("GROMOZEKA_POSTGRES_RUNTIME_TEST").map { it == "true" }.orElse(false),
    )
}
