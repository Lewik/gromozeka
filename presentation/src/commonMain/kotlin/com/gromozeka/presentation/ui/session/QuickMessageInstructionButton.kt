package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import com.gromozeka.domain.model.MessageInstructionGroup
import com.gromozeka.presentation.ui.LocalTranslation
import com.gromozeka.presentation.ui.NavigationAction
import com.gromozeka.presentation.ui.NavigationActionDefaults
import com.gromozeka.presentation.ui.NavigationActionLabel
import com.gromozeka.presentation.ui.NavigationControlDefaults
import com.gromozeka.presentation.ui.OptionalTooltip
import com.gromozeka.presentation.ui.displayDescription
import com.gromozeka.presentation.ui.displayShortLabel
import com.gromozeka.presentation.ui.displayTitle

@Composable
fun QuickMessageInstructionButton(
    group: MessageInstructionGroup,
    activeInstructionIds: Set<String>,
    onSelect: (MessageInstructionGroup, Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val translation = LocalTranslation.current
    val activeIndex = group.controls.indexOfFirst { it.data.id in activeInstructionIds }
        .takeIf { it >= 0 }
        ?: group.selectedByDefault
    val activeControl = group.controls[activeIndex]
    val nextIndex = (activeIndex + 1) % group.controls.size
    val tooltip = "${group.displayTitle(translation)}: ${activeControl.data.displayTitle(translation)}\n" +
        activeControl.data.displayDescription(translation)

    OptionalTooltip(tooltip) {
        NavigationAction(
            onClick = { onSelect(group, nextIndex) },
            selected = activeControl.data.id == "mode_writable",
            colors = NavigationActionDefaults.surfaceColors(),
            modifier = modifier.size(NavigationControlDefaults.size),
        ) {
            NavigationActionLabel(activeControl.displayShortLabel(translation))
        }
    }
}
