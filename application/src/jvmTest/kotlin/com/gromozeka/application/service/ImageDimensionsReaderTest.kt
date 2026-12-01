package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class ImageDimensionsReaderTest {
    @Test
    fun `reads supported image headers without decoding pixels`() {
        assertEquals(dimensions(1920, 1080), ImageDimensionsReader.read(png(1920, 1080), "image/png"))
        assertEquals(dimensions(640, 480), ImageDimensionsReader.read(gif(640, 480), "image/gif"))
        assertEquals(dimensions(800, 600), ImageDimensionsReader.read(jpeg(800, 600), "image/jpeg"))
        assertEquals(dimensions(4096, 512), ImageDimensionsReader.read(webpExtended(4096, 512), "image/webp"))
        assertEquals(dimensions(320, 240), ImageDimensionsReader.read(webpLossy(320, 240), "image/webp"))
        assertEquals(dimensions(123, 45), ImageDimensionsReader.read(webpLossless(123, 45), "image/webp"))
    }

    @Test
    fun `rejects corrupt and unsupported declared images`() {
        assertFailsWith<IllegalArgumentException> { ImageDimensionsReader.read(byteArrayOf(1, 2, 3), "image/png") }
        assertFailsWith<IllegalArgumentException> { ImageDimensionsReader.read(png(1, 1), "image/heic") }
        assertFailsWith<IllegalArgumentException> { ImageDimensionsReader.read(gif(1, 1), "image/png") }
    }

    private fun dimensions(width: Int, height: Int) = Conversation.Message.ImageDimensions(width, height)

    private fun png(width: Int, height: Int): ByteArray = ByteArray(24).also { bytes ->
        byteArrayOf(0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a)
            .copyInto(bytes)
        bytes.writeIntBe(8, 13)
        "IHDR".encodeToByteArray().copyInto(bytes, destinationOffset = 12)
        bytes.writeIntBe(16, width)
        bytes.writeIntBe(20, height)
    }

    private fun gif(width: Int, height: Int): ByteArray = ByteArray(10).also { bytes ->
        "GIF89a".encodeToByteArray().copyInto(bytes)
        bytes.writeShortLe(6, width)
        bytes.writeShortLe(8, height)
    }

    private fun jpeg(width: Int, height: Int): ByteArray = ByteArray(21).also { bytes ->
        bytes[0] = 0xff.toByte()
        bytes[1] = 0xd8.toByte()
        bytes[2] = 0xff.toByte()
        bytes[3] = 0xc0.toByte()
        bytes[4] = 0
        bytes[5] = 17
        bytes[6] = 8
        bytes.writeShortBe(7, height)
        bytes.writeShortBe(9, width)
    }

    private fun webpExtended(width: Int, height: Int): ByteArray = ByteArray(30).also { bytes ->
        "RIFF".encodeToByteArray().copyInto(bytes)
        "WEBP".encodeToByteArray().copyInto(bytes, destinationOffset = 8)
        "VP8X".encodeToByteArray().copyInto(bytes, destinationOffset = 12)
        bytes[16] = 10
        bytes.writeInt24Le(24, width - 1)
        bytes.writeInt24Le(27, height - 1)
    }

    private fun webpLossy(width: Int, height: Int): ByteArray = ByteArray(30).also { bytes ->
        "RIFF".encodeToByteArray().copyInto(bytes)
        "WEBP".encodeToByteArray().copyInto(bytes, destinationOffset = 8)
        "VP8 ".encodeToByteArray().copyInto(bytes, destinationOffset = 12)
        bytes[23] = 0x9d.toByte()
        bytes[24] = 0x01
        bytes[25] = 0x2a
        bytes.writeShortLe(26, width)
        bytes.writeShortLe(28, height)
    }

    private fun webpLossless(width: Int, height: Int): ByteArray = ByteArray(25).also { bytes ->
        val encodedWidth = width - 1
        val encodedHeight = height - 1
        "RIFF".encodeToByteArray().copyInto(bytes)
        "WEBP".encodeToByteArray().copyInto(bytes, destinationOffset = 8)
        "VP8L".encodeToByteArray().copyInto(bytes, destinationOffset = 12)
        bytes[20] = 0x2f
        bytes[21] = encodedWidth.toByte()
        bytes[22] = ((encodedWidth ushr 8) or ((encodedHeight and 0x3) shl 6)).toByte()
        bytes[23] = (encodedHeight ushr 2).toByte()
        bytes[24] = (encodedHeight ushr 10).toByte()
    }

    private fun ByteArray.writeShortBe(offset: Int, value: Int) {
        this[offset] = (value ushr 8).toByte()
        this[offset + 1] = value.toByte()
    }

    private fun ByteArray.writeShortLe(offset: Int, value: Int) {
        this[offset] = value.toByte()
        this[offset + 1] = (value ushr 8).toByte()
    }

    private fun ByteArray.writeIntBe(offset: Int, value: Int) {
        this[offset] = (value ushr 24).toByte()
        this[offset + 1] = (value ushr 16).toByte()
        this[offset + 2] = (value ushr 8).toByte()
        this[offset + 3] = value.toByte()
    }

    private fun ByteArray.writeInt24Le(offset: Int, value: Int) {
        this[offset] = value.toByte()
        this[offset + 1] = (value ushr 8).toByte()
        this[offset + 2] = (value ushr 16).toByte()
    }
}
