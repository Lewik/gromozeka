package com.gromozeka.presentation.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.KeyboardShortcutModifier
import com.gromozeka.presentation.ui.session.CompactConversationIndicator
import com.gromozeka.presentation.ui.session.CompactIndicatorMode
import com.gromozeka.presentation.ui.session.ConversationActivityPresentation
import com.gromozeka.presentation.ui.viewmodel.AppTabsState

internal expect val desktopConversationTabModifier: KeyboardShortcutModifier?
internal val LocalConversationTabSwitcher = staticCompositionLocalOf<ConversationTabSwitcher?> { null }

internal class ConversationTabSwitcher(private val modifier: KeyboardShortcutModifier) {
    data class Selection(
        val source: Conversation.Id?,
        val order: List<Conversation.Id>,
        val highlighted: Conversation.Id,
    )

    private var selecting by mutableStateOf<Selection?>(null)
    private val capturedKeys = mutableSetOf<Key>()
    var windowPreview: ((KeyEvent) -> Boolean)? = null
    var composerIsComposing: (() -> Boolean)? = null

    private val modifierKeys = when (modifier) {
        KeyboardShortcutModifier.ALT -> setOf(Key.AltLeft, Key.AltRight)
        KeyboardShortcutModifier.CONTROL -> setOf(Key.CtrlLeft, Key.CtrlRight)
        else -> error("Conversation switching requires Option or Control")
    }

    fun selection(tabs: AppTabsState): Selection? {
        val selection = selecting ?: return null
        if (selection.source != tabs.currentTab?.conversationId) return null
        val open = tabs.tabs.mapTo(mutableSetOf()) { it.conversationId }
        if (selection.highlighted !in open) return null
        return selection.copy(order = selection.order.filter { it in open })
    }

    fun cancel() { selecting = null }

    fun cancelForShortcut(): Boolean {
        if (selecting == null) return false
        cancel()
        return true
    }

    fun ownsKey(key: Key): Boolean = key in capturedKeys

    fun reset() {
        cancel()
        capturedKeys.clear()
    }

    fun choose(id: Conversation.Id, tabs: AppTabsState, select: (Conversation.Id, Conversation.Id?) -> Unit) {
        val selection = selection(tabs)
        cancel()
        if (selection != null && id != selection.source && id in selection.order) select(id, selection.source)
    }

    fun handleKey(
        key: Key,
        type: KeyEventType,
        modifiers: Set<KeyboardShortcutModifier>,
        tabs: AppTabsState,
        enabled: Boolean,
        reserved: Set<Set<KeyboardShortcutModifier>>,
        select: (Conversation.Id, Conversation.Id?) -> Unit,
    ): Boolean {
        if (type == KeyEventType.KeyUp && capturedKeys.remove(key)) return true
        if (!enabled || composerIsComposing?.invoke() == true) {
            cancel()
            return false
        }
        if (type == KeyEventType.KeyUp && key in modifierKeys && modifier !in modifiers) {
            val highlight = selecting?.highlighted ?: return false
            choose(highlight, tabs, select)
            return true
        }
        // The composer keeps focus, and Desktop can deliver typed text separately from the key press.
        if (type != KeyEventType.KeyDown) return type == KeyEventType.Unknown && selecting != null
        if (key in capturedKeys) return true
        if (key == Key.Escape && selecting != null) {
            cancel()
            capturedKeys += Key.Escape
            return true
        }
        if (key != Key.Tab || modifiers - KeyboardShortcutModifier.SHIFT != setOf(modifier)) {
            if (selecting == null) return false
            if (key !in modifierKeys) capturedKeys += key
            return true
        }
        if (modifiers in reserved) {
            cancel()
            return false
        }

        val selection = selection(tabs)
        if (selection == null && selecting != null) {
            cancel()
            return false
        }
        val order = selection?.order ?: tabs.conversationSwitchOrder()
        val source = tabs.currentTab?.conversationId
        if (order.isEmpty() || (order.size == 1 && order.single() == source)) return false
        val reverse = KeyboardShortcutModifier.SHIFT in modifiers
        val from = order.indexOf(selection?.highlighted ?: source)
        val next = when {
            from < 0 -> if (reverse) order.lastIndex else 0
            reverse -> (from + order.size - 1) % order.size
            else -> (from + 1) % order.size
        }
        selecting = Selection(source, order, order[next])
        capturedKeys += Key.Tab
        return true
    }
}

/** A layer in the current window: a focusable popup could lose the modifier's key-up. */
@Composable
internal fun ConversationTabSwitcherOverlay(
    selection: ConversationTabSwitcher.Selection,
    conversations: Map<Conversation.Id, Conversation>,
    activities: Map<Conversation.Id, ConversationActivityPresentation>,
    onSelect: (Conversation.Id) -> Unit,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val translation = LocalTranslation.current
    Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        Box(
            Modifier.matchParentSize().background(MaterialTheme.colorScheme.scrim.copy(alpha = 0.32f))
                .focusProperties { canFocus = false }
                .clearAndSetSemantics { }
                .clickable(remember { MutableInteractionSource() }, indication = null, onClick = onCancel)
        )
        Surface(
            Modifier.padding(24.dp).widthIn(max = 560.dp).fillMaxWidth().testTag("conversation-tab-switcher"),
            shape = MaterialTheme.shapes.large,
            tonalElevation = 6.dp,
            shadowElevation = 12.dp,
        ) {
            Column(Modifier.padding(12.dp)) {
                Text(
                    translation.text("chat.navigation.conversations"),
                    Modifier.padding(horizontal = 12.dp, vertical = 8.dp).semantics { heading() },
                    style = MaterialTheme.typography.titleMedium,
                )
                Column(Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()).selectableGroup()) {
                    for (id in selection.order) key(id) {
                        val highlighted = id == selection.highlighted
                        val row = remember { BringIntoViewRequester() }
                        LaunchedEffect(highlighted) { if (highlighted) row.bringIntoView() }
                        Surface(
                            shape = MaterialTheme.shapes.small,
                            color = if (highlighted) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surface,
                            modifier = Modifier.fillMaxWidth().bringIntoViewRequester(row)
                                .selectable(highlighted, role = Role.Tab, onClick = { onSelect(id) })
                                .testTag("conversation-tab-switcher-item:${id.value}"),
                        ) {
                            Row(
                                Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                val activity = activities.getValue(id)
                                CompactConversationIndicator(activity.indicator, activity.tooltip, mode = CompactIndicatorMode.ACTIVITY_OR_ATTENTION)
                                Text(conversations[id]?.effectiveDisplayName(translation)
                                    ?: translation.text("chat.navigation.conversationFallback"))
                            }
                        }
                    }
                }
            }
        }
    }
}
