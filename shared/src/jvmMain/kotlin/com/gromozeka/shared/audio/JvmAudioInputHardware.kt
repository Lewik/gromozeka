package com.gromozeka.shared.audio

import java.security.MessageDigest
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.AudioSystem
import javax.sound.sampled.DataLine
import javax.sound.sampled.Mixer
import javax.sound.sampled.TargetDataLine

data class JvmAudioInputDescriptor(
    val id: String,
    val displayName: String,
)

object JvmAudioInputHardware {
    fun supportsDefault(format: AudioFormat): Boolean =
        AudioSystem.isLineSupported(DataLine.Info(TargetDataLine::class.java, format))

    fun inputs(format: AudioFormat): List<JvmAudioInputDescriptor> {
        val lineInfo = DataLine.Info(TargetDataLine::class.java, format)
        return AudioSystem.getMixerInfo()
            .mapNotNull { info ->
                runCatching { AudioSystem.getMixer(info) }
                    .getOrNull()
                    ?.takeIf { it.isLineSupported(lineInfo) }
                    ?.let {
                        JvmAudioInputDescriptor(
                            id = "mixer-${info.stableId()}",
                            displayName = info.displayName(),
                        )
                    }
            }
            .distinctBy { it.id }
            .sortedBy { it.displayName.lowercase() }
    }

    fun open(format: AudioFormat, inputId: String?): TargetDataLine {
        val lineInfo = DataLine.Info(TargetDataLine::class.java, format)
        return if (inputId == null) {
            AudioSystem.getLine(lineInfo) as TargetDataLine
        } else {
            resolveMixer(inputId).getLine(lineInfo) as TargetDataLine
        }
    }

    private fun resolveMixer(inputId: String): Mixer =
        AudioSystem.getMixerInfo()
            .firstOrNull { "mixer-${it.stableId()}" == inputId }
            ?.let(AudioSystem::getMixer)
            ?: error("Audio input is not available: $inputId")

    private fun Mixer.Info.displayName(): String =
        listOf(name.trim(), vendor.trim())
            .filter(String::isNotBlank)
            .distinct()
            .joinToString(" - ")
            .ifBlank { "Audio input" }

    private fun Mixer.Info.stableId(): String =
        MessageDigest.getInstance("SHA-256")
            .digest("$name\u0000$vendor\u0000$description\u0000$version".encodeToByteArray())
            .take(12)
            .joinToString("") { "%02x".format(it) }
}
