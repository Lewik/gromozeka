package com.gromozeka.domain.service

interface LiveVoiceProvider {
    suspend fun open(
        runtime: ResolvedAiRuntime,
        instructions: String,
        voice: String,
        offerSdp: String,
    ): LiveVoiceConnection
}

data class LiveVoiceConnection(val sessionId: String, val answerSdp: String)
