package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.asAwtTransferable
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.v2.runDesktopComposeUiTest
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import kotlinx.coroutines.flow.flowOf
import kotlin.test.assertTrue
import kotlin.test.assertNull
import androidx.compose.material3.Text
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.*
import com.gromozeka.domain.model.ai.*
import com.gromozeka.domain.service.*
import com.gromozeka.domain.tool.AgentPreloadedTools
import com.gromozeka.domain.tool.ToolAccessPolicy
import com.gromozeka.domain.visual.*
import com.gromozeka.presentation.services.translation.data.EnglishTranslation
import com.gromozeka.presentation.ui.UiTestTag
import com.gromozeka.presentation.ui.viewmodel.PendingUserMessage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertSame
import kotlin.time.Instant

class ConversationRuntimePanelUiTest {
    private val translation = EnglishTranslation()

    @Test
    fun runtimeTextCanBeCopiedAndAgentTabsStillAcceptMouseClicks() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val fixture = Fixture()
        val clipboard = MemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Box(Modifier.fillMaxSize().testTag("selection-host")) { fixture.Panel(null) }
            }
        }
        selectText(onNodeWithText("Model A", useUnmergedTree = true))
        copySelection()
        runOnIdle { assertEquals("Model A", clipboard.text) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).performMouseInput { click(center) }
        onNodeWithText("Model B", useUnmergedTree = true).assertExists()
        selectText(onNodeWithText("Model B", useUnmergedTree = true))
        copySelection()
        runOnIdle { assertEquals("Model B", clipboard.text) }
    }

    @Test
    fun visualSelectionSpansParagraphsWithoutBreakingFieldsMenusAndActions() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val fixture = Fixture()
        val visual = selectableVisual(fixture.conversationId)
        val draft = VisualFormDraft(visual)
        val service = SelectionVisualService()
        val clipboard = MemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Box(Modifier.fillMaxSize().testTag("selection-host")) {
                    fixture.Panel(null, visuals = listOf(visual), selectedVisualId = visual.id,
                        visualContent = { VisualContent(it, draft, service) })
                }
            }
        }
        selectText(onNodeWithTag("visual-element-first", useUnmergedTree = true), onNodeWithTag("visual-element-second", useUnmergedTree = true))
        copySelection()
        runOnIdle {
            val copied = clipboard.text.orEmpty()
            assertTrue(copied.contains("First paragraph") && copied.contains("Second paragraph"), copied)
            assertTrue(copied.indexOf("First") < copied.indexOf("Second"))
            assertTrue(service.actions.isEmpty())
            assertNull(draft.error)
        }
        onNodeWithTag("visual-select-form.choice").performMouseInput { click(center) }
        onNodeWithText("Two").performMouseInput { click(center) }
        runOnIdle { assertEquals("two", draft.form.getValue("choice").jsonPrimitive.content) }
        val input = onNode(hasContentDescription("form.query") and hasSetTextAction())
        onNodeWithTag("visual-element-query-label", useUnmergedTree = true).performMouseInput { click(center) }
        input.assertIsFocused()
        input.performMouseInput { click(center) }
        input.performKeyInput {
            keyDown(copyModifier()); pressKey(Key.A); keyUp(copyModifier())
            keyDown(copyModifier()); pressKey(Key.C); keyUp(copyModifier())
        }
        runOnIdle { assertEquals("editable input", clipboard.text) }
        onNodeWithTag("visual-element-submit").performMouseInput { click(center) }
        runOnIdle {
            assertEquals(1, service.actions.size)
            assertNull(draft.error)
        }
    }

    @Test
    fun visualSelectionKeepsScrollBoundsAndHandlesLiveContentChanges() = runDesktopComposeUiTest(width = 1100, height = 700) {
        val fixture = Fixture()
        val visual = mutableStateOf(selectableVisual(fixture.conversationId, long = true))
        val draft = VisualFormDraft(visual.value)
        val service = SelectionVisualService()
        val clipboard = MemoryClipboard()
        setContent {
            CompositionLocalProvider(LocalClipboard provides clipboard) {
                Box(Modifier.fillMaxSize().testTag("selection-host")) {
                    fixture.Panel(null, visuals = listOf(visual.value), selectedVisualId = visual.value.id,
                        visualContent = { VisualContent(it, draft, service) })
                }
            }
        }
        val last = onNodeWithTag("visual-element-row29", useUnmergedTree = true)
        last.performScrollTo().assertIsDisplayed()
        selectText(last)
        copySelection()
        runOnIdle {
            assertEquals("Trailing row 29", clipboard.text)
            visual.value = visual.value.copy(documentRevision = 2, revision = 2,
                document = visual.value.document.replace("Trailing row 29", "Updated row"))
        }
        onNodeWithText("Updated row", useUnmergedTree = true).assertIsDisplayed()
        selectText(onNodeWithTag("visual-element-row29", useUnmergedTree = true))
        copySelection()
        runOnIdle { assertEquals("Updated row", clipboard.text) }
    }

    private fun ComposeUiTest.selectText(first: SemanticsNodeInteraction, last: SemanticsNodeInteraction = first) {
        val host = onNodeWithTag("selection-host")
        val root = host.fetchSemanticsNode().boundsInRoot
        val a = first.fetchSemanticsNode().boundsInRoot
        val b = last.fetchSemanticsNode().boundsInRoot
        host.performMouseInput {
            moveTo(Offset(a.left - root.left + 1f, a.center.y - root.top))
            press()
            moveTo(Offset(b.right - root.left - 1f, b.center.y - root.top))
            release()
        }
    }

    private fun ComposeUiTest.copySelection() {
        onNodeWithTag("selection-host").performKeyInput {
            keyDown(copyModifier()); pressKey(Key.C); keyUp(copyModifier())
        }
    }

    private fun copyModifier() = if (System.getProperty("os.name").contains("Mac", ignoreCase = true)) Key.MetaLeft else Key.CtrlLeft

    private class MemoryClipboard : Clipboard {
        private var entry: ClipEntry? = null
        override val nativeClipboard = java.awt.datatransfer.Clipboard("selection-test")
        val text: String? get() = entry?.asAwtTransferable?.getTransferData(DataFlavor.stringFlavor) as? String
        override suspend fun getClipEntry() = entry
        override suspend fun setClipEntry(clipEntry: ClipEntry?) {
            entry = clipEntry
            nativeClipboard.setContents(clipEntry?.asAwtTransferable ?: StringSelection(""), null)
        }
    }

    private fun selectableVisual(conversationId: Conversation.Id, long: Boolean = false): Visual {
        val tail = if (long) (0..29).joinToString("") { "<p id=\"row$it\">Trailing row $it</p>" } else ""
        val document = """<html><head><title>Selection</title><state-schema><![CDATA[
            {"type":"object","properties":{"form":{"type":"object"},"data":{"type":"object"}},"required":["form","data"]}
            ]]></state-schema></head><body>
            <p id="first">First paragraph</p><p id="second">Second paragraph</p>
            <label id="query-label" for="query">Query label</label><input id="query" name="form.query"/>
            <select id="choice" name="form.choice"><option value="one">One</option><option value="two">Two</option></select>
            <button id="submit">Submit action</button>$tail
            </body></html>"""
        return Visual("selection", conversationId, User.Id("viewer"), document = document, title = "Selection",
            state = Json.parseToJsonElement("""{"form":{"query":"editable input","choice":"one"},"data":{}}""").jsonObject,
            createdAt = Instant.fromEpochMilliseconds(0), updatedAt = Instant.fromEpochMilliseconds(0), includeStateInContext = true)
    }

    private class SelectionVisualService : VisualService {
        val actions = mutableListOf<VisualAction>()
        override fun observe(conversationId: Conversation.Id) = flowOf(emptyList<Visual>())
        override suspend fun list(conversationId: Conversation.Id) = emptyList<Visual>()
        override suspend fun create(conversationId: Conversation.Id, request: VisualCreate): Visual = error("Not used")
        override suspend fun update(conversationId: Conversation.Id, visualId: String, request: VisualUpdate): Visual = error("Not used")
        override suspend fun close(conversationId: Conversation.Id, visualId: String) = Unit
        override suspend fun act(conversationId: Conversation.Id, action: VisualAction): VisualActionResult {
            actions += action
            return VisualActionResult(action.eventId, accepted = true)
        }
    }

    @Test
    fun configurationSurvivesActiveTaskGapsAndIdle() = runComposeUiTest {
        val fixture = Fixture()
        val llm = fixture.llmTask(fixture.alpha)
        val tools = fixture.toolTask(fixture.alpha)
        val runtime = mutableStateOf<ConversationRuntimeSnapshot?>(fixture.snapshot(active = llm))
        setContent { fixture.Panel(runtime.value) }
        onNodeWithText("Model A").assertExists()
        onNodeWithTag(UiTestTag.RuntimeSharedUsage.value).assertExists()
        for (next in listOf(fixture.snapshot(continuation = tools), fixture.snapshot(active = tools), fixture.snapshot(), null)) {
            runOnIdle { runtime.value = next }
            onNodeWithText("Model A").assertExists()
            onNodeWithTag(UiTestTag.RuntimeAgentTab("alpha").value).assertIsSelected()
            onNodeWithTag(UiTestTag.RuntimeSharedUsage.value).assertExists()
        }
        runOnIdle {
            assertEquals(0, fixture.agentService.singleAgentLookups)
            assertEquals(1, fixture.agentService.observations)
        }
    }

    @Test
    fun inspectingBetaDoesNotFollowAlphasWork() = runComposeUiTest {
        val fixture = Fixture()
        val runtime = mutableStateOf(fixture.snapshot(active = fixture.llmTask(fixture.alpha)))
        setContent { fixture.Panel(runtime.value, replyRoutingContent = { Text("Replies: Alpha") }) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).performClick()
        onNodeWithText("Replies: Alpha").assertExists()
        onNodeWithText("Model B").assertExists()
        onNodeWithTag(UiTestTag.RuntimeAgentActivity.value).assertTextEquals(translation.runtime.readyStatus)
        runOnIdle { runtime.value = fixture.snapshot(active = fixture.toolTask(fixture.alpha)) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).assertIsSelected()
        onNodeWithText("Model B").assertExists()
        onNodeWithTag(UiTestTag.RuntimeAgentActivity.value).assertTextEquals(translation.runtime.readyStatus)
        runOnIdle { runtime.value = fixture.snapshot(active = fixture.llmTask(fixture.beta)) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).assertIsSelected()
        onNodeWithTag(UiTestTag.RuntimeAgentActivity.value).assertTextEquals(translation.runtime.modelRequestStatus)
    }

    @Test
    fun currentTurnActionIsOfferedOnlyForTheActiveAgent() = runComposeUiTest {
        val fixture = Fixture()
        val pendingMessages = mutableStateOf(listOf(fixture.pendingMessage(fixture.beta)))
        val runtime = fixture.snapshot(active = fixture.llmTask(fixture.alpha))
        setContent { fixture.Panel(runtime, pendingMessages = pendingMessages.value) }
        onNodeWithTag("side-panel-section-menu").performClick()
        onNodeWithTag("side-panel-section-tasks").performClick()
        onNodeWithText(translation.runtime.currentTurnLabel).assertDoesNotExist()

        runOnIdle { pendingMessages.value = listOf(fixture.pendingMessage(fixture.alpha)) }

        onNodeWithText(translation.runtime.currentTurnLabel).assertExists()
    }

    @Test
    fun runtimeQueueRowsUseAShellWithoutEditOrCurrentTurnActions() = runComposeUiTest {
        val fixture = Fixture()
        val runtime = fixture.snapshot(active = fixture.llmTask(fixture.alpha))
        setContent {
            fixture.Panel(
                runtime,
                pendingMessages = listOf(fixture.runtimePendingMessage(fixture.alpha)),
            )
        }

        onNodeWithTag("side-panel-section-menu").performClick()
        onNodeWithTag("side-panel-section-tasks").performClick()

        onNodeWithText(translation.text("client.instructions.runtimeObservation")).assertExists()
        onNodeWithText(translation.runtime.currentTurnLabel).assertDoesNotExist()
        onNodeWithText(translation.runtime.editButton).assertDoesNotExist()
        onNodeWithText(translation.cancelButton).assertExists()
    }

    @Test
    fun zeroOneAndManyParticipantsAndSelectedRemovalAreHandled() = runComposeUiTest {
        val fixture = Fixture()
        val participants = mutableStateOf(fixture.connected())
        setContent { fixture.Panel(null, participants = participants.value) }
        onNodeWithText(translation.text("session.runtime.noConnectedAgents")).assertExists()
        onNodeWithTag(UiTestTag.RuntimeAgentTabs.value).assertDoesNotExist()
        onNodeWithTag(UiTestTag.RuntimeSharedUsage.value).assertExists()
        runOnIdle { participants.value = fixture.connected(fixture.alpha) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("alpha").value).assertIsSelected()
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).assertDoesNotExist()
        runOnIdle { participants.value = fixture.connected(fixture.alpha, fixture.beta) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).performClick()
        onNodeWithText("Model B").assertExists()
        runOnIdle { participants.value = fixture.connected(fixture.alpha) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("alpha").value).assertIsSelected()
        onNodeWithText("Model A").assertExists()
        runOnIdle { participants.value = fixture.connected(fixture.alpha, fixture.beta) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("alpha").value).assertIsSelected()
    }

    @Test
    fun selectionSurvivesConversationSwitchesVisibilityAndTemporaryLoading() = runComposeUiTest {
        val fixture = Fixture()
        val conversation = mutableStateOf(fixture.conversationId)
        val participants = mutableStateOf<Set<Conversation.Participant>?>(fixture.connected(fixture.alpha, fixture.beta))
        val visible = mutableStateOf(true)
        val fullScreen = mutableStateOf(false)
        // Keep an old snapshot while switching: it must not be attributed to the new conversation.
        val oldRuntime = fixture.snapshot(active = fixture.llmTask(fixture.alpha))
        setContent {
            key(conversation.value) {
                fixture.Panel(oldRuntime, conversation.value, participants.value, visible.value, fullScreen.value)
            }
        }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).performClick()
        runOnIdle { conversation.value = Conversation.Id("conversation-b") }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("alpha").value).assertIsSelected()
        onNodeWithTag(UiTestTag.RuntimeAgentActivity.value).assertTextEquals(translation.runtime.readyStatus)
        runOnIdle { conversation.value = fixture.conversationId }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).assertIsSelected()
        runOnIdle { participants.value = null }
        onNodeWithTag(UiTestTag.RuntimeAgentTabs.value).assertDoesNotExist()
        runOnIdle { participants.value = fixture.connected(fixture.alpha, fixture.beta) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).assertIsSelected()
        runOnIdle { visible.value = false }
        onNodeWithTag(UiTestTag.RuntimeAgentTabs.value).assertDoesNotExist()
        runOnIdle { visible.value = true; fullScreen.value = true }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).assertIsSelected()
        onNodeWithText("Model B").assertExists()
    }

    @Test
    fun slowSharedQuotasDoNotBlockOrRestartWhenSwitchingAgents() = runComposeUiTest {
        val fixture = Fixture()
        val gate = CompletableDeferred<Unit>()
        fixture.quotaGate = gate
        val runtime = mutableStateOf(fixture.snapshot(active = fixture.llmTask(fixture.alpha)))
        setContent { fixture.Panel(runtime.value) }
        onNodeWithText("Model A").assertExists()
        runOnIdle { assertEquals(1, fixture.quotaReads.size) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).performClick()
        onNodeWithText("Model B").assertExists()
        runOnIdle { runtime.value = fixture.snapshot(continuation = fixture.toolTask(fixture.alpha)) }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).assertIsSelected()
        runOnIdle {
            assertEquals(1, fixture.quotaReads.size)
            assertEquals(0, fixture.cancelledQuotaReads)
            gate.complete(Unit)
        }
        onNodeWithTag(UiTestTag.RuntimeSharedUsage.value).assertExists()
        onNodeWithText("Model B").assertExists()
    }

    @Test
    fun sharedQuotasCoverAllParticipantsNotJustSelectedAgent() = runComposeUiTest {
        val fixture = Fixture(separateBetaModel = true)
        var readsBeforeSwitch = 0
        setContent { fixture.Panel(null) }
        onNodeWithText("Model A").assertExists()
        runOnIdle {
            assertEquals(setOf("model-a", "model-b"), fixture.quotaReads.map { it.value }.toSet())
            readsBeforeSwitch = fixture.quotaReads.size
        }
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).performClick()
        onNodeWithText("Model B").assertExists()
        runOnIdle { assertEquals(readsBeforeSwitch, fixture.quotaReads.size) }
    }

    @Test
    fun catalogUpdatesRefreshConfigurationWithoutChangingSelection() = runComposeUiTest {
        val fixture = Fixture()
        setContent { fixture.Panel(null) }
        onNodeWithText("Model A").assertExists()
        runOnIdle { fixture.agentService.agents.value = emptyList() }
        onNodeWithText(translation.text("session.participants.unavailableAgent")).assertExists()
        onNodeWithTag(UiTestTag.RuntimeAgentTab("alpha").value).assertIsSelected()
        runOnIdle {
            fixture.agentService.agents.value = listOf(
                fixture.alpha.copy(name = "Renamed alpha", runtimeSelection = fixture.beta.runtimeSelection),
                fixture.beta,
            )
        }
        onNodeWithText("Model B").assertExists()
        onNodeWithTag(UiTestTag.RuntimeAgentTab("alpha").value).assertIsSelected()
    }

    @Test
    fun agentUsageUsesExplicitAttributionAndSharedTotalsStayOutsideTabs() = runComposeUiTest {
        val fixture = Fixture()
        val stats = fixture.totals(listOf(
            fixture.call("a", fixture.alpha.id, 100, 10),
            fixture.call("b", fixture.beta.id, 200, 20),
            fixture.call("legacy", null, 999, 0),
        ))
        setContent { fixture.Panel(null, tokenStats = stats) }
        val agentUsage = hasAnyAncestor(hasTestTag(UiTestTag.RuntimeAgentUsage.value))
        onNode(hasText(translation.text("session.runtime.context.lastUsage", "count" to "110")) and agentUsage).assertExists()
        onNode(hasText(translation.text("session.runtime.context.lastUsage", "count" to "220")) and agentUsage).assertDoesNotExist()
        onNodeWithTag(UiTestTag.RuntimeSharedUsage.value).assert(hasAnyDescendant(hasText("1,329", substring = true)))
        onNodeWithTag(UiTestTag.RuntimeAgentTab("beta").value).performClick()
        onNode(hasText(translation.text("session.runtime.context.lastUsage", "count" to "220")) and agentUsage).assertExists()
        onNode(hasText(translation.text("session.runtime.context.lastUsage", "count" to "110")) and agentUsage).assertDoesNotExist()
        onNodeWithTag(UiTestTag.RuntimeSharedUsage.value).assert(hasAnyDescendant(hasText("1,329", substring = true)))
    }

    @Test
    fun latestAgentCallIgnoresOtherConversationsAndUnattributedRecords() {
        val fixture = Fixture()
        val own = fixture.call("own", fixture.alpha.id, 100, 10)
        val foreign = fixture.call("foreign", fixture.alpha.id, 900, 0).copy(
            conversationId = Conversation.Id("another-conversation"), timestamp = Instant.parse("2026-09-14T00:00:00Z"),
        )
        val unassigned = fixture.call("unassigned", null, 999, 0).copy(timestamp = foreign.timestamp)
        val stats = fixture.totals(listOf(own, foreign, unassigned))
        assertEquals(own, runtimeLastAgentCall(fixture.conversationId, fixture.alpha.id, stats))
        assertEquals(null, runtimeLastAgentCall(fixture.conversationId, fixture.beta.id, stats))
    }

    @Test
    fun visualHeaderDismissIsLocalAndPreservesStateInBothLayouts() {
        for (fullScreen in listOf(true, false)) runComposeUiTest {
            val fixture = Fixture()
            val visual = visualFixture(fixture.conversationId)
            val firstClient = VisualPanelState()
            val secondClient = VisualPanelState()
            firstClient.accept(visual.conversationId, listOf(visual))
            secondClient.accept(visual.conversationId, listOf(visual))
            val draft = firstClient.draft(visual)
            draft.edit(visual, "form.query", JsonPrimitive("local draft"))
            val firstNavigation = ConversationSidePanelState().panel(visual.conversationId, compact = fullScreen)
            val secondNavigation = ConversationSidePanelState().panel(visual.conversationId, compact = fullScreen)
            val selected = ConversationSidePanelTab.VisualPanel(visual.id)
            firstNavigation.open(selected)
            secondNavigation.open(selected)
            var visualCloseRequests = 0
            setContent {
                fixture.Panel(
                    null, isVisible = firstNavigation.visible, fullScreen = fullScreen,
                    visuals = firstClient.visuals(visual.conversationId),
                    selectedVisualId = (firstNavigation.selected as ConversationSidePanelTab.VisualPanel).id,
                    onClose = firstNavigation::hide,
                    onCloseVisual = { visualCloseRequests++ },
                    visualContent = { Text(firstClient.draft(it).form.getValue("query").jsonPrimitive.content) },
                )
            }
            onNodeWithText("local draft").assertExists()
            onNodeWithTag("side-panel-toggle-floating").assertExists()
            onNodeWithTag("side-panel-toggle-space").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
            onNodeWithTag("side-panel-arrow-right", useUnmergedTree = true).assertExists()
            onNodeWithTag("side-panel-arrow-left", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithContentDescription(translation.text("session.sidebar.hide")).performClick()
            onNodeWithTag("conversation-side-panel-tabs").assertDoesNotExist()
            onNodeWithTag("side-panel-toggle-space").assertDoesNotExist()
            onNodeWithTag("side-panel-arrow-right", useUnmergedTree = true).assertDoesNotExist()
            onNodeWithTag("side-panel-arrow-left", useUnmergedTree = true).assertExists()
            runOnIdle {
                assertFalse(firstNavigation.visible)
                // Closing the shared Visual (and its handler) must never be requested.
                assertEquals(0, visualCloseRequests)
                assertEquals(listOf(visual), firstClient.visuals(visual.conversationId))
                assertEquals(listOf(visual), secondClient.visuals(visual.conversationId))
                assertEquals(selected, firstNavigation.selected)
                assertEquals(selected, secondNavigation.selected)
                assertTrue(secondNavigation.visible)
                assertSame(draft, firstClient.draft(visual))
                assertEquals("saved", secondClient.draft(visual).form.getValue("query").jsonPrimitive.content)
                // A handler can publish another snapshot while this client hides the panel.
                val next = visual.copy(revision = 2, state = buildJsonObject {
                    put("form", visual.state.getValue("form"))
                    put("data", buildJsonObject { put("count", 1) })
                })
                firstClient.accept(visual.conversationId, listOf(next))
                secondClient.accept(visual.conversationId, listOf(next))
                assertSame(visual.handler, firstClient.visuals(visual.conversationId).single().handler)
                assertSame(visual.handler, secondClient.visuals(visual.conversationId).single().handler)
                assertFalse(firstNavigation.visible)
                assertEquals(selected, firstNavigation.selected)
                firstNavigation.toggle()
            }
            onNodeWithText("local draft").assertExists()
            onNodeWithTag("conversation-side-panel-tabs").assertExists()
            onNodeWithTag("side-panel-toggle-space").assertWidthIsEqualTo(48.dp).assertHeightIsEqualTo(48.dp)
            onNodeWithTag("side-panel-arrow-right", useUnmergedTree = true).assertExists()
            onNodeWithTag("side-panel-arrow-left", useUnmergedTree = true).assertDoesNotExist()
            runOnIdle {
                assertEquals(0, visualCloseRequests)
                assertSame(draft, firstClient.draft(firstClient.visuals(visual.conversationId).single()))
                assertEquals(1, firstClient.visuals(visual.conversationId).single().state.getValue("data").jsonObject.getValue("count").jsonPrimitive.int)
            }
        }
    }

    @Test
    fun visualTabCloseRemainsAnExplicitSeparateActionInBothLayouts() {
        for (fullScreen in listOf(true, false)) runComposeUiTest {
            val fixture = Fixture()
            val visual = visualFixture(fixture.conversationId)
            var panelDismissals = 0
            val closedVisuals = mutableListOf<String>()
            setContent {
                fixture.Panel(
                    null, fullScreen = fullScreen, visuals = listOf(visual), selectedVisualId = visual.id,
                    onClose = { panelDismissals++ }, onCloseVisual = { closedVisuals += it.id },
                )
            }
            onNodeWithTag("visual-close-${visual.id}").performClick()
            runOnIdle {
                assertEquals(listOf(visual.id), closedVisuals)
                assertEquals(0, panelDismissals)
            }
        }
    }

    @Test
    fun builtInSectionsOpenFromTheMenuWithoutReplacingTheVisualTabs() =
        runDesktopComposeUiTest(width = 393, height = 600) {
            val fixture = Fixture()
            val visual = visualFixture(fixture.conversationId)
            setContent {
                fixture.Panel(null, visuals = listOf(visual), selectedVisualId = visual.id,
                    visualContent = { Text("Visual content") })
            }
            val visualTab = onNodeWithTag("visual-tab-${visual.id}")
            val menu = onNodeWithTag("side-panel-section-menu")
            val close = onNodeWithTag("side-panel-toggle-floating")
            val runtime = onNodeWithTag("side-panel-section-runtime")
            val menuBounds = menu.fetchSemanticsNode().boundsInRoot
            assertTrue(visualTab.fetchSemanticsNode().boundsInRoot.right <= menuBounds.left)
            assertTrue(menuBounds.right <= close.fetchSemanticsNode().boundsInRoot.left)
            visualTab.assertIsSelected()
            runtime.assertDoesNotExist()

            menu.performClick()
            onNodeWithText("Visual content").assertExists()
            runtime.assertIsNotSelected().performClick().assertDoesNotExist()
            visualTab.assertIsDisplayed().assertIsNotSelected()
            menu.performClick()
            runtime.assertIsSelected().performClick()
            visualTab.performClick().assertIsSelected()
            onNodeWithText("Visual content").assertExists()
        }

    @Test
    fun sharedToggleStillHidesThePanelWithoutAVisual() = runComposeUiTest {
        val fixture = Fixture()
        val visible = mutableStateOf(true)
        setContent { fixture.Panel(null, isVisible = visible.value, fullScreen = true, onClose = { visible.value = false }) }
        onNodeWithContentDescription(translation.text("session.sidebar.hide")).performClick()
        onNodeWithTag(UiTestTag.RuntimeAgentTabs.value).assertDoesNotExist()
        runOnIdle { assertFalse(visible.value) }
    }

    @Test
    fun commandDescriptionsUseOneLineWithoutReplacingTheStoredCommand() = runDesktopComposeUiTest(width = 1100, height = 900) {
        val fixture = Fixture()
        val now = Instant.fromEpochMilliseconds(0)
        val command = "./gradlew :server:test --tests '*ExampleTest'"
        val task = mutableStateOf(CommandTask(CommandTask.Id("caption"), fixture.conversationId,
            ConversationRuntimeWorkerId("worker"), WorkspaceMount.Id("mount"), command = command, description = "Запуск тестов",
            workingDirectory = "/workspace", status = CommandTask.Status.WORKING, processId = null, processStartedAt = null,
            outputFile = "/output", outputBytes = 0, createdAt = now, updatedAt = now))
        setContent { fixture.Panel(fixture.snapshot().copy(commandTasks = listOf(task.value))) }
        onNodeWithText("Запуск тестов", useUnmergedTree = true).assertDoesNotExist()
        onNodeWithTag("side-panel-section-menu").performClick()
        onNodeWithTag("side-panel-section-tasks").performClick().assertDoesNotExist()
        val shortHeight = onNodeWithText("Запуск тестов", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        val long = "Подробное описание: " + "д".repeat(900)
        runOnIdle { task.value = task.value.copy(description = long) }
        val longHeight = onNodeWithText(long, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.height
        assertEquals(shortHeight, longHeight)
        runOnIdle { assertEquals(command, task.value.command); task.value = task.value.copy(description = null) }
        onNodeWithText(command, useUnmergedTree = true).assertExists()
    }

    private fun visualFixture(conversationId: Conversation.Id) = Visual(
        id = "visual-preview", conversationId = conversationId, createdBy = User.Id("viewer"),
        document = "<html><body><p>Preview</p></body></html>", title = "Preview",
        state = buildJsonObject {
            put("form", buildJsonObject { put("query", "saved") })
            put("data", buildJsonObject { put("count", 0) })
        },
        handler = VisualHandler(
            spec = VisualHandlerSpec(WorkspaceMount.Id("mount"), "test handler"),
            worker = ConversationRuntimeWorkerIdentity(ConversationRuntimeWorkerId("worker"), ConversationRuntimeWorkerSessionId("session")),
            generation = "generation", taskId = CommandTask.Id("handler-task"),
        ),
        createdAt = Instant.fromEpochMilliseconds(0), updatedAt = Instant.fromEpochMilliseconds(0),
        includeStateInContext = true,
    )

    private class Fixture(separateBetaModel: Boolean = false) {
        val conversationId = Conversation.Id("conversation-a")
        private val now = Instant.parse("2026-09-13T00:00:00Z")
        val tabSelection = RuntimeAgentTabSelection()
        private val connection = AiConnection.OpenAiSubscription(
            id = AiConnection.Id("subscription"), displayName = "Test subscription", enabled = true,
        )
        private val configurationA = AiModelConfiguration(
            id = AiModelConfiguration.Id("model-a"), connectionId = connection.id,
            providerModelId = "test-model", displayName = "Model A",
        )
        private val configurationB = configurationA.copy(
            id = AiModelConfiguration.Id("model-b"), displayName = "Model B",
            providerModelId = if (separateBetaModel) "beta-model" else "test-model",
        )
        val alpha = agent("alpha", "Alpha", configurationA.id)
        val beta = agent("beta", "Beta", configurationB.id)
        val agentService = TestAgentService(listOf(alpha, beta))
        private val catalog = AiCatalog(
            connections = listOf(connection),
            modelSpecs = listOf(configurationA, configurationB).distinctBy { it.providerModelId }.map {
                AiModelSpec(
                    id = it.providerModelId, provider = connection.kind.provider,
                    capabilities = setOf(
                        AiModelCapability.TEXT_GENERATION, AiModelCapability.EMBEDDINGS,
                        AiModelCapability.SPEECH_TO_TEXT, AiModelCapability.TEXT_TO_SPEECH,
                        AiModelCapability.REALTIME_TRANSCRIPTION,
                    ),
                    limits = AiModelSpec.Limits(
                        textGeneration = AiModelSpec.Limits.TextGeneration(contextWindowTokens = 100_000),
                        embeddings = AiModelSpec.Limits.Embeddings(dimensions = 16),
                    ),
                )
            },
            modelConfigurations = listOf(configurationA, configurationB),
            runtimeAssignments = AiRuntimeAssignment.Purpose.entries.filter { it.requiresExplicitAssignment }.map {
                AiRuntimeAssignment(it, AiRuntimeSelection(configurationA.id))
            },
            defaultAgentId = alpha.id,
        )
        private val provider = object : AiConfigurationProvider {
            override val snapshotFlow = MutableStateFlow<AiCatalogSnapshot?>(AiCatalogSnapshot(this@Fixture.catalog, 0))
            override val snapshot: AiCatalogSnapshot get() = requireNotNull(snapshotFlow.value)
            override fun resolveAiRuntime(selection: AiRuntimeSelection) = catalog.resolveRuntime(selection)
        }
        var quotaGate: CompletableDeferred<Unit>? = null
        val quotaReads = mutableListOf<AiModelConfiguration.Id>()
        var cancelledQuotaReads = 0
        private val quotaService = object : AiSubscriptionQuotaService {
            override suspend fun read(modelConfigurationId: AiModelConfiguration.Id, forceRefresh: Boolean): AiSubscriptionQuotaObservation {
                quotaReads += modelConfigurationId
                try {
                    quotaGate?.await()
                } catch (cancelled: CancellationException) {
                    cancelledQuotaReads++
                    throw cancelled
                }
                return AiSubscriptionQuotaObservation(
                    modelConfigurationId = modelConfigurationId, connectionId = connection.id,
                    connectionDisplayName = connection.displayName, connectionKind = connection.kind,
                    providerModelId = catalog.modelConfigurations.single { it.id == modelConfigurationId }.providerModelId,
                    status = AiSubscriptionQuotaObservation.Status.UNAVAILABLE,
                )
            }
        }

        @Composable
        fun Panel(
            runtime: ConversationRuntimeSnapshot?,
            conversationId: Conversation.Id = this.conversationId,
            participants: Set<Conversation.Participant>? = connected(alpha, beta),
            isVisible: Boolean = true,
            fullScreen: Boolean = false,
            tokenStats: TokenUsageStatistics.ThreadTotals? = null,
            replyRoutingContent: @Composable () -> Unit = {},
            visuals: List<Visual> = emptyList(),
            selectedVisualId: String? = null,
            onClose: () -> Unit = {},
            onCloseVisual: (Visual) -> Unit = {},
            pendingMessages: List<PendingUserMessage> = emptyList(),
            onSendInCurrentTurn: (String) -> Unit = {},
            visualContent: @Composable (Visual) -> Unit = {},
        ) {
            MaterialTheme {
                Box(Modifier.fillMaxSize()) {
                    if (isVisible) {
                        val selected = androidx.compose.runtime.remember(conversationId, selectedVisualId) {
                            mutableStateOf<ConversationSidePanelTab>(selectedVisualId?.let { ConversationSidePanelTab.VisualPanel(it) }
                                ?: ConversationSidePanelTab.Section.RUNTIME)
                        }
                        ConversationSidePanel(selected.value, { selected.value = it }, true, visuals, emptySet(), emptySet(), onCloseVisual, {}) {
                            when (val tab = selected.value) {
                                is ConversationSidePanelTab.VisualPanel -> ConversationVisualPanel(
                                    visuals.single { it.id == tab.id }, null, visualContent,
                                )
                                ConversationSidePanelTab.Section.RUNTIME, ConversationSidePanelTab.Section.TASKS -> ConversationRuntimePanel(
                                    view = if (tab == ConversationSidePanelTab.Section.TASKS) RuntimePanelView.TASKS else RuntimePanelView.RUNTIME,
                                    conversationId = conversationId, participants = participants, tabSelection = tabSelection,
                                    replyRoutingContent = replyRoutingContent, agentService = agentService,
                                    aiConfigurationProvider = provider, aiSubscriptionQuotaService = quotaService, tokenStats = tokenStats,
                                    isWaitingForResponse = runtime?.activeTask != null || runtime?.continuationTask != null,
                                    pendingMessages = pendingMessages, runtimeSnapshot = runtime,
                                    onCancelCommandTask = {}, onCancelCommandMonitor = {}, onSendInCurrentTurn = onSendInCurrentTurn,
                                    onEditPendingMessage = {}, onCancelPendingMessage = {},
                                )
                                else -> error("This fixture only provides Runtime, tasks and Visual content")
                            }
                        }
                    }
                    Box(
                        Modifier.align(Alignment.TopEnd).size(48.dp).testTag("side-panel-toggle-floating"),
                        contentAlignment = Alignment.Center,
                    ) {
                        SidePanelToggle(isVisible, onClose)
                    }
                }
            }
        }

        fun connected(vararg agents: AgentDefinition): Set<Conversation.Participant> = buildSet {
            add(Conversation.Participant.User(User.Id("viewer")))
            agents.forEach { add(Conversation.Participant.Agent(it.id)) }
        }

        fun snapshot(
            active: ConversationRuntimeTask? = null,
            continuation: ConversationRuntimeTask? = null,
        ) = ConversationRuntimeSnapshot(
            revision = 1, conversationId = conversationId, state = null,
            activeTask = active, continuationTask = continuation, pendingTasks = emptyList(),
        )

        fun llmTask(agent: AgentDefinition) = task(
            "llm-${agent.id.value}",
            ConversationRuntimeTask.Payload.LlmCall(Conversation.Message.Id("root"), agent.id, 1),
        )

        fun toolTask(agent: AgentDefinition): ConversationRuntimeTask {
            val call = Conversation.Message.ContentItem.ToolCall(
                id = Conversation.Message.ContentItem.ToolCall.Id("tool-call"),
                call = Conversation.Message.ContentItem.ToolCall.Data("test_tool", JsonObject(emptyMap())),
            )
            return task(
                "tools-${agent.id.value}",
                ConversationRuntimeTask.Payload.ToolExecution(
                    rootUserMessageId = Conversation.Message.Id("root"), agentDefinitionId = agent.id,
                    iteration = 1, toolCalls = listOf(call), returnDirect = false,
                    executionTargetsByCallId = mapOf(call.id.value to ConversationRuntimeTaskTarget.Server),
                ),
            )
        }

        fun pendingMessage(agent: AgentDefinition) = PendingUserMessage(
            userMessage = Conversation.Message(
                id = Conversation.Message.Id("pending-${agent.id.value}"),
                conversationId = conversationId,
                role = Conversation.Message.Role.USER,
                content = listOf(Conversation.Message.ContentItem.UserMessage("Queued instruction")),
                createdAt = now,
            ),
            agentDefinitionId = agent.id,
            delivery = MessageDelivery.QUEUE,
        )

        fun runtimePendingMessage(agent: AgentDefinition) = PendingUserMessage(
            userMessage = Conversation.Message(
                id = Conversation.Message.Id("pending-runtime-${agent.id.value}"),
                conversationId = conversationId,
                role = Conversation.Message.Role.RUNTIME,
                author = Conversation.Message.Author.Runtime(),
                content = listOf(Conversation.Message.ContentItem.RuntimeJson(JsonNull)),
                createdAt = now,
            ),
            agentDefinitionId = agent.id,
            delivery = MessageDelivery.QUEUE,
        )

        fun call(id: String, agentId: AgentDefinition.Id?, prompt: Int, completion: Int) = TokenUsageStatistics(
            id = TokenUsageStatistics.Id(id), timestamp = now,
            promptTokens = prompt, completionTokens = completion,
            provider = connection.kind.provider.name, modelId = "test-model",
            agentDefinitionId = agentId, conversationId = conversationId,
        )

        fun totals(calls: List<TokenUsageStatistics>) = TokenUsageStatistics.ThreadTotals(
            totalPromptTokens = calls.sumOf { it.promptTokens },
            totalCompletionTokens = calls.sumOf { it.completionTokens },
            totalCacheReadTokens = 0, totalCacheCreationTokens = 0, totalThinkingTokens = 0,
            lastCallTokens = calls.lastOrNull()?.totalTokens, recentCalls = calls,
        )

        private fun task(id: String, payload: ConversationRuntimeTask.Payload) = ConversationRuntimeTask(
            id = ConversationRuntimeTask.Id(id), conversationId = conversationId,
            parentTaskId = ConversationRuntimeTask.Id("parent"), payload = payload,
            placement = QueuedMessagePlacement.END_OF_TURN, idempotencyKey = id,
            requirements = ConversationRuntimeTaskRequirements(
                capabilities = ConversationRuntimeCapability.entries.toSet(), target = ConversationRuntimeTaskTarget.Server,
            ),
            createdAt = now,
        )

        private fun agent(id: String, name: String, modelId: AiModelConfiguration.Id) = AgentDefinition(
            id = AgentDefinition.Id(id), name = name, prompts = emptyList(),
            runtimeSelection = AiRuntimeSelection(modelId), type = AgentDefinition.Type.Global,
            createdAt = now, updatedAt = now,
        )
    }

    private class TestAgentService(initial: List<AgentDefinition>) : AgentDomainService {
        val agents = MutableStateFlow(initial)
        var singleAgentLookups = 0
        var observations = 0
        override fun observeAll(): MutableStateFlow<List<AgentDefinition>> {
            observations++
            return agents
        }
        override suspend fun findAll() = agents.value
        override suspend fun findById(id: AgentDefinition.Id): AgentDefinition? {
            singleAgentLookups++
            return agents.value.firstOrNull { it.id == id }
        }
        override suspend fun findByProject(projectId: Project.Id) = agents.value.filter { it.projectId == projectId }
        override suspend fun count() = agents.value.size
        override suspend fun toolCatalog(projectId: Project.Id?) = emptyList<com.gromozeka.domain.tool.AgentToolCatalogEntry>()
        override suspend fun createAgent(
            projectId: Project.Id?, name: String, prompts: List<Prompt.Id>, runtimeSelection: AiRuntimeSelection,
            runtimeOverrides: AiRuntimeOverrides, tools: AgentPreloadedTools, description: String?,
            skills: List<AgentSkill.Id>, toolAccess: ToolAccessPolicy,
        ): AgentDefinition = error("UI inspection must not create an agent")
        override suspend fun duplicateAgent(
            projectId: Project.Id?, sourceAgentId: AgentDefinition.Id, name: String,
        ): AgentDefinition = error("UI inspection must not duplicate an agent")
        override suspend fun update(
            id: AgentDefinition.Id, name: String, prompts: List<Prompt.Id>, description: String?,
            skills: List<AgentSkill.Id>, runtimeSelection: AiRuntimeSelection, runtimeOverrides: AiRuntimeOverrides,
            tools: AgentPreloadedTools, toolAccess: ToolAccessPolicy,
        ): AgentDefinition = error("UI inspection must not update an agent")
        override suspend fun delete(id: AgentDefinition.Id): Unit = error("UI inspection must not delete an agent")
    }
}
