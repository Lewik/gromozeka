package com.gromozeka.infrastructure.db.persistence

import com.gromozeka.domain.model.AgentSkillPackage
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.repository.ProjectProvisioningRepository
import org.springframework.stereotype.Service

@Service
class ExposedProjectProvisioningRepository(private val skills: ExposedAgentSkillRepository) : ProjectProvisioningRepository {
    override suspend fun create(project: Project, skillTemplates: List<AgentSkillPackage>): Project = dbQuery {
        insertProjectRow(project)
        skills.seedProjectSkillTemplates(project.id, skillTemplates)
        project
    }

    override suspend fun seedSkillTemplates(projectId: Project.Id, skillTemplates: List<AgentSkillPackage>) = dbQuery {
        skills.seedProjectSkillTemplates(projectId, skillTemplates)
    }
}
