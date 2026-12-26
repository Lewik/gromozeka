package com.gromozeka.presentation.ui

import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import com.gromozeka.domain.model.Conversation
import com.gromozeka.presentation.ui.icons.Icon
import com.gromozeka.presentation.ui.icons.Icons
import com.gromozeka.presentation.ui.viewmodel.TabViewModel
import com.gromozeka.presentation.ui.session.ConversationActivityPresentation
import com.gromozeka.presentation.ui.session.CompactConversationIndicator
import com.gromozeka.presentation.ui.session.CompactIndicatorMode
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.launch

internal data class ConversationTabHeader(
    val conversationId: Conversation.Id,
    val title: String,
    val displayName: String = title,
    val activity: ConversationActivityPresentation,
    val pinned: Boolean = false,
)

internal object NavigationControlDefaults {
    val size = 48.dp
    val iconSize = 24.dp
}

private val tabNavigationLog = KLoggers.logger("ConversationNavigationTabs")
private val tabReorderStartDistance = 10.dp

@Composable
internal fun CustomTabRow(
    selectedTabIndex: Int,
    showTabsAtBottom: Boolean,
    isCompactLayout: Boolean = false,
    utilityTabsVisible: Boolean,
    onToggleUtilityTabs: () -> Unit,
    tabs: List<TabViewModel>,
    conversations: Map<Conversation.Id, Conversation>,
    activities: Map<Conversation.Id, ConversationActivityPresentation>,
    hoveredTabIndex: Int,
    onTabSelect: (Int?) -> Unit,
    onTabMove: suspend (Conversation.Id, Int) -> Unit,
    onTabHover: (Int) -> Unit,
    onTabHoverExit: () -> Unit,
    onRenameConversation: suspend (Conversation.Id, String) -> Unit,
    pinnedOperatorConversationId: Conversation.Id? = null,
    trailingContent: @Composable RowScope.() -> Unit = {},
) {
    val translation = LocalTranslation.current
    val headers = tabs.map { tab ->
        val conversation = conversations[tab.conversationId]
        val title = conversation?.effectiveDisplayName(translation) ?: translation.text("chat.navigation.conversationFallback")
        ConversationTabHeader(
            conversationId = tab.conversationId,
            title = title,
            displayName = conversation?.displayName.orEmpty(),
            activity = activities.getValue(tab.conversationId),
            pinned = tab.conversationId == pinnedOperatorConversationId,
        )
    }
    var renaming by remember { mutableStateOf<ConversationTabHeader?>(null) }

    ConversationNavigationTabs(
        selectedTabIndex = selectedTabIndex,
        showTabsAtBottom = showTabsAtBottom,
        isCompactLayout = isCompactLayout,
        utilityTabsVisible = utilityTabsVisible,
        onToggleUtilityTabs = onToggleUtilityTabs,
        headers = headers,
        hoveredTabIndex = hoveredTabIndex,
        onTabSelect = onTabSelect,
        onTabMove = onTabMove,
        onTabHover = onTabHover,
        onTabHoverExit = onTabHoverExit,
        onRename = { renaming = it },
        trailingContent = trailingContent,
    )

    renaming?.let { header ->
        NameEditDialog(
            isOpen = true,
            currentName = header.displayName,
            title = translation.renameConversationTitle,
            label = translation.conversationNameLabel,
            maxLength = 255,
            onRename = { onRenameConversation(header.conversationId, it) },
            onDismiss = { renaming = null },
        )
    }
}

