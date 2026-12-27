import java.net.URI

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.spring)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.spring.boot)
    alias(libs.plugins.spring.dependency.management)
    application
}

extra["kotlin.version"] = libs.versions.kotlin.get()
extra["kotlin-serialization.version"] = libs.versions.kotlinx.serialization.get()
extra["kotlin-coroutines.version"] = libs.versions.kotlinx.coroutines.get()
extra["flyway.version"] = libs.versions.flyway.get()
extra["hikaricp.version"] = libs.versions.hikaricp.get()
extra["postgresql.version"] = libs.versions.postgresql.get()

val javaVersion = libs.versions.java.get().toInt()

kotlin {
    jvmToolchain(javaVersion)
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(javaVersion)
    }
}

dependencies {
    implementation(project(":domain"))
    implementation(project(":state-sync"))
    implementation(project(":remote-protocol"))
    implementation(project(":application"))
    implementation(project(":infrastructure-db"))
    implementation(project(":infrastructure-ai"))
    implementation(project(":infrastructure-ai:openai-subscription"))

    implementation(libs.spring.boot.starter)
    implementation(libs.spring.boot.starter.webmvc)
    implementation(libs.spring.boot.starter.websocket)
    implementation(libs.spring.boot.starter.security)
    implementation(libs.mcp.java.sdk)
    // Framework OAuth protocol + MCP registration helpers, without Spring AI auto-configuration.
    implementation(libs.mcp.authorization.server)
    implementation(libs.spring.jdbc)
    implementation(libs.httpclient5)
    implementation(libs.kotlinx.coroutines.reactor)
    implementation(libs.ktor.serialization.kotlinx.json)
    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.commonmark)
    implementation(libs.json.schema.validator)
    implementation(libs.jackson.module.kotlin)
    testImplementation(libs.mcp.kotlin.sdk.client)
    implementation(libs.klog)
    implementation(libs.spring.security.crypto)
    implementation(libs.bouncycastle.provider)

    testImplementation(project(":remote-client"))
    testImplementation(project(":worker-runtime"))
    testImplementation(libs.spring.boot.starter.test)
    testImplementation(libs.flyway.core)
    testImplementation(libs.exposed.jdbc)
    testImplementation(libs.hikaricp)
    // Fake protocol peers for the unchanged Ktor Worker/client transport tests only.
    testImplementation(platform(libs.ktor.bom))
    testImplementation(libs.ktor.server.test.host)
    testImplementation(libs.ktor.server.websockets)
    testImplementation(libs.ktor.server.cio)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.kotlinx.datetime)
    testImplementation(kotlin("test"))
}

application {
    mainClass.set("com.gromozeka.server.GromozekaServerMainKt")
}

@Suppress("UNCHECKED_CAST")
val localDevelopmentEnvironment =
    rootProject.extensions.extraProperties["gromozekaLocalDevelopmentEnvironment"]
        as Map<String, String>
val localDevelopmentHome = rootProject.layout.projectDirectory
    .dir("dev-data/client/.gromozeka")
    .asFile.absolutePath

tasks.named<org.springframework.boot.gradle.tasks.bundling.BootJar>("bootJar") {
    archiveFileName.set("gromozeka-server.jar")
    manifest {
        attributes["Implementation-Version"] = project.version
    }
}

tasks.withType<JavaExec>().matching { it.name == "run" || it.name == "bootRun" }.configureEach {
    systemProperty("gromozeka.project.root", rootProject.projectDir.absolutePath)
    if (localDevelopmentEnvironment.isNotEmpty()) {
        fun localValue(name: String): String =
            System.getenv(name)?.takeIf(String::isNotBlank)
                ?: localDevelopmentEnvironment.getValue(name)

        val postgresPort = localValue("GROMOZEKA_POSTGRES_PORT")
        environment("GROMOZEKA_DEV_SLOT", localValue("GROMOZEKA_DEV_SLOT"))
        environment("GROMOZEKA_REMOTE_PORT", localValue("GROMOZEKA_REMOTE_PORT"))
        environment("GROMOZEKA_POSTGRES_PORT", postgresPort)
        environment("GROMOZEKA_MODE", System.getenv("GROMOZEKA_MODE") ?: "dev")
        environment(
            "GROMOZEKA_HOME",
            System.getenv("GROMOZEKA_HOME")
                ?: localDevelopmentHome,
        )
        environment(
            "GROMOZEKA_POSTGRES_JDBC_URL",
            System.getenv("GROMOZEKA_POSTGRES_JDBC_URL")
                ?: "jdbc:postgresql://127.0.0.1:$postgresPort/gromozeka",
        )
        environment(
            "GROMOZEKA_WORKER_ENROLLMENT_ENABLED",
            System.getenv("GROMOZEKA_WORKER_ENROLLMENT_ENABLED") ?: "true",
        )
    }
}

distributions {
    named("boot") {
        distributionBaseName.set(project.name)
    }
}

listOf("startScripts", "installDist", "distZip", "distTar").forEach { taskName ->
    tasks.named(taskName) {
        enabled = false
    }
}

val longMemEvalDataFiles = mapOf(
    "longmemeval_oracle.json" to
        "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_oracle.json",
    "longmemeval_s_cleaned.json" to
        "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_s_cleaned.json",
    "longmemeval_m_cleaned.json" to
        "https://huggingface.co/datasets/xiaowu0162/longmemeval-cleaned/resolve/main/longmemeval_m_cleaned.json",
)

