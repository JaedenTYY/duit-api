import org.jetbrains.kotlin.gradle.tasks.KotlinCompile

plugins {
    id("org.springframework.boot") version "3.2.4"
    id("io.spring.dependency-management") version "1.1.4"
    kotlin("jvm") version "1.9.23"
    kotlin("plugin.spring") version "1.9.23"
}

val testcontainersVersion = "1.21.4"
extra["testcontainers.version"] = testcontainersVersion

group = "com.duit"
version = "0.0.1-SNAPSHOT"

java {
    sourceCompatibility = JavaVersion.VERSION_21
}

repositories {
    mavenCentral()
}

dependencies {
    // Web
    implementation("org.springframework.boot:spring-boot-starter-webflux")

    // Database — R2DBC (reactive) + Flyway (uses JDBC for migrations only)
    implementation("org.springframework.boot:spring-boot-starter-data-r2dbc")
    implementation("org.postgresql:postgresql")
    implementation("org.postgresql:r2dbc-postgresql:1.0.4.RELEASE")
    implementation("org.flywaydb:flyway-core")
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
    implementation("com.fasterxml.jackson.module:jackson-module-kotlin")

    // Google Cloud Vision OCR SDK. The client is blocking, so receipt code isolates it on boundedElastic.
    implementation("com.google.cloud:google-cloud-vision:3.66.0")

    // PDF statement text extraction (isolated on boundedElastic)
    implementation("org.apache.pdfbox:pdfbox:3.0.2")

    // JWT — jjwt 0.12.x
    implementation("io.jsonwebtoken:jjwt-api:0.12.5")
    runtimeOnly("io.jsonwebtoken:jjwt-impl:0.12.5")
    runtimeOnly("io.jsonwebtoken:jjwt-jackson:0.12.5")

    // Observability
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("io.micrometer:micrometer-registry-prometheus")

    // Swagger OpenAPI
    implementation("org.springdoc:springdoc-openapi-starter-webflux-ui:2.5.0")

    // Fix macOS Netty DNS warning — use aarch_64 for Apple Silicon
    runtimeOnly("io.netty:netty-resolver-dns-native-macos:4.1.107.Final:osx-aarch_64")

    // Test
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("io.projectreactor:reactor-test")
    testImplementation("org.springframework.security:spring-security-test")
    testImplementation("io.mockk:mockk:1.13.10")
    testImplementation("com.ninja-squad:springmockk:4.0.2")
    // 1.21.4 negotiates with current Docker Engine versions used locally and by CI.
    testImplementation("org.testcontainers:postgresql:$testcontainersVersion")
    testImplementation("org.testcontainers:junit-jupiter:$testcontainersVersion")
}

tasks.withType<KotlinCompile> {
    kotlinOptions {
        freeCompilerArgs += "-Xjsr305=strict"
        jvmTarget = "21"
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

tasks.register<JavaExec>("evaluateHst") {
    group = "verification"
    description = "Runs the deterministic Streaming Half-Space Trees engineering evaluation"
    dependsOn(tasks.named("testClasses"))
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.duit.anomaly.HstSyntheticEvaluationKt")
    args(layout.buildDirectory.file("reports/hst/evaluation.txt").get().asFile.absolutePath)
}
