import org.jetbrains.compose.desktop.application.dsl.TargetFormat
import org.gradle.nativeplatform.platform.internal.DefaultNativePlatform
import org.jetbrains.kotlin.gradle.targets.js.webpack.KotlinWebpackRule

plugins {
    alias(libs.plugins.kotlin.multiplatform)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.jetbrains.compose)
    alias(libs.plugins.android.kotlin.multiplatform.library)
}

val javaVersion = libs.versions.java.get().toInt()
val nativePackageVersion = rootProject.version.toString()
    .substringBefore('-')
    .substringBefore('+')
    .let { version -> if (version == "0.0.0") "1.0.0" else version }
val hostOperatingSystem = DefaultNativePlatform.getCurrentOperatingSystem()
val windowsNotificationNativeSources = layout.projectDirectory.dir("src/jvmMain/native/windows-notifications")
val windowsNotificationNativeBuild = layout.buildDirectory.dir("native/windows-notifications")
val windowsNotificationResources = layout.buildDirectory.dir("generated/windows-notification-resources")
val macOsNotificationNativeSource = layout.projectDirectory.file(
    "src/jvmMain/native/macos-notifications/gromozeka_notifications.m"
)
val macOsNotificationNativeLibrary = layout.buildDirectory.file(
    "native/macos-notifications/libgromozeka-macos-notifications.dylib"
)
val macOsNotificationNativeOutputFile = macOsNotificationNativeLibrary.get().asFile
val macOsNotificationResources = layout.buildDirectory.dir("generated/macos-notification-resources")
val macOsJnaResourcePrefix = when (System.getProperty("os.arch")) {
    "aarch64", "arm64" -> "darwin-aarch64"
    "x86_64", "amd64" -> "darwin-x86-64"
    else -> "darwin-${System.getProperty("os.arch")}"
}

abstract class SkikoImportBridgeRule @javax.inject.Inject constructor(name: String) : KotlinWebpackRule(name) {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val loaderFile: RegularFileProperty

    @get:InputFile
    @get:PathSensitive(PathSensitivity.RELATIVE)
    abstract val runtimeFile: RegularFileProperty

    override fun loaders() = listOf(Loader(json(loaderFile.get().asFile.absolutePath)))
}

val configureWindowsNotificationNative by tasks.registering(Exec::class) {
    inputs.dir(windowsNotificationNativeSources)
    outputs.file(windowsNotificationNativeBuild.map { it.file("CMakeCache.txt") })
    if (hostOperatingSystem.isWindows) {
        commandLine(
            "cmake",
            "-S", windowsNotificationNativeSources.asFile.absolutePath,
            "-B", windowsNotificationNativeBuild.get().asFile.absolutePath,
            "-A", "x64",
        )
    } else {
        enabled = false
        commandLine("true")
    }
}

val buildWindowsNotificationNative by tasks.registering(Exec::class) {
    dependsOn(configureWindowsNotificationNative)
    inputs.dir(windowsNotificationNativeSources)
    outputs.file(windowsNotificationNativeBuild.map { it.file("Release/gromozeka-notifications.dll") })
    if (hostOperatingSystem.isWindows) {
        commandLine(
            "cmake",
            "--build", windowsNotificationNativeBuild.get().asFile.absolutePath,
            "--config", "Release",
        )
    } else {
        enabled = false
        commandLine("true")
    }
}

val stageWindowsNotificationResources by tasks.registering(Sync::class) {
    dependsOn(buildWindowsNotificationNative)
    enabled = hostOperatingSystem.isWindows
    from(windowsNotificationNativeBuild.map { it.file("Release/gromozeka-notifications.dll") })
    into(windowsNotificationResources.map { it.dir("win32-x86-64") })
}

val prepareMacOsNotificationNativeBuild by tasks.registering(Exec::class) {
    if (hostOperatingSystem.isMacOsX) {
        commandLine("mkdir", "-p", macOsNotificationNativeOutputFile.parentFile.absolutePath)
    } else {
        enabled = false
        commandLine("true")
    }
}

val buildMacOsNotificationNative by tasks.registering(Exec::class) {
    dependsOn(prepareMacOsNotificationNativeBuild)
    inputs.file(macOsNotificationNativeSource)
    outputs.file(macOsNotificationNativeOutputFile)
    if (hostOperatingSystem.isMacOsX) {
        commandLine(
            "xcrun",
            "clang",
            "-fobjc-arc",
            "-fblocks",
            "-dynamiclib",
            "-mmacosx-version-min=12.0",
            macOsNotificationNativeSource.asFile.absolutePath,
            "-framework", "AppKit",
            "-framework", "Foundation",
            "-Wl,-install_name,@rpath/libgromozeka-macos-notifications.dylib",
            "-o", macOsNotificationNativeOutputFile.absolutePath,
        )
    } else {
        enabled = false
        commandLine("true")
    }
}