tasks.register("downloadLongMemEvalData") {
    group = "verification"
    description = "Downloads official LongMemEval cleaned JSON files into .sources/longmemeval/data."

    doLast {
        val dataDirectory = rootProject.layout.projectDirectory.dir(".sources/longmemeval/data").asFile
        dataDirectory.mkdirs()
        longMemEvalDataFiles.forEach { (fileName, url) ->
            val target = dataDirectory.resolve(fileName)
            if (target.exists()) {
                logger.lifecycle("LongMemEval data already exists: ${target.absolutePath}")
            } else {
                logger.lifecycle("Downloading $fileName")
                URI(url).toURL().openStream().use { input ->
                    target.outputStream().use { output ->
                        input.copyTo(output)
                    }
                }
            }
        }
    }
}

tasks.named("processTestResources") {
    doNotTrackState("LongMemEval record-missing test runs update LLM cassette test resources while tests execute.")
}

tasks.withType<Test> {
    dependsOn(rootProject.tasks.named("preparePythonRuntime"))
    systemProperty("gromozeka.project.root", rootProject.projectDir.absolutePath)
    useJUnitPlatform()
    inputs.property(
        "postgresRuntimeTestEnabled",
        providers.environmentVariable("GROMOZEKA_POSTGRES_RUNTIME_TEST").map { it == "true" }.orElse(false),
    )

    if (providers.environmentVariable("GROMOZEKA_ANDROID_LIFECYCLE_TEST").orNull == "true") {
        outputs.upToDateWhen { false }
        testLogging.showStandardStreams = true
    }

    if (providers.environmentVariable("GROMOZEKA_SLOT_CLAUDE_SMOKE").orNull == "true") {
        outputs.upToDateWhen { false }
        testLogging.showStandardStreams = true
    }

    val isLongMemEvalRun = providers.systemProperty("gromozeka.longmemeval")
        .map { it == "true" }
        .orElse(false)
        .get()
    val isMemoryE2eRun = providers.systemProperty("gromozeka.memory.e2e")
        .map { it == "true" }
        .orElse(false)
        .get()
    if (isLongMemEvalRun || isMemoryE2eRun) {
        notCompatibleWithConfigurationCache("Memory real-model tests consume run-specific system properties and write cassette resources.")
        outputs.upToDateWhen { false }
    }
    if (isLongMemEvalRun) {
        reports.junitXml.required.set(false)
        reports.html.required.set(false)
    }

    fun passSystemProperty(name: String) {
        providers.systemProperty(name).orNull?.let { value ->
            systemProperty(name, value)
        }
    }

    passSystemProperty("gromozeka.memory.e2e")
    passSystemProperty("gromozeka.memory.e2e.subscriptionConfig")
    passSystemProperty("gromozeka.memory.e2e.caseFilter")
    passSystemProperty("gromozeka.memory.e2e.modelName")
    passSystemProperty("gromozeka.memory.e2e.websocketResponseTimeoutMs")
    passSystemProperty("gromozeka.memory.e2e.websocketTransportTimeoutMs")
    passSystemProperty("gromozeka.memory.e2e.turnCompletionTimeoutMs")
    passSystemProperty("gromozeka.memory.e2e.memoryLlmStageTimeoutMs")

    passSystemProperty("gromozeka.longmemeval")
    passSystemProperty("gromozeka.longmemeval.data")
    passSystemProperty("gromozeka.longmemeval.limit")
    passSystemProperty("gromozeka.longmemeval.offset")
    passSystemProperty("gromozeka.longmemeval.caseFilter")
    passSystemProperty("gromozeka.longmemeval.type")
    passSystemProperty("gromozeka.longmemeval.sample")
    passSystemProperty("gromozeka.longmemeval.modelName")
    passSystemProperty("gromozeka.longmemeval.readPlannerModelName")
    passSystemProperty("gromozeka.longmemeval.readPlannerReasoningEffort")
    passSystemProperty("gromozeka.longmemeval.readSelectorModelName")
    passSystemProperty("gromozeka.longmemeval.readSelectorReasoningEffort")
    passSystemProperty("gromozeka.longmemeval.readAnswerModelName")
    passSystemProperty("gromozeka.longmemeval.readAnswerReasoningEffort")
    passSystemProperty("gromozeka.longmemeval.subscriptionConfig")
    passSystemProperty("gromozeka.longmemeval.websocketResponseTimeoutMs")
    passSystemProperty("gromozeka.longmemeval.websocketTransportTimeoutMs")
    passSystemProperty("gromozeka.longmemeval.evalLlmTimeoutMs")
    passSystemProperty("gromozeka.longmemeval.evalLlmMaxAttempts")
    passSystemProperty("gromozeka.longmemeval.memoryLlmStageTimeoutMs")
    passSystemProperty("gromozeka.longmemeval.memoryLlmMaxAttempts")
    passSystemProperty("gromozeka.longmemeval.memoryParallelism")

    passSystemProperty("gromozeka.ai.openai-subscription.websocket-response-timeout-ms")
    passSystemProperty("gromozeka.ai.openai-subscription.websocket-transport-timeout-ms")
    passSystemProperty("gromozeka.memory.llm.timeoutMs")

    passSystemProperty("gromozeka.llm.cassette.mode")
    passSystemProperty("gromozeka.llm.cassette.dir")
    passSystemProperty("gromozeka.llm.cassette.reportUnused")
    passSystemProperty("gromozeka.llm.cassette.deleteUnused")
    passSystemProperty("gromozeka.llm.cassette.writeMissDebug")
}
