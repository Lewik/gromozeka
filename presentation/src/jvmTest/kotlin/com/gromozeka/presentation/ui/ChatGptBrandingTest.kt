package com.gromozeka.presentation.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.io.File
import kotlin.test.Test
import org.jetbrains.skia.Image

@OptIn(ExperimentalTestApi::class)
class ChatGptBrandingTest {
    @Test
    fun `official ChatGPT mark remains visible on light and dark sign-in buttons`() {
        listOf(false, true).forEach { dark ->
            runDesktopComposeUiTest(width = 420, height = 160) {
                setContent {
                    MaterialTheme(colorScheme = if (dark) darkColorScheme() else lightColorScheme()) {
                        ChatGptSignInButton(
                            label = "Continue with ChatGPT",
                            enabled = true,
                            onClick = {},
                        )
                    }
                }

                val button = onNodeWithTag("siwc-sign-in")
                    .assertIsDisplayed()
                    .assertHasClickAction()
                onNodeWithTag("siwc-sign-in-logo", useUnmergedTree = true).assertIsDisplayed()
                onNodeWithText("Continue with ChatGPT").assertIsDisplayed()

                val file = File("build/test-screenshots/chatgpt-sign-in-${if (dark) "dark" else "light"}.png")
                file.parentFile.mkdirs()
                Image.makeFromBitmap(button.captureToImage().asSkiaBitmap()).use { image ->
                    checkNotNull(image.encodeToData()).use { data -> file.writeBytes(data.bytes) }
                }
            }
        }
    }
}