val stageMacOsNotificationResources by tasks.registering(Sync::class) {
    dependsOn(buildMacOsNotificationNative)
    enabled = hostOperatingSystem.isMacOsX
    from(macOsNotificationNativeLibrary)
    into(macOsNotificationResources.map { it.dir(macOsJnaResourcePrefix) })
}

kotlin {
    jvmToolchain(javaVersion)
    compilerOptions {
        optIn.add("androidx.compose.material3.ExperimentalMaterial3Api")
        optIn.add("androidx.compose.ui.ExperimentalComposeUiApi")
        optIn.add("androidx.compose.foundation.ExperimentalFoundationApi")
        optIn.add("androidx.compose.ui.test.ExperimentalTestApi")
    }

    jvm {}
    iosArm64 {
        binaries.framework {
            baseName = "GromozekaPresentation"
            binaryOption("bundleId", "com.gromozeka.presentation")
            binaryOption("bundleShortVersionString", nativePackageVersion)
            binaryOption("bundleVersion", nativePackageVersion)
        }
    }
    iosSimulatorArm64 {
        binaries.framework {
            baseName = "GromozekaPresentation"
            binaryOption("bundleId", "com.gromozeka.presentation")
            binaryOption("bundleShortVersionString", nativePackageVersion)
            binaryOption("bundleVersion", nativePackageVersion)
        }
    }
    android {
        namespace = "com.gromozeka.presentation"
        compileSdk { version = release(37) { minorApiLevel = 1 } }
        minSdk = 24
        compilerOptions {
            jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        }
    }
    wasmJs {
        outputModuleName = "gromozeka"
        browser {
            val skikoImportBridgeLoader = layout.projectDirectory.file("webpack/skiko-import-bridge.cjs")
            val skikoImportBridgeRuntime = layout.projectDirectory.file("webpack/skiko-import-bridge-runtime.cjs")
            commonWebpackConfig {
                outputFileName = "gromozeka.js"
                rules.rule<SkikoImportBridgeRule>("skikoImportBridge") {
                    enabled.set(true)
                    test.set("/\\.import-object\\.mjs$/")
                    loaderFile.set(skikoImportBridgeLoader)
                    runtimeFile.set(skikoImportBridgeRuntime)
                }
            }
        }
        binaries.executable()
    }
    
    sourceSets {
        val commonMain by getting {
            dependencies {
                implementation(project(":device-telemetry"))
                implementation(project(":domain"))
                implementation(project(":remote-client"))
                implementation(libs.ktor.client.core)
                implementation(project(":shared"))

                implementation(compose.runtime)
                implementation(compose.foundation)
                implementation(compose.material3)
                implementation(compose.components.resources)

                implementation(libs.multiplatform.markdown.renderer.m3)
                implementation(libs.syntax.highlights)
                implementation(libs.kotlinx.datetime)
                implementation(libs.kotlinx.serialization.json)
                implementation(libs.kotlinx.coroutines.core)
                implementation(libs.qrose)
            }
        }

        val commonTest by getting {
            dependencies {
                implementation(kotlin("test"))
                implementation(libs.kotlinx.coroutines.test)
            }
        }

        val iosMain by creating {
            dependsOn(commonMain)
        }
        val iosArm64Main by getting {
            dependsOn(iosMain)
        }
        val iosSimulatorArm64Main by getting {
            dependsOn(iosMain)
        }

        val jvmMain by getting {
            resources.srcDir(windowsNotificationResources)
            resources.srcDir(macOsNotificationResources)
            dependencies {
                implementation(project(":application-updates"))
                implementation(project(":shared"))
                implementation(compose.desktop.currentOs)
                implementation(libs.jna)
                implementation(libs.jna.platform)
            }
        }

        val jvmTest by getting {
            dependencies {
                implementation(compose.desktop.currentOs)
                implementation(libs.compose.ui.test)
            }
        }

        val wasmJsMain by getting {
            dependencies {
                implementation(libs.kotlinx.browser)
            }
        }

        val androidMain by getting {
            dependencies {
                implementation(project(":application-updates"))
                implementation(libs.androidx.activity.compose)
            }
        }
    }
}

compose.resources {
    packageOfResClass = "com.gromozeka.presentation.resources"
}

java {
    toolchain {
        languageVersion = JavaLanguageVersion.of(javaVersion)
    }
}

