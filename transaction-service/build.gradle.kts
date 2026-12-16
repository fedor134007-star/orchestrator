import org.springframework.boot.gradle.tasks.bundling.BootJar

/*
 * transaction-service (модуль 3): кошельки и транзакции.
 *
 *  • Spring MVC + Spring Data JPA (блокирующий JDBC), Boot 4.0.7 / Java 25 — как в остальном монорепозитории;
 *  • контракт-first: openapi/transaction-service.yaml → серверные интерфейсы (delegatePattern)
 *    генерируются CLI-ядром openapi-generator 7.26.0 (gradle-плагин не умеет useSpringBoot4);
 *  • Flyway — миграции схемы;
 *  • Kafka — асинхронная финализация deposit/withdrawal;
 *  • outbox_events — исходящие события пишутся в одной транзакции с доменными изменениями.
 */

plugins {
    java
    jacoco
    id("org.springframework.boot") version "4.0.7"
    id("io.spring.dependency-management") version "1.1.7"
    id("maven-publish")
}

group = "net.example"
version = "1.0.0-SNAPSHOT"
description = "Transaction Service API: wallets, transactions, Kafka finalization"

val openApiGeneratorVersion = "7.26.0"
val logstashEncoderVersion = "9.0"

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(25)
    }
}

repositories {
    mavenCentral()
}

// ============================================================
// OpenAPI generation
// ============================================================

val openApiGeneratorCli: Configuration by configurations.creating

val specFile = layout.projectDirectory.file("openapi/transaction-service.yaml")
val serverGenDir = layout.buildDirectory.dir("generated/openapi/server")
val serverJavaDir = serverGenDir.map { it.dir("src/main/java") }
val clientGenDir = layout.buildDirectory.dir("generated/openapi/client")
val clientJavaDir = clientGenDir.map { it.dir("src/main/java") }

sourceSets.named("main") {
    java.srcDir(serverJavaDir)
}

// Клиентский код живёт в отдельном source set: он компилируется без основного кода
// и упаковывается в самостоятельный артефакт transaction-service-client.
val clientSourceSet = sourceSets.create("client") {
    java.srcDir(clientJavaDir)
}

// ============================================================
// Dependencies
// ============================================================

dependencies {
    openApiGeneratorCli("org.openapitools:openapi-generator-cli:$openApiGeneratorVersion")

    // WEB
    implementation("org.springframework.boot:spring-boot-starter-web")
    implementation("org.springframework.boot:spring-boot-starter-security")
    implementation("org.springframework.boot:spring-boot-starter-oauth2-resource-server")
    implementation("org.springframework.boot:spring-boot-starter-validation")

    // PERSISTENCE
    implementation("org.springframework.boot:spring-boot-starter-data-jpa")
    implementation("org.springframework.boot:spring-boot-starter-flyway")
    implementation("org.flywaydb:flyway-core")
    implementation("org.flywaydb:flyway-database-postgresql")
    runtimeOnly("org.postgresql:postgresql")

    // SHARDING (Apache ShardingSphere JDBC)
    implementation("org.apache.shardingsphere:shardingsphere-jdbc:5.5.2")
    implementation("org.apache.shardingsphere:shardingsphere-transaction-xa-core:5.5.2")

    // KAFKA
    implementation("org.springframework.boot:spring-boot-starter-kafka")
    implementation("io.apicurio:apicurio-registry-serdes-avro-serde:2.6.9.Final")

    // OBSERVABILITY
    implementation("org.springframework.boot:spring-boot-starter-opentelemetry")
    implementation("org.springframework.boot:spring-boot-starter-actuator")
    runtimeOnly("io.micrometer:micrometer-registry-prometheus")
    implementation("net.logstash.logback:logstash-logback-encoder:$logstashEncoderVersion")

    // CLIENT (публикуемый артефакт transaction-service-client)
    "clientImplementation"("org.springframework.boot:spring-boot-starter-restclient")
    "clientImplementation"("org.springframework.boot:spring-boot-starter-validation")

    // TEST
    testImplementation("org.springframework.boot:spring-boot-starter-test")
    testImplementation("org.springframework.boot:spring-boot-webmvc-test")
    testImplementation("org.springframework.boot:spring-boot-testcontainers")
    testImplementation("org.testcontainers:testcontainers-postgresql")
    testImplementation("org.testcontainers:testcontainers-junit-jupiter")
    testImplementation("org.springframework.kafka:spring-kafka-test")
    testImplementation("org.springframework.security:spring-security-test")
    testRuntimeOnly("org.junit.platform:junit-platform-launcher")
}

// ============================================================
// Generation tasks
// ============================================================

fun JavaExec.removeGeneratedNoise(outDir: String) {
    doLast {
        listOf(
            "$outDir/pom.xml",
            "$outDir/README.md",
            "$outDir/.openapi-generator",
            "$outDir/.openapi-generator-ignore",
            "$outDir/src/test",
            "$outDir/src/main/resources",
            "$outDir/src/main/java/org"
        ).forEach { project.delete(it) }
    }
}

val generateServerApi by tasks.registering(JavaExec::class) {
    group = "openapi"
    description = "Генерирует серверные интерфейсы transaction-service в build/generated/openapi/server"

    classpath = openApiGeneratorCli
    mainClass.set("org.openapitools.codegen.OpenAPIGenerator")

    inputs.file(specFile)
    outputs.dir(serverGenDir)

    val outDir = serverGenDir.get().asFile.absolutePath
    args(
        "generate",
        "-g", "spring",
        "-i", specFile.asFile.absolutePath,
        "-o", outDir,
        "--global-property", "apiDocs=false,modelDocs=false,apiTests=false,modelTests=false",
        "-p", "library=spring-boot," +
                "reactive=false," +
                "annotationLibrary=none," +
                "documentationProvider=none," +
                "interfaceOnly=false," +
                "delegatePattern=true," +
                "useSpringBoot4=true," +
                "useBeanValidation=true," +
                "openApiNullable=false," +
                "useTags=true," +
                "apiPackage=net.example.transaction.api," +
                "modelPackage=net.example.transaction.dto"
    )

    doFirst { project.delete(outDir) }
    removeGeneratedNoise(outDir)
}

