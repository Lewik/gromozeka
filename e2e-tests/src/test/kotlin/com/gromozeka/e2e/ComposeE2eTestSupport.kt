package com.gromozeka.e2e

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.isRoot
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.printToString
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.gromozeka.presentation.AppComponents
import com.gromozeka.presentation.ui.ClientPlatform
import com.gromozeka.presentation.ui.GromozekaApp
import com.gromozeka.presentation.ui.UiTestTag
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardOpenOption
import org.jetbrains.skia.Image
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

@OptIn(ExperimentalTestApi::class)
internal fun runGromozekaUiTest(
    scenarioName: String,
    forceCompactLayout: Boolean = false,
    clientPlatform: ClientPlatform = ClientPlatform.DESKTOP,
    viewportWidth: Int = 1280,
    viewportHeight: Int = 800,
    isolatedServer: Boolean = false,
    configureComponents: (AppComponents) -> AppComponents = { it },
    block: ComposeUiTest.(E2eClient) -> Unit,
) {
    E2eEnvironment.openClient(isolatedServer).use { client ->
        val appComponents = configureComponents(client.components)
        runDesktopComposeUiTest(width = viewportWidth, height = viewportHeight) {
            setContent {
                GromozekaApp(
                    appComponents = appComponents,
                    skipLoadingScreen = true,
                    forceCompactLayout = forceCompactLayout,
                    clientPlatform = clientPlatform,
                )
            }
            try {
                waitForTag(UiTestTag.AppRoot)
                block(client)
            } catch (error: Throwable) {
                mainClock.autoAdvance = false
                runCatching {
                    writeSemanticsSnapshot(scenarioName, onAllNodes(isRoot(), useUnmergedTree = true).printToString())
                }.onFailure(error::addSuppressed)
                throw error
            }
        }
    }
}

internal fun ComposeUiTest.waitForTag(tag: UiTestTag, timeoutMillis: Long = 30_000) {
    waitUntil(timeoutMillis = timeoutMillis) {
        onAllNodesWithTag(tag.value, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
    }
    onNodeWithTag(tag.value, useUnmergedTree = true).assertExists()
}

/** Network polling must not block the Compose test dispatcher that delivers client callbacks. */
internal fun ComposeUiTest.waitUntilRemote(timeoutMillis: Long = 30_000, predicate: suspend () -> Boolean) {
    val pollingScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    try {
        val result = pollingScope.async {
            withTimeout(timeoutMillis) {
                while (!predicate()) delay(20)
            }
        }
        waitUntil(timeoutMillis = timeoutMillis) { result.isCompleted }
        runBlocking { result.await() }
    } finally {
        pollingScope.cancel()
    }
}

internal fun ComposeUiTest.saveScreenshot(scenarioName: String) {
    val directory = Path.of(checkNotNull(System.getProperty("gromozeka.e2e.artifactsDir"))).resolve("screenshots")
    Files.createDirectories(directory)
    Image.makeFromBitmap(onNodeWithTag(UiTestTag.AppRoot.value).captureToImage().asSkiaBitmap()).use { image ->
        checkNotNull(image.encodeToData()).use { data ->
            Files.write(directory.resolve("$scenarioName.png"), data.bytes)
        }
    }
}

private fun writeSemanticsSnapshot(scenarioName: String, content: String) {
    val directory = Path.of(
        System.getProperty("gromozeka.e2e.artifactsDir")
            ?: error("gromozeka.e2e.artifactsDir is not configured")
    ).resolve("failures")
    Files.createDirectories(directory)
    Files.writeString(
        directory.resolve("$scenarioName-${ProcessHandle.current().pid()}.semantics.txt"),
        content,
        StandardOpenOption.CREATE,
        StandardOpenOption.TRUNCATE_EXISTING,
    )
}
