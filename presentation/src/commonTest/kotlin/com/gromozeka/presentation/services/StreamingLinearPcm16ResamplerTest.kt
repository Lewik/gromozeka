package com.gromozeka.presentation.services

import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class StreamingLinearPcm16ResamplerTest {
    @Test
    fun `48 kHz split input matches contiguous resampling`() {
        val input = FloatArray(48_000) { index -> sin(index * 0.017).toFloat() }

        val contiguous = StreamingLinearPcm16Resampler(48_000.0).resample(input)
        val split = resampleInChunks(input, sourceSampleRate = 48_000.0, chunkSizes = intArrayOf(137, 4_096, 311))

        assertEquals(16_000, contiguous.size)
        assertContentEquals(contiguous, split)
    }

    @Test
    fun `44 point 1 kHz split input preserves phase across chunk boundaries`() {
        val input = FloatArray(44_100) { index -> sin(index * 0.023).toFloat() }

        val contiguous = StreamingLinearPcm16Resampler(44_100.0).resample(input)
        val split = resampleInChunks(input, sourceSampleRate = 44_100.0, chunkSizes = intArrayOf(1, 257, 2_003, 89))

        assertEquals(16_000, contiguous.size)
        assertContentEquals(contiguous, split)
    }

    @Test
    fun `PCM16 byte encoders preserve signed samples`() {
        val samples = shortArrayOf(Short.MIN_VALUE, -1, 0, 1, Short.MAX_VALUE)

        assertContentEquals(
            byteArrayOf(0x80.toByte(), 0, 0xff.toByte(), 0xff.toByte(), 0, 0, 0, 1, 0x7f, 0xff.toByte()),
            samples.toPcm16BigEndian(),
        )
        assertContentEquals(
            byteArrayOf(0, 0x80.toByte(), 0xff.toByte(), 0xff.toByte(), 0, 0, 1, 0, 0xff.toByte(), 0x7f),
            samples.toPcm16LittleEndian(),
        )
    }

    private fun resampleInChunks(
        input: FloatArray,
        sourceSampleRate: Double,
        chunkSizes: IntArray,
    ): ShortArray {
        val resampler = StreamingLinearPcm16Resampler(sourceSampleRate)
        val output = mutableListOf<ShortArray>()
        var offset = 0
        var chunkIndex = 0
        while (offset < input.size) {
            val size = minOf(chunkSizes[chunkIndex++ % chunkSizes.size], input.size - offset)
            output += resampler.resample(input.copyOfRange(offset, offset + size))
            offset += size
        }
        val result = ShortArray(output.sumOf { it.size })
        var destination = 0
        output.forEach { chunk ->
            chunk.copyInto(result, destinationOffset = destination)
            destination += chunk.size
        }
        return result
    }
}