val generateClientApi by tasks.registering(JavaExec::class) {
    group = "openapi"
    description = "Генерирует клиент transaction-service-client в build/generated/openapi/client"

    classpath = openApiGeneratorCli
    mainClass.set("org.openapitools.codegen.OpenAPIGenerator")

    inputs.file(specFile)
    outputs.dir(clientGenDir)

    val outDir = clientGenDir.get().asFile.absolutePath
    args(
        "generate",
        "-g", "spring",
        "-i", specFile.asFile.absolutePath,
        "-o", outDir,
        "--global-property", "apiDocs=false,modelDocs=false,apiTests=false,modelTests=false",
        "-p", "library=spring-http-interface," +
                "useSpringBoot4=true," +
                "useBeanValidation=true," +
                "openApiNullable=false," +
                "useTags=true," +
                "apiPackage=net.example.transaction.client.api," +
                "modelPackage=net.example.transaction.dto"
    )

    doFirst { project.delete(outDir) }
    removeGeneratedNoise(outDir)
}

tasks.named<JavaCompile>("compileJava") {
    dependsOn(generateServerApi)
}

tasks.named<JavaCompile>("compileClientJava") {
    dependsOn(generateClientApi)
}

// ============================================================
// Артефакт
// ============================================================

tasks.named<BootJar>("bootJar") {
    archiveFileName.set("transaction-service.jar")
}

tasks.named<Jar>("jar") {
    enabled = false
}

tasks.withType<Test> {
    useJUnitPlatform()
}


// ============================================================
// Публикуемый клиентский артефакт
// ============================================================

val clientJar by tasks.registering(Jar::class) {
    group = "build"
    description = "Собирает transaction-service-client"
    archiveBaseName.set("transaction-service-client")
    archiveClassifier.set("")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    from(clientSourceSet.output)
    dependsOn(tasks.named("clientClasses"))
}

val clientSourcesJar by tasks.registering(Jar::class) {
    group = "build"
    description = "Собирает transaction-service-client-sources"
    archiveBaseName.set("transaction-service-client")
    archiveClassifier.set("sources")
    destinationDirectory.set(layout.buildDirectory.dir("libs"))
    from(clientSourceSet.allSource)
    dependsOn(generateClientApi)
}

tasks.named("assemble") {
    dependsOn(clientJar, clientSourcesJar)
}

// ============================================================
// Nexus publishing
// ============================================================

val dotEnv: Map<String, String> = file(".env")
    .takeIf { it.exists() }
    ?.readLines()
    ?.mapNotNull { line ->
        val trimmed = line.trim()
        if (trimmed.isEmpty() || trimmed.startsWith("#") || !trimmed.contains("=")) null
        else trimmed.substringBefore("=").trim() to trimmed.substringAfter("=").trim()
    }
    ?.toMap()
    ?: emptyMap()

fun envOrProperty(name: String, default: String? = null): String? =
    System.getenv(name) ?: System.getProperty(name) ?: dotEnv[name] ?: default

val nexusBaseUrl = envOrProperty("NEXUS_BASE_URL", "http://localhost:8081/repository")!!
val nexusUsername = envOrProperty("NEXUS_USERNAME", "admin")
val nexusPassword = envOrProperty("NEXUS_PASSWORD", "admin")
val isSnapshotVersion = version.toString().endsWith("-SNAPSHOT")

publishing {
    publications {
        create<MavenPublication>("transactionServiceClient") {
            artifactId = "transaction-service-client"
            artifact(clientJar)
            artifact(clientSourcesJar)

            pom {
                name.set("transaction-service-client")
                description.set("OpenAPI generated client for transaction-service")
                withXml {
                    val root = asNode()
                    val existingNodes = root.children()
                        .filterIsInstance<groovy.util.Node>()
                        .map { it.name().toString() }
                        .toSet()

                    if ("dependencyManagement" !in existingNodes) {
                        val bom = root.appendNode("dependencyManagement")
                            .appendNode("dependencies")
                            .appendNode("dependency")
                        bom.appendNode("groupId", "org.springframework.boot")
                        bom.appendNode("artifactId", "spring-boot-dependencies")
                        bom.appendNode("version", "4.0.7")
                        bom.appendNode("type", "pom")
                        bom.appendNode("scope", "import")
                    }

                    if ("dependencies" !in existingNodes) {
                        val dependenciesNode = root.appendNode("dependencies")
                        listOf(
                            "org.springframework.boot" to "spring-boot-starter-restclient",
                            "org.springframework.boot" to "spring-boot-starter-validation"
                        ).forEach { (groupId, artifactId) ->
                            val dependency = dependenciesNode.appendNode("dependency")
                            dependency.appendNode("groupId", groupId)
                            dependency.appendNode("artifactId", artifactId)
                        }
                    }
                }
            }
        }
    }

    repositories {
        maven {
            name = if (isSnapshotVersion) "nexusSnapshots" else "nexusReleases"
            url = uri("$nexusBaseUrl/${if (isSnapshotVersion) "maven-snapshots" else "maven-releases"}")
            isAllowInsecureProtocol = true
            credentials {
                username = nexusUsername
                password = nexusPassword
            }
        }
    }
}
