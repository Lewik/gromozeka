package com.gromozeka.presentation.ui.session

import com.gromozeka.presentation.ui.LocalTranslation
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyItemScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import com.gromozeka.presentation.ui.icons.Icon
import com.gromozeka.presentation.ui.icons.Icons
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.gromozeka.presentation.ui.UiTestTag
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

@Composable
internal fun <T> FollowLatestLazyColumn(
    items: List<T>,
    itemKey: (T) -> Any,
    unreadKey: (T) -> Any? = itemKey,
    contentRevision: Any?,
    unreadLabel: (Int) -> String,
    unreadRevision: Any? = contentRevision,
    focusKey: Any? = null,
    focusItemKey: (T) -> Any? = itemKey,
    onFocusConsumed: () -> Unit = {},
    hasOlderItems: Boolean = false,
    hasNewerItems: Boolean = false,
    isLoadingHistory: Boolean = false,
    // Raw page boundaries can change even when all newly loaded rows are filtered out.
    paginationKey: Any? = null,
    onLoadOlder: () -> Unit = {},
    onLoadNewer: () -> Unit = {},
    onLoadLatest: () -> Unit = {},
    onVisibleItemChanged: (T?) -> Unit = {},
    onVisibleItemsChanged: (List<T>) -> Unit = {},
    modifier: Modifier = Modifier,
    contentPadding: PaddingValues = PaddingValues(0.dp),
    itemContent: @Composable LazyItemScope.(T, pauseFollowingLatest: () -> Unit) -> Unit,
) {
    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    var followingLatest by remember { mutableStateOf(true) }
    var hasUnreadContent by remember { mutableStateOf(false) }
    var unreadKeys by remember { mutableStateOf(emptySet<Any>()) }
    var previousItemKeys by remember { mutableStateOf<List<Any>?>(null) }
    var previousUnreadItemKeys by remember { mutableStateOf<List<Any>?>(null) }
    var previousUnreadKeys by remember { mutableStateOf<Set<Any>?>(null) }
    var previousUnreadRevision by remember { mutableStateOf<Any?>(null) }
    var followScrollsInProgress by remember { mutableIntStateOf(0) }
    val isAtBottom by remember {
        derivedStateOf {
            listState.layoutInfo.totalItemsCount == 0 || !listState.canScrollForward
        }
    }

    suspend fun performFollowLatestScroll(itemCount: Int) {
        followScrollsInProgress += 1
        try {
            listState.scrollToLatest(itemCount)
        } finally {
            followScrollsInProgress -= 1
        }
    }

    LaunchedEffect(listState) {
        var previousPosition = listState.position()
        snapshotFlow {
            ScrollObservation(
                position = listState.position(),
                isAtBottom = listState.layoutInfo.totalItemsCount == 0 || !listState.canScrollForward,
                isScrolling = listState.isScrollInProgress,
                isFollowScroll = followScrollsInProgress > 0,
            )
        }.collect { observation ->
            if (observation.isAtBottom) {
                followingLatest = true
                hasUnreadContent = false
                unreadKeys = emptySet()
            } else if (
                observation.isScrolling &&
                !observation.isFollowScroll &&
                observation.position < previousPosition
            ) {
                followingLatest = false
            }
            previousPosition = observation.position
        }
    }

    val itemKeys = items.map(itemKey)
    val unreadItems = items.mapIndexedNotNull { index, item ->
        unreadKey(item)?.let { itemKeys[index] to it }
    }
    val currentUnreadItemKeys = unreadItems.map { it.first }
    val currentUnreadKeys = unreadItems.mapTo(linkedSetOf()) { it.second }
    LaunchedEffect(itemKeys, contentRevision, unreadRevision) {
        val previousItems = previousItemKeys
        val previousUnread = previousUnreadKeys
        val prependOnly = previousItems != null && itemKeys.size > previousItems.size && itemKeys.takeLast(previousItems.size) == previousItems
        val previousLastUnread = previousUnreadItemKeys?.asReversed()?.firstNotNullOfOrNull { previousKey ->
            itemKeys.indexOfLast { it == previousKey }.takeIf { it >= 0 }
        } ?: -1
        val appendedUnreadKeys = if (previousLastUnread >= 0)
            items.drop(previousLastUnread + 1).mapNotNullTo(mutableSetOf(), unreadKey) else emptySet()
        val addedUnreadKeys = if (previousUnread == null || prependOnly) emptySet() else (currentUnreadKeys - previousUnread).intersect(appendedUnreadKeys)

        val unreadChanged = previousUnreadRevision != unreadRevision
        previousUnreadRevision = unreadRevision
        previousItemKeys = itemKeys
        previousUnreadItemKeys = currentUnreadItemKeys
        previousUnreadKeys = currentUnreadKeys

        when {
            items.isEmpty() -> {
                followingLatest = true
                hasUnreadContent = false
                unreadKeys = emptySet()
            }

            followingLatest -> performFollowLatestScroll(items.size)
            previousItems != null && !prependOnly && unreadChanged -> {
                hasUnreadContent = true
                unreadKeys = unreadKeys + addedUnreadKeys
            }
        }
    }

    LaunchedEffect(focusKey, itemKeys) {
        if (focusKey == null) return@LaunchedEffect
        val targetIndex = items.indexOfFirst { focusItemKey(it) == focusKey }
        if (targetIndex < 0) return@LaunchedEffect

        followingLatest = false
        hasUnreadContent = false
        unreadKeys = emptySet()
        listState.scrollToItem(targetIndex)
        onFocusConsumed()
    }

    LaunchedEffect(listState) {
        snapshotFlow {
            val layoutInfo = listState.layoutInfo
            val lastIndex = layoutInfo.totalItemsCount - 1
            LayoutRevision(
                viewportWidth = layoutInfo.viewportSize.width,
                viewportHeight = layoutInfo.viewportSize.height,
                totalItemsCount = layoutInfo.totalItemsCount,
                lastItemSize = layoutInfo.visibleItemsInfo.firstOrNull { it.index == lastIndex }?.size,
            )
        }
            .distinctUntilChanged()
            .drop(1)
            .collect { revision ->
                if (followingLatest && revision.totalItemsCount > 0) {
                    performFollowLatestScroll(revision.totalItemsCount)
                }
            }
    }

    LaunchedEffect(listState, items, hasOlderItems, hasNewerItems, isLoadingHistory, paginationKey) {
        snapshotFlow { listState.layoutInfo.visibleItemsInfo.map { it.key } }.distinctUntilChanged().collect { keys ->
            val keySet = keys.toSet()
            val visibleItems = items.filter { itemKey(it) in keySet }
            val first = items.indexOfFirst { itemKey(it) in keySet }
            val last = items.indexOfLast { itemKey(it) in keySet }
            onVisibleItemsChanged(visibleItems)
            onVisibleItemChanged(visibleItems.firstOrNull())
            if (!isLoadingHistory && !followingLatest && first in 0..2 && hasOlderItems) onLoadOlder()
            if (!isLoadingHistory && last >= items.size - 3 && last >= 0 && hasNewerItems) onLoadNewer()
        }
    }

    Box(modifier = modifier) {
        val pauseFollowingLatest = { followingLatest = false }
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .testTag(UiTestTag.MessageList.value),
            state = listState,
            contentPadding = contentPadding,
        ) {
            items(items = items, key = itemKey) { item ->
                itemContent(item, pauseFollowingLatest)
            }
        }

        if (!isAtBottom || hasNewerItems) {
            ScrollToLatestButton(
                label = unreadLabel(unreadKeys.size).takeIf { hasUnreadContent },
                onClick = {
                    followingLatest = true
                    hasUnreadContent = false
                    unreadKeys = emptySet()
                    if (hasNewerItems) onLoadLatest()
                    else coroutineScope.launch { performFollowLatestScroll(items.size) }
                },
            )
        }
    }
}

