package com.gromozeka.presentation.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asSkiaBitmap
import androidx.compose.ui.graphics.toPixelMap
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.captureToImage
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.User
import com.gromozeka.presentation.ui.session.ConversationActivity
import com.gromozeka.presentation.ui.session.ConversationActivityPresentation
import com.gromozeka.presentation.ui.session.ConversationIndicatorState
import com.gromozeka.presentation.ui.session.ConversationPressure
import java.io.File
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Instant
import org.jetbrains.skia.Image

class ConversationTabSwitcherDialogTest {
    @Test
    fun appearsAndDisappearsWithoutATransition() = runDesktopComposeUiTest(width = 800, height = 480) {
        val open = mutableStateOf(false)
        val now = Instant.parse("2026-01-01T00:00:00Z")
        val conversations = listOf("Release coordination", "Runtime test results").mapIndexed { index, title ->
            Conversation(
                id = Conversation.Id("conversation-$index"),
                projectId = Project.Id("project"),
                participants = setOf(Conversation.Participant.User(User.Id("user"))),
                displayName = title,
                currentThread = Conversation.Thread.Id("thread-$index"),
                createdAt = now,
                updatedAt = now,
            )
        }.associateBy { it.id }
        val order = conversations.keys.toList()
        val selection = ConversationTabSwitcher.Selection(order.first(), order, order.last())
        val activities = order.associateWith { id ->
            ConversationActivityPresentation(
                ConversationIndicatorState(ConversationActivity.READY, ConversationPressure.NORMAL,
                    id == selection.highlighted, false, emptySet()),
                "Ready", canControl = false, modelRequest = null,
            )
        }
        setContent {
            MaterialTheme {
                Box(Modifier.fillMaxSize().background(Color.White).testTag("workspace"))
                if (open.value) {
                    ConversationTabSwitcherDialog(selection, conversations, activities,
                        onSelect = { open.value = false }, onCancel = { open.value = false }, onPreviewKey = null)
                }
            }
        }
        val workspace = onNodeWithTag("workspace")
        fun scrimPixel() = workspace.captureToImage().toPixelMap()[12, 12]
        val background = scrimPixel()
        mainClock.autoAdvance = false
        runOnIdle { open.value = true }
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        onNodeWithTag("conversation-tab-switcher-item:${selection.highlighted.value}").assertIsSelected()
        val firstVisibleScrim = scrimPixel()
        mainClock.advanceTimeBy(250)
        val shownScrim = scrimPixel()
        assertNotEquals(background, shownScrim)
        assertEquals(shownScrim, firstVisibleScrim, "The opening scrim should not fade in")

        val screenshot = File("build/test-screenshots/conversation-tab-switcher.png")
        screenshot.parentFile.mkdirs()
        Image.makeFromBitmap(workspace.captureToImage().asSkiaBitmap()).use { image ->
            checkNotNull(image.encodeToData()).use { data -> screenshot.writeBytes(data.bytes) }
        }

        runOnIdle { open.value = false }
        mainClock.advanceTimeByFrame()
        mainClock.advanceTimeByFrame()
        assertEquals(background, scrimPixel(), "The closing dialog should not leave a fading scrim")
    }
}