tasks.withType<Test> {
    useJUnitPlatform()

    // Compose desktop UI tests render offscreen, but AWT/Swing still initialize at JVM startup.
    // Without these flags local smoke tests can briefly create a transient app that steals focus
    // and interrupts whoever is working at the machine. Headless mode must be enabled before the
    // test JVM starts, and macOS UIElement keeps that transient process from surfacing as a real app.
    systemProperty("java.awt.headless", "true")

    val currentOs = DefaultNativePlatform.getCurrentOperatingSystem()
    if (currentOs.isMacOsX) {
        jvmArgs("-Dapple.awt.UIElement=true")
    }

    System.getProperty("gromozeka.realModelProbe")?.let {
        systemProperty("gromozeka.realModelProbe", it)
    }
    System.getProperty("gromozeka.realModelProbe.subscriptionConfig")?.let {
        systemProperty("gromozeka.realModelProbe.subscriptionConfig", it)
    }
    System.getProperty("gromozeka.realModelProbe.caseFilter")?.let {
        systemProperty("gromozeka.realModelProbe.caseFilter", it)
    }
    System.getProperty("gromozeka.realModelProbe.modelName")?.let {
        systemProperty("gromozeka.realModelProbe.modelName", it)
    }

    System.getProperty("gromozeka.memory.e2e")?.let {
        systemProperty("gromozeka.memory.e2e", it)
    }
    System.getProperty("gromozeka.memory.e2e.subscriptionConfig")?.let {
        systemProperty("gromozeka.memory.e2e.subscriptionConfig", it)
    }
    System.getProperty("gromozeka.memory.e2e.caseFilter")?.let {
        systemProperty("gromozeka.memory.e2e.caseFilter", it)
    }
    System.getProperty("gromozeka.memory.e2e.modelName")?.let {
        systemProperty("gromozeka.memory.e2e.modelName", it)
    }
    System.getProperty("gromozeka.llm.cassette.mode")?.let {
        systemProperty("gromozeka.llm.cassette.mode", it)
    }
    System.getProperty("gromozeka.llm.cassette.dir")?.let {
        systemProperty("gromozeka.llm.cassette.dir", it)
    }
    System.getProperty("gromozeka.llm.cassette.reportUnused")?.let {
        systemProperty("gromozeka.llm.cassette.reportUnused", it)
    }
    System.getProperty("gromozeka.llm.cassette.deleteUnused")?.let {
        systemProperty("gromozeka.llm.cassette.deleteUnused", it)
    }
}

tasks.matching { it.name == "jvmProcessResources" }.configureEach {
    dependsOn(stageWindowsNotificationResources, stageMacOsNotificationResources)
}

compose.desktop {
    application {
        mainClass = "com.gromozeka.presentation.MainKt"
        jvmArgs += "-Dgromozeka.client.version=${project.version}"
        
        // Platform-specific JVM arguments based on build OS
        // GitHub Actions builds each platform separately, so this works correctly:
        // - macOS runner (macos-latest) → macOS-specific args
        // - Windows runner (windows-latest) → Windows-specific args
        // - Linux runner (ubuntu-latest) → Linux-specific args
        val currentOs = DefaultNativePlatform.getCurrentOperatingSystem()
        when {
            currentOs.isMacOsX -> {
                jvmArgs += listOf(
                    "-Xdock:name=Gromozeka",
                    "-Dapple.awt.application.appearance=system",
                    "-Djava.library.path=\$APP_DIR/native-libs"
                )
            }
            currentOs.isWindows -> {
                jvmArgs += listOf(
                    "-Djava.library.path=\$APP_DIR/native-libs",
                    "-Dfile.encoding=UTF-8"
                )
            }
            currentOs.isLinux -> {
                jvmArgs += listOf(
                    "-Djava.library.path=\$APP_DIR/native-libs",
                    "-Dfile.encoding=UTF-8"
                )
            }
        }
        
        nativeDistributions {
            targetFormats(
                TargetFormat.Dmg,
            )
            
            packageName = "Gromozeka"
            packageVersion = nativePackageVersion
            description = "Multi-armed AI agent for comprehensive task automation"
            copyright = "© 2024 Gromozeka Project"
            vendor = "Gromozeka"
            
            appResourcesRootDir.set(project.layout.projectDirectory.dir("src/jvmMain/resources"))
            licenseFile.set(rootProject.layout.projectDirectory.file("LICENSE"))
            includeAllModules = true
            // Preserve existing desktop font fallback when upgrading to Compose 1.13.
            stripJreFonts = false
            
            macOS {
                iconFile.set(project.file("packaging/macos/Gromozeka.icns"))
                packageBuildVersion = nativePackageVersion
                dmgPackageVersion = nativePackageVersion
                bundleID = "com.gromozeka.app"
                entitlementsFile.set(project.layout.projectDirectory.file("packaging/macos/entitlements.plist"))
                
                // macOS-specific JVM args (Dock, appearance) are set via OS detection above
                
                infoPlist {
                    extraKeysRawXml = """
                        <key>NSMicrophoneUsageDescription</key>
                        <string>Gromozeka needs microphone access for voice input and speech-to-text functionality</string>
                        <key>NSAccessibilityUsageDescription</key>
                        <string>Gromozeka may request accessibility access for future global hotkey functionality</string>
                        <key>NSInputMonitoringUsageDescription</key>
                        <string>Gromozeka may request input monitoring access for future global hotkey functionality</string>
                    """
                }
                
                signing {
                    sign.set(false)
                }
            }
            
            windows {
                iconFile.set(project.file("packaging/windows/Gromozeka.ico"))
                menuGroup = "Gromozeka"
                perUserInstall = true
                dirChooser = true
                upgradeUuid = "1e5a8b2c-3d4e-5f6a-7b8c-9d0e1f2a3b4c"
                console = false
                
                // Windows-specific JVM args are set via OS detection above
            }
        }
    }
}

