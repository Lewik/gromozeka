package com.gromozeka.application.service.memory.semantic

import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectPermission
import com.gromozeka.domain.model.memory.MemoryNamespace
import com.gromozeka.domain.model.memory.semantic.MemoryRevision
import com.gromozeka.domain.service.ProjectAccessService

data class SemanticMemoryCaller(val projectId: Project.Id, val actor: MemoryRevision.Actor) {
    internal suspend fun bank(projects: ProjectAccessService, permission: ProjectPermission): MemoryNamespace {
        projects.requirePermission(actor.userId, projectId, permission)
        return MemoryNamespace.forProject(projectId)
    }
}
