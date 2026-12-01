package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation

internal object ImageDimensionsReader {
    fun read(bytes: ByteArray, mediaType: String): Conversation.Message.ImageDimensions {
        val normalized = mediaType.substringBefore(';').trim().lowercase()
        return when (normalized) {
            "image/png" -> readPng(bytes)
            "image/jpeg" -> readJpeg(bytes)
            "image/gif" -> readGif(bytes)
            "image/webp" -> readWebp(bytes)
            else -> invalid(normalized, "unsupported image format")
        }
    }

    private fun readPng(bytes: ByteArray): Conversation.Message.ImageDimensions {
        val signature = byteArrayOf(
            0x89.toByte(), 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a,
        )
        if (bytes.size < 24 || !bytes.copyOfRange(0, signature.size).contentEquals(signature) ||
            bytes.uint32Be(8) != 13L || bytes.ascii(12, 4) != "IHDR") {
            invalid("image/png", "missing PNG header")
        }
        return dimensions(bytes.uint32Be(16), bytes.uint32Be(20), "image/png")
    }

    private fun readGif(bytes: ByteArray): Conversation.Message.ImageDimensions {
        val header = bytes.asciiOrNull(0, 6)
        if (header !in setOf("GIF87a", "GIF89a") || bytes.size < 10) {
            invalid("image/gif", "missing GIF header")
        }
        return dimensions(bytes.uint16Le(6).toLong(), bytes.uint16Le(8).toLong(), "image/gif")
    }

    private fun readJpeg(bytes: ByteArray): Conversation.Message.ImageDimensions {
        if (bytes.size < 4 || bytes.u8(0) != 0xff || bytes.u8(1) != 0xd8) {
            invalid("image/jpeg", "missing JPEG start marker")
        }
        var offset = 2
        while (offset < bytes.size) {
            while (offset < bytes.size && bytes.u8(offset) == 0xff) offset++
            if (offset >= bytes.size) break
            val marker = bytes.u8(offset++)
            if (marker == 0x00 || marker == 0xff) continue
            if (marker == 0xd9 || marker == 0xda) break
            if (marker == 0x01 || marker in 0xd0..0xd8) continue
            if (offset + 1 >= bytes.size) invalid("image/jpeg", "truncated JPEG segment")
            val segmentLength = bytes.uint16Be(offset)
            if (segmentLength < 2 || offset + segmentLength > bytes.size) {
                invalid("image/jpeg", "invalid JPEG segment length")
            }
            if (marker in JPEG_START_OF_FRAME_MARKERS) {
                if (segmentLength < 8) invalid("image/jpeg", "truncated JPEG frame header")
                return dimensions(
                    bytes.uint16Be(offset + 5).toLong(),
                    bytes.uint16Be(offset + 3).toLong(),
                    "image/jpeg",
                )
            }
            offset += segmentLength
        }
        invalid("image/jpeg", "missing JPEG frame dimensions")
    }

    private fun readWebp(bytes: ByteArray): Conversation.Message.ImageDimensions {
        if (bytes.size < 20 || bytes.asciiOrNull(0, 4) != "RIFF" || bytes.asciiOrNull(8, 4) != "WEBP") {
            invalid("image/webp", "missing WebP header")
        }
        return when (bytes.asciiOrNull(12, 4)) {
            "VP8X" -> {
                if (bytes.size < 30) invalid("image/webp", "truncated VP8X header")
                dimensions(bytes.uint24Le(24) + 1, bytes.uint24Le(27) + 1, "image/webp")
            }
            "VP8 " -> {
                if (bytes.size < 30 || bytes.u8(23) != 0x9d || bytes.u8(24) != 0x01 || bytes.u8(25) != 0x2a) {
                    invalid("image/webp", "invalid VP8 frame header")
                }
                dimensions(
                    (bytes.uint16Le(26) and 0x3fff).toLong(),
                    (bytes.uint16Le(28) and 0x3fff).toLong(),
                    "image/webp",
                )
            }
            "VP8L" -> {
                if (bytes.size < 25 || bytes.u8(20) != 0x2f) invalid("image/webp", "invalid VP8L header")
                val b0 = bytes.u8(21)
                val b1 = bytes.u8(22)
                val b2 = bytes.u8(23)
                val b3 = bytes.u8(24)
                dimensions(
                    (1 + b0 + ((b1 and 0x3f) shl 8)).toLong(),
                    (1 + ((b1 and 0xc0) shr 6) + (b2 shl 2) + ((b3 and 0x0f) shl 10)).toLong(),
                    "image/webp",
                )
            }
            else -> invalid("image/webp", "unsupported WebP chunk")
        }
    }

    private fun dimensions(width: Long, height: Long, mediaType: String): Conversation.Message.ImageDimensions {
        if (width !in 1..Int.MAX_VALUE.toLong() || height !in 1..Int.MAX_VALUE.toLong()) {
            invalid(mediaType, "invalid pixel dimensions")
        }
        return Conversation.Message.ImageDimensions(width.toInt(), height.toInt())
    }

    private fun ByteArray.u8(offset: Int): Int {
        if (offset !in indices) invalid("image", "truncated image data")
        return this[offset].toInt() and 0xff
    }

    private fun ByteArray.uint16Be(offset: Int): Int = (u8(offset) shl 8) or u8(offset + 1)
    private fun ByteArray.uint16Le(offset: Int): Int = u8(offset) or (u8(offset + 1) shl 8)
    private fun ByteArray.uint24Le(offset: Int): Long =
        u8(offset).toLong() or (u8(offset + 1).toLong() shl 8) or (u8(offset + 2).toLong() shl 16)

    private fun ByteArray.uint32Be(offset: Int): Long =
        (u8(offset).toLong() shl 24) or (u8(offset + 1).toLong() shl 16) or
            (u8(offset + 2).toLong() shl 8) or u8(offset + 3).toLong()

    private fun ByteArray.ascii(offset: Int, length: Int): String =
        asciiOrNull(offset, length) ?: invalid("image", "truncated image data")

    private fun ByteArray.asciiOrNull(offset: Int, length: Int): String? =
        takeIf { offset >= 0 && length >= 0 && offset + length <= size }
            ?.let { copyOfRange(offset, offset + length).decodeToString() }

    private fun invalid(mediaType: String, reason: String): Nothing =
        throw IllegalArgumentException("Cannot determine dimensions for $mediaType: $reason")

    private val JPEG_START_OF_FRAME_MARKERS = setOf(
        0xc0, 0xc1, 0xc2, 0xc3, 0xc5, 0xc6, 0xc7, 0xc9, 0xca, 0xcb, 0xcd, 0xce, 0xcf,
    )
}
