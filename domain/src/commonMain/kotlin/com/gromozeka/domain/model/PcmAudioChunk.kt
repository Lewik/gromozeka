package com.gromozeka.domain.model

import kotlinx.serialization.Serializable

@Serializable
enum class PcmByteOrder {
    BIG_ENDIAN,
    LITTLE_ENDIAN,
}

@Serializable
data class PcmAudioChunk(
    val sequenceNumber: Int,
    val data: ByteArray,
    val sampleRate: Int = 16_000,
    val channels: Int = 1,
    val bitsPerSample: Int = 16,
    val byteOrder: PcmByteOrder = PcmByteOrder.BIG_ENDIAN,
) {
    init {
        require(sequenceNumber >= 0) { "PCM chunk sequence number must not be negative" }
        require(sampleRate > 0) { "PCM chunk sample rate must be positive" }
        require(channels > 0) { "PCM chunk channel count must be positive" }
        require(bitsPerSample == 16) { "Only PCM16 chunks are supported" }
        require(data.size % (channels * bitsPerSample / 8) == 0) {
            "PCM chunk byte size must align with frame size"
        }
    }
}
