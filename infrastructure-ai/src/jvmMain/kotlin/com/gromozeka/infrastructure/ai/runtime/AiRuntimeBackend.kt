package com.gromozeka.infrastructure.ai.runtime

import com.gromozeka.domain.service.ResolvedAiRuntime
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiRequestTokenEstimate
import com.gromozeka.domain.model.ai.AiRequestTokenEstimator
import com.gromozeka.domain.model.ai.AiRuntimeCapabilities
import com.gromozeka.domain.service.AiRuntime

interface AiRuntimeBackend {
    fun supports(connectionKind: AiConnection.Kind): Boolean

    fun capabilities(
        connection: AiConnection,
        modelConfiguration: AiModelConfiguration,
    ): AiRuntimeCapabilities = AiRuntimeCapabilities()

    fun tokenEstimator(runtime: ResolvedAiRuntime): AiRequestTokenEstimator = AiRequestTokenEstimate

    fun createRuntime(
        runtime: ResolvedAiRuntime,
        workspaceRootPath: String?
    ): AiRuntime
}
