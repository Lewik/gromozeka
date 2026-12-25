package com.gromozeka.domain.repository

import com.gromozeka.domain.model.AgentSkillPackage
import com.gromozeka.domain.model.Project

interface ProjectProvisioningRepository {
    /** Insert a new project and its initial Skill copies in the same transaction. */
    suspend fun create(project: Project, skillTemplates: List<AgentSkillPackage>): Project

    /** Seed each template at most once, keeping any same-name package already in the project. */
    suspend fun seedSkillTemplates(projectId: Project.Id, skillTemplates: List<AgentSkillPackage>)
}
