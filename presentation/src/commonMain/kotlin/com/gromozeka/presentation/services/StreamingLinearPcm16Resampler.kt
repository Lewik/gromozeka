package com.gromozeka.presentation.services

import com.gromozeka.shared.audio.SpeechPcmWav
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.roundToInt

internal class StreamingLinearPcm16Resampler(
    sourceSampleRate: Double,
    targetSampleRate: Int = SpeechPcmWav.SAMPLE_RATE,
) {
    private val sourceFramesPerOutputFrame: Double
    private var nextOutputSourceFrame = 0.0
    private var sourceFramesReceived = 0L
    private var previousSample: Float? = null

    init {
        require(sourceSampleRate.isFinite() && sourceSampleRate > 0.0) {
            "Source sample rate must be finite and positive: $sourceSampleRate"
        }
        require(targetSampleRate > 0) { "Target sample rate must be positive: $targetSampleRate" }
        sourceFramesPerOutputFrame = sourceSampleRate / targetSampleRate
    }

    fun resample(input: FloatArray): ShortArray {
        if (input.isEmpty()) return ShortArray(0)

        val chunkStart = sourceFramesReceived
        val chunkEnd = chunkStart + input.lastIndex
        var output = ShortArray(ceil((input.size + 1) / sourceFramesPerOutputFrame).toInt() + 2)
        var outputSize = 0

        while (true) {
            val lowerFrame = floor(nextOutputSourceFrame).toLong()
            val upperFrame = ceil(nextOutputSourceFrame).toLong()
            if (upperFrame > chunkEnd) break

            val lower = sampleAt(lowerFrame, chunkStart, input)
            val upper = sampleAt(upperFrame, chunkStart, input)
            val fraction = (nextOutputSourceFrame - lowerFrame).toFloat()
            val sample = lower + (upper - lower) * fraction
            if (outputSize == output.size) output = output.copyOf(output.size * 2)
            output[outputSize++] = sample.toPcm16()
            nextOutputSourceFrame += sourceFramesPerOutputFrame
        }

        sourceFramesReceived += input.size
        previousSample = input.last()
        return output.copyOf(outputSize)
    }

    private fun sampleAt(
        absoluteFrame: Long,
        chunkStart: Long,
        input: FloatArray,
    ): Float = when {
        absoluteFrame == chunkStart - 1 -> checkNotNull(previousSample) {
            "Previous PCM sample is unavailable at frame $absoluteFrame"
        }
        absoluteFrame in chunkStart..(chunkStart + input.lastIndex) -> input[(absoluteFrame - chunkStart).toInt()]
        else -> error("PCM frame $absoluteFrame is outside the available streaming window")
    }
}

internal fun ShortArray.toPcm16BigEndian(): ByteArray = toPcm16Bytes(bigEndian = true)

internal fun ShortArray.toPcm16LittleEndian(): ByteArray = toPcm16Bytes(bigEndian = false)

private fun ShortArray.toPcm16Bytes(bigEndian: Boolean): ByteArray {
    val output = ByteArray(size * 2)
    forEachIndexed { index, sample ->
        val value = sample.toInt() and 0xffff
        val first = if (bigEndian) value ushr 8 else value
        val second = if (bigEndian) value else value ushr 8
        output[index * 2] = first.toByte()
        output[index * 2 + 1] = second.toByte()
    }
    return output
}

private fun Float.toPcm16(): Short {
    val clipped = coerceIn(-1.0f, 1.0f)
    val scaled = if (clipped >= 0.0f) clipped * Short.MAX_VALUE else clipped * 32_768.0f
    return scaled.roundToInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
}
