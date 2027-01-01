package com.gromozeka.presentation.ui.session

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.gromozeka.domain.model.UserDeviceSettings
import com.gromozeka.presentation.ui.LocalTranslation

@Composable
internal fun MessageTranslationControl(
    settings: UserDeviceSettings.MessageTranslationSettings,
    threadId: String,
    interfaceLanguage: String,
    onChange: (UserDeviceSettings.MessageTranslationSettings) -> Unit,
) {
    val translation = LocalTranslation.current
    val override = settings.threadOverrides[threadId]
    val resolved = settings.resolve(threadId, interfaceLanguage)
    var languageMenu by remember { mutableStateOf(false) }
    var modeMenu by remember { mutableStateOf(false) }

    FlowRow(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 2.dp).testTag("message-translation-controls"),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
        itemVerticalAlignment = Alignment.CenterVertically,
    ) {
        Text(translation.text("messageTranslation.title"))
        Switch(
            checked = resolved.enabled,
            onCheckedChange = { enabled ->
                onChange(if (override == null) settings.copy(enabled = enabled) else settings.withThreadOverride(
                    threadId, override.copy(enabled = enabled),
                ))
            },
        )
        Row {
            OutlinedButton(onClick = { languageMenu = true }, enabled = resolved.enabled) {
                Text(resolved.targetLanguage)
            }
            DropdownMenu(expanded = languageMenu, onDismissRequest = { languageMenu = false }) {
                languageOptions(interfaceLanguage).forEach { language ->
                    DropdownMenuItem(text = { Text(language) }, onClick = {
                        onChange(if (override == null) settings.copy(targetLanguage = language) else settings.withThreadOverride(
                            threadId, override.copy(targetLanguage = language),
                        ))
                        languageMenu = false
                    })
                }
            }
        }
        Row {
            OutlinedButton(onClick = { modeMenu = true }, enabled = resolved.enabled) {
                Text(translation.text("messageTranslation.mode.${resolved.displayMode.name.lowercase()}"))
            }
            DropdownMenu(expanded = modeMenu, onDismissRequest = { modeMenu = false }) {
                UserDeviceSettings.MessageTranslationSettings.DisplayMode.entries.forEach { mode ->
                    DropdownMenuItem(
                        text = { Text(translation.text("messageTranslation.mode.${mode.name.lowercase()}")) },
                        onClick = {
                            onChange(if (override == null) settings.copy(displayMode = mode) else settings.withThreadOverride(
                                threadId, override.copy(displayMode = mode),
                            ))
                            modeMenu = false
                        },
                    )
                }
            }
        }
        OutlinedButton(onClick = {
            onChange(if (override == null) {
                settings.withThreadOverride(threadId, UserDeviceSettings.MessageTranslationSettings.ThreadOverride(
                    enabled = resolved.enabled,
                    targetLanguage = resolved.targetLanguage,
                    displayMode = resolved.displayMode,
                ))
            } else {
                settings.copy(threadOverrides = settings.threadOverrides - threadId)
            })
        }) {
            Text(translation.text(if (override == null) "messageTranslation.useThreadOverride" else "messageTranslation.useGlobal"))
        }
    }
}

private fun UserDeviceSettings.MessageTranslationSettings.withThreadOverride(
    threadId: String,
    override: UserDeviceSettings.MessageTranslationSettings.ThreadOverride,
): UserDeviceSettings.MessageTranslationSettings = copy(threadOverrides = threadOverrides + (threadId to override))

private fun languageOptions(interfaceLanguage: String): List<String> =
    listOf(interfaceLanguage.lowercase(), "en", "ru", "he", "de", "fr", "es", "pt-br", "ja", "ko", "zh-hans")
        .distinct()