/** Fixed-size utility tabs; conversations use names on desktop and a picker on narrow screens. */
@Composable
internal fun ConversationNavigationTabs(
    selectedTabIndex: Int,
    showTabsAtBottom: Boolean,
    isCompactLayout: Boolean,
    headers: List<ConversationTabHeader>,
    hoveredTabIndex: Int,
    onTabSelect: (Int?) -> Unit,
    onTabMove: suspend (Conversation.Id, Int) -> Unit,
    onTabHover: (Int) -> Unit,
    onTabHoverExit: () -> Unit,
    onRename: (ConversationTabHeader) -> Unit,
    modifier: Modifier = Modifier,
    utilityTabsVisible: Boolean = true,
    onToggleUtilityTabs: () -> Unit = {},
    trailingContent: @Composable RowScope.() -> Unit = {},
) {
    val translation = LocalTranslation.current
    val scope = rememberCoroutineScope()
    val dragStartDistancePx = with(LocalDensity.current) { tabReorderStartDistance.toPx() }
    val tabCenters = remember { mutableMapOf<Conversation.Id, Float>() }
    var dragState by remember { mutableStateOf<ConversationTabReorderState?>(null) }
    val headerIds = headers.map(ConversationTabHeader::conversationId)
    val headersById = headers.associateBy(ConversationTabHeader::conversationId)
    val displayedHeaders = dragState?.originalOrder?.mapNotNull(headersById::get) ?: headers
    val selectedConversationId = headers.getOrNull(selectedTabIndex - 3)?.conversationId

    LaunchedEffect(headerIds) {
        val current = dragState
        if (current != null && !current.settling && headerIds != current.originalOrder) {
            dragState = null
        }
    }

    BoxWithConstraints(modifier.fillMaxWidth().testTag(UiTestTag.TabRow.value)) {
        val compact = isCompactLayout || maxWidth < 600.dp
        Row(Modifier.fillMaxWidth().height(NavigationControlDefaults.size)
            .background(MaterialTheme.colorScheme.surface).selectableGroup()) {
            val utilityToggleLabel = translation.text(
                if (utilityTabsVisible) "chat.navigation.hideUtilities" else "chat.navigation.showUtilities"
            )
            OptionalTooltip(utilityToggleLabel) {
                NavigationAction(
                    onClick = onToggleUtilityTabs,
                    enabled = dragState == null,
                    modifier = Modifier.size(NavigationControlDefaults.size).testTag(UiTestTag.UtilityTabsToggle.value),
                ) {
                    Icon(
                        Icons.AutoMirrored.Filled.KeyboardArrowRight,
                        contentDescription = utilityToggleLabel,
                        modifier = Modifier.size(NavigationControlDefaults.iconSize)
                            .testTag(if (utilityTabsVisible) "utility-tabs-arrow-left" else "utility-tabs-arrow-right")
                            .graphicsLayer { rotationZ = if (utilityTabsVisible) 180f else 0f },
                    )
                }
            }
            if (utilityTabsVisible) {
                val utilityTabs = listOf(
                    Triple(Icons.Default.Folder, translation.text("projectsTabTooltip"), UiTestTag.ProjectsTab.value),
                    Triple(Icons.Default.Face, translation.text("chat.navigation.agents"), UiTestTag.AgentsTab.value),
                    Triple(Icons.Default.Settings, translation.text("settingsTooltip"), UiTestTag.SettingsTab.value),
                )
                utilityTabs.forEachIndexed { index, (icon, title, tag) ->
                    OptionalTooltip(title) {
                        NavigationTab(
                            selected = selectedTabIndex == index,
                            showTabsAtBottom = showTabsAtBottom,
                            onClick = { onTabSelect(if (index == 0) null else -index) },
                            modifier = Modifier.size(NavigationControlDefaults.size).testTag(tag),
                        ) {
                            Icon(icon, contentDescription = title, modifier = Modifier.size(NavigationControlDefaults.iconSize))
                        }
                    }
                }
            }
            if (headers.isNotEmpty()) {
                if (compact) {
                    ConversationTabPicker(
                        headers, selectedTabIndex, showTabsAtBottom, onTabSelect, onRename,
                        Modifier.weight(1f).fillMaxHeight(),
                    )
                } else {
                    displayedHeaders.forEachIndexed { index, header ->
                        key(header.conversationId) {
                            // Keep pointer input in the fixed layout slot; only drawing offsets move during drag.
                            val currentDrag = dragState
                            val isDragged = currentDrag?.conversationId == header.conversationId
                            val neighbourOffset = rememberConversationTabOffset(
                                target = if (currentDrag != null && !isDragged) {
                                    currentDrag.neighbourTargetOffset(index)
                                } else 0f,
                                animate = currentDrag != null,
                            )
                            Box(
                                Modifier.weight(1f).fillMaxHeight()
                                    .onGloballyPositioned { coordinates ->
                                        tabCenters[header.conversationId] = coordinates.boundsInRoot().center.x
                                    }
                                    .pointerInput(header.conversationId, headerIds) {
                                        detectConversationTabHorizontalDragGestures(
                                            minimumDragDistance = dragStartDistancePx,
                                            onDragStart = start@{
                                                if (dragState != null) return@start false
                                                val order = headerIds
                                                val centers = order.map { tabCenters[it] ?: return@start false }
                                                onTabHoverExit()
                                                dragState = ConversationTabReorderState.start(
                                                    conversationId = header.conversationId,
                                                    order = order,
                                                    slotCenters = centers,
                                                )
                                                true
                                            },
                                            onHorizontalDrag = { _, amount ->
                                                val current = dragState?.takeIf {
                                                    it.conversationId == header.conversationId && !it.settling
                                                } ?: return@detectConversationTabHorizontalDragGestures
                                                current.dragBy(amount)
                                            },
                                            onDragEnd = {
                                                val current = dragState?.takeIf {
                                                    it.conversationId == header.conversationId && !it.settling
                                                } ?: return@detectConversationTabHorizontalDragGestures
                                                val targetIndex = current.targetIndex
                                                scope.launch {
                                                    try {
                                                        current.beginSettling()
                                                        val persistence = if (current.changed) async {
                                                            try {
                                                                onTabMove(current.conversationId, targetIndex)
                                                                null
                                                            } catch (cancelled: CancellationException) {
                                                                throw cancelled
                                                            } catch (error: Exception) {
                                                                error
                                                            }
                                                        } else null
                                                        current.settleIntoTarget()
                                                        persistence?.await()?.let { error ->
                                                            tabNavigationLog.warn(error) {
                                                                "Failed to move conversation tab: ${error.message}"
                                                            }
                                                            current.returnToSource()
                                                        }
                                                    } finally {
                                                        if (dragState === current) dragState = null
                                                    }
                                                }
                                            },
                                            onDragCancel = {
                                                if (dragState?.conversationId == header.conversationId) {
                                                    dragState = null
                                                }
                                            },
                                        )
                                    }
                                    .onTabHover({ onTabHover(index) }, onTabHoverExit)
                                    .zIndex(if (isDragged) 1f else 0f)
                                    .graphicsLayer {
                                        translationX = if (isDragged) currentDrag.translationX() else neighbourOffset.value
                                    }
                                    .then(
                                        if (isDragged) Modifier.background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        else Modifier
                                    ),
                            ) {
                                OptionalTooltip(header.title.takeIf { dragState == null }) {
                                    NavigationTab(
                                        selected = header.conversationId == selectedConversationId,
                                        showTabsAtBottom = showTabsAtBottom,
                                        onClick = select@{
                                            if (dragState != null) return@select
                                            val canonicalIndex = headers.indexOfFirst {
                                                it.conversationId == header.conversationId
                                            }
                                            check(canonicalIndex >= 0) { "Displayed tab is missing from canonical headers" }
                                            onTabSelect(canonicalIndex)
                                        },
                                        modifier = Modifier.fillMaxSize().testTag(UiTestTag.SessionTab(index).value),
                                    ) {
                                        ConversationActivitySlot(header, Modifier.size(24.dp))
                                        Spacer(Modifier.width(8.dp))
                                        if (header.pinned) {
                                            Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.size(14.dp).testTag("pinned-operator"))
                                            Spacer(Modifier.width(4.dp))
                                        }
                                        Text(header.title, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        // Both slots stay allocated: activity, attention and hover never move the title.
                                        Box(Modifier.size(20.dp), contentAlignment = Alignment.Center) {
                                            if (dragState == null && hoveredTabIndex == index) IconButton(
                                                onClick = { onRename(header) },
                                                modifier = Modifier.size(20.dp).testTag(UiTestTag.SessionTabRename(index).value),
                                            ) { Icon(Icons.Default.Edit, translation.text("chat.navigation.renameTab"), Modifier.size(16.dp)) }
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            } else {
                Spacer(Modifier.weight(1f))
            }
            trailingContent()
        }
    }
}

@Composable
private fun ConversationTabPicker(
    headers: List<ConversationTabHeader>,
    selectedTabIndex: Int,
    showTabsAtBottom: Boolean,
    onTabSelect: (Int?) -> Unit,
    onRename: (ConversationTabHeader) -> Unit,
    modifier: Modifier,
) {
    val translation = LocalTranslation.current
    var expanded by remember { mutableStateOf(false) }
    val current = headers.getOrNull(selectedTabIndex - 3)
    Box(modifier) {
        // A focus-triggered picker tooltip would cover the open menu and intercept its hover.
        OptionalTooltip(current?.title?.takeUnless { expanded }) {
            NavigationTab(
                selected = current != null,
                showTabsAtBottom = showTabsAtBottom,
                onClick = { expanded = true },
                modifier = Modifier.fillMaxSize().testTag("conversation-tab-picker"),
            ) {
                ConversationActivitySlot(current, Modifier.size(24.dp))
                Spacer(Modifier.width(8.dp))
                Text(current?.title ?: translation.text("chat.navigation.conversations"), Modifier.weight(1f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
                BadgedBox(badge = { if (headers.any { it.activity.indicator.unread })
                    Badge(Modifier.size(6.dp).testTag("conversation-picker-unread")) }) {
                    Icon(Icons.Default.ExpandMore, contentDescription = null, modifier = Modifier.size(20.dp))
                }
            }
        }
        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.widthIn(min = 240.dp, max = 360.dp),
            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 1f),
        ) {
            headers.forEachIndexed { index, header ->
                OptionalTooltip(header.title) {
                    DropdownMenuItem(
                        text = {
                            Text(header.title, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                fontWeight = if (header == current) FontWeight.SemiBold else FontWeight.Normal)
                        },
                        onClick = { expanded = false; onTabSelect(index) },
                        leadingIcon = {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                ConversationActivitySlot(header, Modifier.size(24.dp))
                                if (header.pinned) Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.size(14.dp))
                            }
                        },
                        trailingIcon = {
                            IconButton(
                                onClick = { expanded = false; onRename(header) },
                                modifier = Modifier.size(40.dp).testTag(UiTestTag.SessionTabRename(index).value),
                            ) { Icon(Icons.Default.Edit, translation.text("chat.navigation.renameTab"), Modifier.size(18.dp)) }
                        },
                        modifier = Modifier.testTag(UiTestTag.SessionTab(index).value)
                            .semantics { selected = header == current },
                    )
                }
            }
        }
    }
}

@Composable
private fun ConversationActivitySlot(header: ConversationTabHeader?, modifier: Modifier) {
    Box(modifier.testTag("conversation-activity-slot:${header?.conversationId?.value.orEmpty()}"), contentAlignment = Alignment.Center) {
        if (header != null) {
            CompactConversationIndicator(header.activity.indicator, header.activity.tooltip,
                if (header.activity.indicator.unread) Modifier.testTag(UiTestTag.ConversationUnread(header.conversationId.value).value) else Modifier,
                mode = CompactIndicatorMode.ACTIVITY_OR_ATTENTION)
        }
    }
}

@Composable
internal fun NavigationTab(
    selected: Boolean,
    showTabsAtBottom: Boolean,
    onClick: () -> Unit,
    modifier: Modifier,
    enabled: Boolean = true,
    content: @Composable RowScope.() -> Unit,
) {
    Tab(
        selected = selected,
        onClick = onClick,
        enabled = enabled,
        selectedContentColor = MaterialTheme.colorScheme.onSurface,
        unselectedContentColor = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.navigationIndicator(selected, showTabsAtBottom),
    ) { NavigationControlContent(content) }
}

@Immutable
internal data class NavigationActionColors(
    val containerColor: Color,
    val contentColor: Color,
    val selectedContainerColor: Color,
    val selectedContentColor: Color,
    val disabledContainerColor: Color,
    val disabledContentColor: Color,
)

internal object NavigationActionDefaults {
    @Composable
    fun colors(
        containerColor: Color = Color.Transparent,
        contentColor: Color = MaterialTheme.colorScheme.onSurfaceVariant,
        selectedContainerColor: Color = containerColor,
        selectedContentColor: Color = MaterialTheme.colorScheme.onSurface,
        disabledContainerColor: Color = Color.Transparent,
        disabledContentColor: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.38f),
    ) = NavigationActionColors(
        containerColor = containerColor,
        contentColor = contentColor,
        selectedContainerColor = selectedContainerColor,
        selectedContentColor = selectedContentColor,
        disabledContainerColor = disabledContainerColor,
        disabledContentColor = disabledContentColor,
    )

    @Composable
    fun tonalColors(
        selectedContainerColor: Color = MaterialTheme.colorScheme.primaryContainer,
        selectedContentColor: Color = MaterialTheme.colorScheme.onPrimaryContainer,
    ) = colors(
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
        contentColor = MaterialTheme.colorScheme.onSurface,
        selectedContainerColor = selectedContainerColor,
        selectedContentColor = selectedContentColor,
        disabledContainerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
    )

    @Composable
    fun surfaceColors() = colors(
        containerColor = MaterialTheme.colorScheme.surface,
        contentColor = MaterialTheme.colorScheme.onSurface,
        selectedContainerColor = MaterialTheme.colorScheme.surface,
        selectedContentColor = MaterialTheme.colorScheme.onSurface,
        disabledContainerColor = MaterialTheme.colorScheme.surface,
    )

    @Composable
    fun filledColors(
        containerColor: Color = MaterialTheme.colorScheme.primary,
        contentColor: Color = MaterialTheme.colorScheme.onPrimary,
    ) = colors(
        containerColor = containerColor,
        contentColor = contentColor,
        selectedContainerColor = containerColor,
        selectedContentColor = contentColor,
        disabledContainerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.12f),
    )
}

@Composable
internal fun NavigationAction(
    onClick: () -> Unit,
    modifier: Modifier,
    selected: Boolean = false,
    enabled: Boolean = true,
    showIndication: Boolean = true,
    colors: NavigationActionColors = NavigationActionDefaults.colors(),
    content: @Composable RowScope.() -> Unit,
) {
    val interactionSource = remember { MutableInteractionSource() }
    val containerColor = when {
        !enabled -> colors.disabledContainerColor
        selected -> colors.selectedContainerColor
        else -> colors.containerColor
    }
    val contentColor = when {
        !enabled -> colors.disabledContentColor
        selected -> colors.selectedContentColor
        else -> colors.contentColor
    }
    CompositionLocalProvider(LocalContentColor provides contentColor) {
        Row(
            modifier.background(containerColor)
                .semantics { this.selected = selected }
                .clickable(
                    interactionSource = interactionSource,
                    indication = if (showIndication) LocalIndication.current else null,
                    enabled = enabled,
                    role = Role.Button,
                    onClick = onClick,
                )
                .padding(horizontal = 8.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
    }
}

@Composable
private fun NavigationControlContent(content: @Composable RowScope.() -> Unit) {
    Row(
        Modifier.fillMaxSize().padding(horizontal = 8.dp),
        horizontalArrangement = Arrangement.Center,
        verticalAlignment = Alignment.CenterVertically,
        content = content,
    )
}

@Composable
internal fun NavigationActionLabel(text: String, modifier: Modifier = Modifier) {
    Box(
        modifier.size(NavigationControlDefaults.iconSize),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = text,
            modifier = Modifier.fillMaxWidth(),
            textAlign = TextAlign.Center,
            style = MaterialTheme.typography.labelLarge,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun Modifier.navigationIndicator(selected: Boolean, showTabsAtBottom: Boolean): Modifier {
    val indicator = MaterialTheme.colorScheme.primary
    return drawWithContent {
        drawContent()
        if (selected) {
            val height = 3.dp.toPx()
            drawRect(indicator, Offset(0f, if (showTabsAtBottom) 0f else size.height - height), Size(size.width, height))
        }
    }
}
