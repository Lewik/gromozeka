package com.gromozeka.domain.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
sealed interface UserDeviceSettings {
    val uiSettings: UiSettings
    val soundSettings: SoundSettings
    val voiceInputSettings: VoiceInputSettings
    val messageTranslationSettings: MessageTranslationSettings
    val showSystemMessages: Boolean
    val showOriginalJson: Boolean

    @Serializable
    @SerialName("desktop")
    data class Desktop(
        override val uiSettings: UiSettings = UiSettings(),
        override val soundSettings: SoundSettings = SoundSettings(),
        override val voiceInputSettings: VoiceInputSettings = VoiceInputSettings(),
        override val messageTranslationSettings: MessageTranslationSettings = MessageTranslationSettings(),
        override val showSystemMessages: Boolean = true,
        override val showOriginalJson: Boolean = false,
        val inputSettings: DesktopInputSettings = DesktopInputSettings(),
        val windowSettings: DesktopWindowSettings = DesktopWindowSettings(),
        val turnCompletionNotificationsEnabled: Boolean = false,
    ) : UserDeviceSettings

    @Serializable
    @SerialName("android")
    data class Android(
        override val uiSettings: UiSettings = UiSettings(),
        override val soundSettings: SoundSettings = SoundSettings(),
        override val voiceInputSettings: VoiceInputSettings = VoiceInputSettings(),
        override val messageTranslationSettings: MessageTranslationSettings = MessageTranslationSettings(),
        override val showSystemMessages: Boolean = true,
        override val showOriginalJson: Boolean = false,
        val keepScreenAwakeDuringVoice: Boolean = true,
    ) : UserDeviceSettings

    @Serializable
    @SerialName("ios")
    data class Ios(
        override val uiSettings: UiSettings = UiSettings(),
        override val soundSettings: SoundSettings = SoundSettings(),
        override val voiceInputSettings: VoiceInputSettings = VoiceInputSettings(),
        override val messageTranslationSettings: MessageTranslationSettings = MessageTranslationSettings(),
        override val showSystemMessages: Boolean = true,
        override val showOriginalJson: Boolean = false,
        val keepScreenAwakeDuringVoice: Boolean = true,
    ) : UserDeviceSettings

    @Serializable
    @SerialName("web")
    data class Web(
        override val uiSettings: UiSettings = UiSettings(),
        override val soundSettings: SoundSettings = SoundSettings(),
        override val voiceInputSettings: VoiceInputSettings = VoiceInputSettings(),
        override val messageTranslationSettings: MessageTranslationSettings = MessageTranslationSettings(),
        override val showSystemMessages: Boolean = true,
        override val showOriginalJson: Boolean = false,
    ) : UserDeviceSettings

    @Serializable
    data class UiSettings(
        val languageCode: String = "en",
        val theme: ThemeSettings = ThemeSettings(),
        val showTabsAtBottom: Boolean = false,
        val cornerControlsPlacement: CornerControlsPlacement = CornerControlsPlacement.OFF,
        val uiScale: Float = 1.0f,
        val fontScale: Float = 1.0f,
    ) {
        init {
            require(languageCode.isNotBlank()) { "Device language code must not be blank" }
            require(uiScale > 0.0f) { "UI scale must be positive" }
            require(fontScale > 0.0f) { "Font scale must be positive" }
        }
    }

    @Serializable
    enum class CornerControlsPlacement {
        OFF,
        LEFT,
        RIGHT,
        BOTH;

        val showsLeft: Boolean get() = this == LEFT || this == BOTH
        val showsRight: Boolean get() = this == RIGHT || this == BOTH
    }

    @Serializable
    data class ThemeSettings(
        val id: String = "dark",
        val overrideEnabled: Boolean = false,
    ) {
        init {
            require(id.isNotBlank()) { "Theme id must not be blank" }
        }
    }

    @Serializable
    data class SoundSettings(
        val attentionSoundsEnabled: Boolean = true,
        val activitySoundsEnabled: Boolean = true,
        val errorSoundsEnabled: Boolean = true,
        val volume: Float = 1.0f,
    ) {
        init {
            require(volume in 0.0f..1.0f) { "Sound volume must be between 0.0 and 1.0" }
        }
    }

    @Serializable
    data class VoiceInputSettings(
        val autoSend: Boolean = true,
        val allowIndependentTranscriptionAcrossTabs: Boolean = false,
        val audioInputId: AudioInput.Id = AudioInput.SystemDefault.id,
    )

    @Serializable
    data class MessageTranslationSettings(
        val enabled: Boolean = false,
        val targetLanguage: String? = null,
        val displayMode: DisplayMode = DisplayMode.BELOW,
        val threadOverrides: Map<String, ThreadOverride> = emptyMap(),
    ) {
        init {
            require(targetLanguage == null || targetLanguage.matches(LANGUAGE_PATTERN)) {
                "Message translation language is invalid"
            }
            require(threadOverrides.size <= 256 && threadOverrides.keys.all { it.isNotBlank() && it.length <= 255 }) {
                "Message translation thread overrides are invalid"
            }
        }

        fun resolve(threadId: String, interfaceLanguage: String): Resolved {
            val override = threadOverrides[threadId]
            return Resolved(
                enabled = override?.enabled ?: enabled,
                targetLanguage = override?.targetLanguage ?: targetLanguage ?: interfaceLanguage.lowercase(),
                displayMode = override?.displayMode ?: displayMode,
            )
        }

        @Serializable
        enum class DisplayMode { SIDE_BY_SIDE, BELOW, REPLACE, HOVER }

        @Serializable
        data class ThreadOverride(
            val enabled: Boolean? = null,
            val targetLanguage: String? = null,
            val displayMode: DisplayMode? = null,
        ) {
            init {
                require(targetLanguage == null || targetLanguage.matches(LANGUAGE_PATTERN)) {
                    "Message translation thread language is invalid"
                }
            }
        }

        data class Resolved(
            val enabled: Boolean,
            val targetLanguage: String,
            val displayMode: DisplayMode,
        )

        private companion object {
            val LANGUAGE_PATTERN = Regex("[a-z]{2,3}(-[a-z0-9]{2,8})*")
        }
    }

    @Serializable
    data class DesktopInputSettings(
        val muteSystemAudioDuringPtt: Boolean = true,
    )

    @Serializable
    data class DesktopWindowSettings(
        val alwaysOnTop: Boolean = false,
    )
}
