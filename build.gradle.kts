import org.gradle.testing.jacoco.tasks.JacocoCoverageVerification
import org.gradle.testing.jacoco.tasks.JacocoReport
import java.math.BigDecimal

plugins {
    jacoco
    kotlin("jvm") version "2.4.21"
    kotlin("plugin.spring") version "2.4.21"
    id("org.springframework.boot") version "4.2.0"
    id("io.spring.dependency-management") version "1.1.7"
    kotlin("plugin.jpa") version "2.4.21"
}

group = "com.clau"
version = "0.0.1-SNAPSHOT"
description = "framoryx-srv-media"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

val resilience4jVersion = "2.4.0"

dependencies {
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-micrometer-metrics")
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    implementation("org.springframework.boot:spring-boot-starter-webmvc")
    implementation("org.springframework.boot:spring-boot-starter-restclient")
    implementation("org.jetbrains.kotlin:kotlin-reflect")
    implementation("org.springframework.boot:spring-boot-starter-rabbitmq")
    implementation("tools.jackson.module:jackson-module-kotlin")
    implementation("io.github.resilience4j:resilience4j-all:$resilience4jVersion")
    implementation("io.github.resilience4j:resilience4j-spring-boot4:$resilience4jVersion")
    compileOnly("org.projectlombok:lombok")
    runtimeOnly("org.postgresql:postgresql")
    runtimeOnly("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("io.micrometer:micrometer-registry-otlp")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    annotationProcessor("org.projectlombok:lombok")
    testImplementation("org.springframework.boot:spring-boot-starter-data-jpa-test")
    testImplementation("org.springframework.boot:spring-boot-starter-micrometer-metrics-test")
    testImplementation("org.springframework.boot:spring-boot-starter-opentelemetry-test")
    testImplementation("org.springframework.boot:spring-boot-starter-webmvc-test")
    testImplementation("org.jetbrains.kotlin:kotlin-test-junit5")
    testImplementation("org.testcontainers:testcontainers-rabbitmq")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testCompileOnly("org.projectlombok:lombok")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
    testAnnotationProcessor("org.projectlombok:lombok")
}

kotlin {
    compilerOptions {
        freeCompilerArgs.addAll("-Xjsr305=strict")
    }
}

tasks.withType<Test> {
    useJUnitPlatform()
}


tasks.named<Test>("test") {
    useJUnitPlatform {
        excludeTags("rabbitmq-integration", "postgres-integration")
    }
}

tasks.register<Test>("rabbitmqIntegrationTest") {
    description = "Valida topologia, roteamento e confirmações com RabbitMQ real em container temporário."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform {
        includeTags("rabbitmq-integration")
    }
    shouldRunAfter(tasks.test)
    outputs.upToDateWhen { false }
}


tasks.register<Test>("postgresIntegrationTest") {
    description = "Valida persistência, migrações, transações e métricas com PostgreSQL real temporário."
    group = "verification"
    testClassesDirs = sourceSets["test"].output.classesDirs
    classpath = sourceSets["test"].runtimeClasspath
    useJUnitPlatform { includeTags("postgres-integration") }
    shouldRunAfter(tasks.test)
    outputs.upToDateWhen { false }
}


jacoco {
    toolVersion = "0.8.16"
}

dependencyLocking {
    lockAllConfigurations()
    lockMode.set(LockMode.STRICT)
}

val coverageExecutions = files(
    layout.buildDirectory.file("jacoco/test.exec"),
    layout.buildDirectory.file("jacoco/rabbitmqIntegrationTest.exec"),
    layout.buildDirectory.file("jacoco/postgresIntegrationTest.exec"),
)

fun verifyCoverageInputs() {
    coverageExecutions.files.forEach { evidence ->
        check(evidence.isFile && evidence.length() > 0) {
            "Evidência de cobertura ausente ou vazia: ${evidence.name}"
        }
    }
    check(sourceSets.main.get().output.classesDirs.asFileTree.files.any { it.extension == "class" }) {
        "Classes de produção ausentes para verificar cobertura."
    }
}

tasks.register<JacocoReport>("ciCoverageReport") {
    group = "verification"
    description = "Combina cobertura dos testes comuns e da integração RabbitMQ sem excluir classes."
    dependsOn(tasks.classes)
    mustRunAfter(tasks.test, tasks.named("rabbitmqIntegrationTest"), tasks.named("postgresIntegrationTest"))
    setOnlyIf { true }
    executionData(coverageExecutions)
    sourceSets(sourceSets.main.get())
    reports {
        xml.required = true
        html.required = true
        csv.required = false
    }
    doFirst { verifyCoverageInputs() }
}

tasks.register<JacocoCoverageVerification>("ciCoverageVerification") {
    group = "verification"
    description = "Exige pelo menos 80% de linhas cobertas no serviço completo."
    dependsOn(tasks.named("ciCoverageReport"))
    setOnlyIf { true }
    executionData(coverageExecutions)
    sourceSets(sourceSets.main.get())
    violationRules {
        rule {
            limit {
                counter = "LINE"
                value = "COVEREDRATIO"
                minimum = BigDecimal("0.80")
            }
        }
    }
    doFirst {
        verifyCoverageInputs()
        check(layout.buildDirectory.file("reports/jacoco/ciCoverageReport/ciCoverageReport.xml").get().asFile.let { it.isFile && it.length() > 0 }) {
            "Relatório XML de cobertura ausente ou vazio."
        }
    }
}

tasks.register("qualityCheck") {
    group = "verification"
    description = "Executa testes comuns, integração real e gate global de cobertura."
    dependsOn(tasks.test, tasks.named("rabbitmqIntegrationTest"), tasks.named("postgresIntegrationTest"), tasks.named("ciCoverageVerification"))
}
