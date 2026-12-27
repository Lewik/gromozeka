package com.gromozeka.application.service

import com.gromozeka.domain.model.AgentSkill
import com.gromozeka.domain.model.AgentSkillFile
import com.gromozeka.domain.model.AgentSkillPackage
import com.gromozeka.domain.model.AgentSkillPackageSource
import com.gromozeka.domain.model.Project
import com.gromozeka.shared.uuid.uuid7
import kotlin.time.Instant
import org.springframework.stereotype.Service

@Service
class ProjectAgentSkillTemplates {
    private val templates = AgentSkillPackageParser().let { parser ->
        listOf("memory-read", "memory-write").map { name ->
            val path = "/agent-skill-templates/$name/SKILL.md"
            val content = checkNotNull(javaClass.getResourceAsStream(path)) {
                "Missing bundled Agent Skill template: $path"
            }.use { it.readBytes() }
            parser.parse(AgentSkillPackageSource(name, listOf(AgentSkillFile("SKILL.md", content))))
        }
    }
    private val materialization = AgentSkill.MaterializationPlan(
        AgentSkill.MaterializationPlan.Policy.NOT_REQUIRED,
        "The template contains instructions only and has no workspace resources.",
    )

    fun instantiate(projectId: Project.Id, now: Instant): List<AgentSkillPackage> = templates.map { template ->
        template.toPackage(
            id = AgentSkill.Id("skill:${uuid7()}"),
            projectId = projectId,
            materializationPlan = materialization,
            createdAt = now,
            updatedAt = now,
        )
    }
}
