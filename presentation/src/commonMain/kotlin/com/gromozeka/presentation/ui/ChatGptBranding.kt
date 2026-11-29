package com.gromozeka.presentation.ui

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.gromozeka.presentation.ui.icons.Icon
import com.gromozeka.presentation.ui.icons.Icons

@Composable
internal fun ChatGptLogo(modifier: Modifier = Modifier) {
    Icon(
        imageVector = Icons.Default.ChatGpt,
        contentDescription = null,
        modifier = modifier,
    )
}

@Composable
internal fun ChatGptSignInButton(
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val darkSurface = MaterialTheme.colorScheme.background.luminance() < 0.5f
    val container = if (darkSurface) Color.White else Color.Black
    val content = if (darkSurface) Color.Black else Color.White
    Button(
        onClick = onClick,
        enabled = enabled,
        modifier = modifier.testTag("siwc-sign-in"),
        colors = ButtonDefaults.buttonColors(
            containerColor = container,
            contentColor = content,
            disabledContainerColor = container.copy(alpha = 0.38f),
            disabledContentColor = content.copy(alpha = 0.6f),
        ),
    ) {
        ChatGptLogo(Modifier.testTag("siwc-sign-in-logo"))
        Spacer(Modifier.width(8.dp))
        Text(label)
    }
}
