package com.gromozeka.domain.service

import com.gromozeka.domain.model.ThreadVoiceSession

interface ThreadVoiceSegmentIngressService {
    /** Durably accepts one finalized segment for its session-bound Conversation Runtime. */
    suspend fun submit(
        session: ThreadVoiceSession,
        segment: ThreadVoiceSession.Segment,
    ): Boolean
}
