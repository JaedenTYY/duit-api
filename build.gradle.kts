import org.jetbrains.kotlin.gradle.tasks.KotlinCompile
import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.cyclonedx.model.Component
import org.gradle.api.artifacts.dsl.LockMode

plugins {
    id("org.springframework.boot") version "4.0.10"
    id("io.spring.dependency-management") version "1.1.7"
    id("org.cyclonedx.bom") version "3.3.0"
    kotlin("jvm") version "2.2.21"
    kotlin("plugin.spring") version "2.2.21"
}

val testcontainersVersion = "1.21.4"
val jjwtVersion = "0.13.0"
extra["testcontainers.version"] = testcontainersVersion
// Boot 4.0.10 still manages 3.19.0; retain the patched Commons Lang release.
extra["commons-lang3.version"] = "3.20.0"

group = "com.duit"
version = "0.0.1-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_21
}

repositories {
    mavenCentral()
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

dependencies {
    constraints {
        implementation("com.ongres.scram:scram-client:3.3") {
            because("CVE-2026-53712; remove when R2DBC PostgreSQL manages SCRAM 3.3 or later")
        }
    }

    // Web
    implementation("org.springframework.boot:spring-boot-starter-webflux")
    implementation("org.springframework.boot:spring-boot-starter-webclient")

    // Database — R2DBC (reactive) + Flyway (uses JDBC for migrations only)
    implementation("org.springframework.boot:spring-boot-starter-data-r2dbc")
    implementation("org.postgresql:postgresql")
    implementation("org.postgresql:r2dbc-postgresql")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    implementation("org.springframework:spring-jdbc")

    // Security
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // Redis
    implementation("org.springframework.boot:spring-boot-starter-data-redis-reactive")

    // Kotlin coroutines
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-core")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-reactor")
    implementation("io.projectreactor.kotlin:reactor-kotlin-extensions")

    // JSON
    // shortcut: retain Jackson 2 money/provider contracts, migrate before leaving Boot 4.0.
    implementation("org.springframework.boot:spring-boot-jackson2")
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")

    // Google Cloud Vision OCR SDK. The client is blocking, so receipt code isolates it on boundedElastic.
    implementation("com.google.cloud:google-cloud-vision:3.101.0")

    // PDF statement text extraction (isolated on boundedElastic)
    implementation("org.apache.pdfbox:pdfbox:3.0.8")

    // Keep JJWT modules aligned; mixed module versions are unsupported.
    implementation("io.jsonwebtoken:jjwt-api:$jjwtVersion")
    runtimeOnly("io.jsonwebtoken:jjwt-impl:$jjwtVersion")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:$jjwtVersion")

    // Observability
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")

    // Swagger OpenAPI
    // 3.0.3 changes nullable schemas; retain the existing public API contract.
    implementation("org.springdoc:springdoc-openapi-starter-webflux-ui:3.0.2")

    // Fix macOS Netty DNS warning; the version is supplied by Spring Boot's BOM.
    runtimeOnly("io.netty:netty-resolver-dns-native-macos::osx-aarch_64")

    // Test
    testImplementation("org.springframework.boot:spring-boot-starter-webflux-test")
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("org.springframework.boot:spring-boot-starter-security-test")
    testImplementation("io.mockk:mockk:1.14.11")
    testImplementation("com.ninja-squad:springmockk:5.0.1")
    testImplementation("org.apache.commons:commons-compress:1.28.0")
    // 1.21.4 negotiates with current Docker Engine versions used locally and by CI.
    testImplementation("org.testcontainers:postgresql:$testcontainersVersion")
    testImplementation("org.testcontainers:junit-jupiter:$testcontainersVersion")
}

tasks.withType<KotlinCompile> {
    compilerOptions {
        freeCompilerArgs.add("-Xjsr305=strict")
        jvmTarget.set(JvmTarget.JVM_21)
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}

tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("database-integration")
        excludeTags("redis-integration")
    }
}

tasks.register<Test>("redisIntegrationTest") {
    group = "verification"
    description = "Runs atomic limiter tests against the production Redis major version"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("redis-integration")
    }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<Test>("databaseIntegrationTest") {
    group = "verification"
    description = "Runs PostgreSQL integration tests against the real Flyway schema"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("database-integration")
    }
    shouldRunAfter(tasks.named("test"))
}

tasks.register<JavaExec>("recoveryFlywayValidate") {
    group = "verification"
    description = "Validates a restored database without running migrations"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.duit.recovery.RecoveryFlywayValidatorKt")
}

tasks.register<JavaExec>("evaluateHst") {
    group = "verification"
    description = "Runs the deterministic Streaming Half-Space Trees engineering evaluation"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.duit.anomaly.HstSyntheticEvaluationKt")
    args(layout.buildDirectory.file("reports/hst/evaluation.txt").get().asFile.absolutePath)
}

tasks.register<JavaExec>("exportOpenApi") {
    group = "documentation"
    description = "Exports the springdoc OpenAPI document in deterministic JSON form"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.duit.contract.OpenApiExporterKt")
    args(layout.buildDirectory.file("openapi/openapi.json").get().asFile.absolutePath)
}

tasks.register("resolveAndLockAll") {
    group = "dependency management"
    description = "Resolves every project configuration and updates Gradle lock state; requires --write-locks"

    doFirst {
        check(gradle.startParameter.isWriteDependencyLocks) {
            "resolveAndLockAll must be run with --write-locks"
        }
    }

    doLast {
        configurations
            .filter { it.isCanBeResolved }
            .sortedBy { it.name }
            .forEach { it.resolve() }
    }
}

tasks.cyclonedxDirectBom {
    includeConfigs = listOf("runtimeClasspath")
    projectType.set(Component.Type.APPLICATION)
    includeBuildEnvironment = false
}

tasks.cyclonedxBom {
    projectType.set(Component.Type.APPLICATION)
    jsonOutput.set(layout.buildDirectory.file("reports/cyclonedx/bom.json"))
    xmlOutput.set(layout.buildDirectory.file("reports/cyclonedx/bom.xml"))
}