@Composable
private fun BoxScope.ScrollToLatestButton(
    label: String?,
    onClick: () -> Unit,
) {
    val localization = LocalTranslation.current
    val modifier = Modifier
        .align(Alignment.BottomCenter)
        .padding(12.dp)
        .testTag(UiTestTag.UnreadMessagesButton.value)
    if (label == null) {
        FilledTonalIconButton(
            onClick = onClick,
            modifier = modifier,
        ) {
            Icon(Icons.Default.ArrowDownward, contentDescription = localization.text("chat.history.scrollToLatest"))
        }
    } else {
        FilledTonalButton(
            onClick = onClick,
            modifier = modifier,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.ArrowDownward, contentDescription = localization.text("chat.history.scrollToLatest"))
                Spacer(Modifier.width(6.dp))
                Text(label)
            }
        }
    }
}

private suspend fun LazyListState.scrollToLatest(itemCount: Int) {
    if (itemCount <= 0) return
    val latestIndex = itemCount - 1
    if (layoutInfo.visibleItemsInfo.none { it.index == latestIndex }) {
        scrollToItem(latestIndex)
    }
    val layout = layoutInfo
    val latestItem = layout.visibleItemsInfo.firstOrNull { it.index == latestIndex } ?: return
    val remaining = latestItem.offset.toLong() + latestItem.size + layout.afterContentPadding - layout.viewportEndOffset
    if (remaining > 0) {
        scrollBy(remaining.toFloat())
    }
}

private fun LazyListState.position(): ScrollPosition = ScrollPosition(
    itemIndex = firstVisibleItemIndex,
    itemOffset = firstVisibleItemScrollOffset,
)

private data class ScrollPosition(
    val itemIndex: Int,
    val itemOffset: Int,
) : Comparable<ScrollPosition> {
    override fun compareTo(other: ScrollPosition): Int =
        compareValuesBy(this, other, ScrollPosition::itemIndex, ScrollPosition::itemOffset)
}

private data class ScrollObservation(
    val position: ScrollPosition,
    val isAtBottom: Boolean,
    val isScrolling: Boolean,
    val isFollowScroll: Boolean,
)

private data class LayoutRevision(
    val viewportWidth: Int,
    val viewportHeight: Int,
    val totalItemsCount: Int,
    val lastItemSize: Int?,
)