@Suppress("UNCHECKED_CAST")
val localDevelopmentEnvironment =
    rootProject.extensions.extraProperties["gromozekaLocalDevelopmentEnvironment"]
        as Map<String, String>
val localDevelopmentClientHome = rootProject.layout.projectDirectory
    .dir("dev-data/client/.gromozeka-remote-client")
    .asFile.absolutePath
val configuredDevelopmentRemoteUrl = System.getProperty("gromozeka.remote.url")
    ?: System.getenv("GROMOZEKA_REMOTE_URL")
    ?: providers.gradleProperty("gromozeka.defaultRemoteUrl").orNull
    ?: (System.getenv("GROMOZEKA_REMOTE_PORT")
        ?.takeIf(String::isNotBlank)
        ?: localDevelopmentEnvironment["GROMOZEKA_REMOTE_PORT"])
        ?.let { "ws://127.0.0.1:$it/ws" }
    ?: "ws://127.0.0.1:8765/ws"

tasks.register("removeJarSignatures") {
    description = "Remove signature files from JAR to prevent SecurityException"
    group = "build"
    
    dependsOn("packageUberJarForCurrentOS")
    
    val jarDir = layout.buildDirectory.dir("compose/jars")
    inputs.dir(jarDir)
    
    doLast {
        val jarsDir = jarDir.get().asFile
        val jarFiles = jarsDir.listFiles { _, name -> name.endsWith(".jar") } ?: emptyArray()
        
        if (jarFiles.isEmpty()) {
            logger.warn("No JAR files found in ${jarsDir.absolutePath}")
            return@doLast
        }
        
        jarFiles.forEach { jarFile ->
            logger.lifecycle("Removing signature files from: ${jarFile.name}")
            
            try {
                val process = ProcessBuilder(
                    "zip", "-d", jarFile.absolutePath,
                    "META-INF/*.SF", "META-INF/*.DSA", "META-INF/*.RSA"
                ).start()
                
                val exitCode = process.waitFor()
                when (exitCode) {
                    0 -> logger.info("Successfully removed signature files from ${jarFile.name}")
                    12 -> logger.info("No signature files found in ${jarFile.name} (expected)")
                    else -> logger.warn("zip command returned exit code $exitCode for ${jarFile.name}")
                }
            } catch (e: Exception) {
                logger.error("Failed to remove signatures from ${jarFile.name}: ${e.message}")
            }
        }
    }
}

tasks.withType<JavaExec>().matching { it.name == "run" }.configureEach {
    systemProperty("gromozeka.project.root", rootProject.projectDir.absolutePath)
    systemProperty("gromozeka.remote.url", configuredDevelopmentRemoteUrl)
    if (localDevelopmentEnvironment.isNotEmpty()) {
        fun localValue(name: String): String =
            System.getenv(name)?.takeIf(String::isNotBlank)
                ?: localDevelopmentEnvironment.getValue(name)

        environment("GROMOZEKA_DEV_SLOT", localValue("GROMOZEKA_DEV_SLOT"))
        environment("GROMOZEKA_REMOTE_PORT", localValue("GROMOZEKA_REMOTE_PORT"))
        environment("GROMOZEKA_POSTGRES_PORT", localValue("GROMOZEKA_POSTGRES_PORT"))
        environment("GROMOZEKA_MODE", System.getenv("GROMOZEKA_MODE") ?: "dev")
        environment(
            "GROMOZEKA_CLIENT_HOME",
            System.getenv("GROMOZEKA_CLIENT_HOME")
                ?: localDevelopmentClientHome,
        )
    }
}

// Enable zip64 for large JAR files (> 65535 entries)
tasks.withType<Zip>().configureEach {
    isZip64 = true
}
