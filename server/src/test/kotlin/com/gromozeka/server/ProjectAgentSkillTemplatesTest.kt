package com.gromozeka.server

import com.gromozeka.application.service.ActivateAgentSkillToolCallback
import com.gromozeka.application.service.AgentSkillApplicationService
import com.gromozeka.application.service.AgentSkillMaterializationPlanAnalyzer
import com.gromozeka.domain.model.AgentDefinition
import com.gromozeka.domain.model.AgentSkill
import com.gromozeka.domain.model.AgentSkillFile
import com.gromozeka.domain.model.AgentSkillPackageSource
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.Settings
import com.gromozeka.domain.model.User
import com.gromozeka.domain.repository.AgentRepository
import com.gromozeka.domain.repository.AgentSkillRepository
import com.gromozeka.domain.repository.ProjectRepository
import com.gromozeka.domain.service.AgentSkillDomainService
import com.gromozeka.domain.service.ProjectDomainService
import com.gromozeka.domain.tool.TOOL_CONTEXT_AGENT_DEFINITION_ID
import com.gromozeka.domain.tool.TOOL_CONTEXT_PROJECT_ID
import com.gromozeka.domain.tool.ToolExecutionContext
import com.gromozeka.server.testsupport.app.ServerTestHarness
import java.sql.DriverManager
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.context.ConfigurableApplicationContext

@EnabledIfEnvironmentVariable(named = "GROMOZEKA_POSTGRES_RUNTIME_TEST", matches = "true")
class ProjectAgentSkillTemplatesTest {
    @Test
    fun `template copies are editable and startup does not overwrite or restore them`() = runBlocking<Unit> {
        val url = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_URL"))
        val username = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_USER"))
        val password = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_PASSWORD"))
        val schema = "skill_templates_${UUID.randomUUID().toString().replace("-", "")}"
        fun start() = ServerTestHarness(
            settings = Settings(), subscriptionSession = null, aiCatalogTransform = { it }, systemProperties = mapOf(
                "gromozeka.postgres.jdbc-url" to url,
                "gromozeka.postgres.username" to username,
                "gromozeka.postgres.password" to password,
                "gromozeka.postgres.schema" to schema,
                "gromozeka.llm.cassette.mode" to "replay-only",
            ),
        )

        try {
            val existingProjectId = Project.Id("existing-project")
            val (freshId, edited, custom) = start().use { harness ->
                val context = harness.context
                val import = skillImporter(context)
                val now = Clock.System.now()
                // Persist through the raw repository to represent a project from before template provisioning.
                context.getBean(ProjectRepository::class.java)
                    .save(Project(existingProjectId, "Existing project", createdAt = now, lastUsedAt = now))
                val custom = import.importPackage(existingProjectId, readSource("My existing project instructions."))

                val fresh = context.getBean(ProjectDomainService::class.java).create("New project")
                val library = context.getBean(AgentSkillDomainService::class.java)
                val seeded = library.findByProject(fresh.id).associateBy(AgentSkill::name)
                assertEquals(setOf("memory-read", "memory-write"), seeded.keys)
                assertTrue(seeded.values.all { it.projectId == fresh.id })
                assertTrue(seeded.values.all { it.materializationPlan.policy == AgentSkill.MaterializationPlan.Policy.NOT_REQUIRED })
                assertTrue(seeded.values.all { it.materializationPlan.analyzedByModelConfigurationId == null })
                assertTrue(seeded.getValue("memory-read").instructions.contains("memory_assertion_list"))
                assertTrue(seeded.getValue("memory-read").instructions.contains("memory_frame_search"))
                assertTrue(seeded.getValue("memory-read").instructions.contains("include_quotes"))
                assertTrue(seeded.getValue("memory-write").instructions.contains("memory_assertion_change"))
                assertTrue(seeded.getValue("memory-write").instructions.contains("memory_frame_definition_search"))
                val read = seeded.getValue("memory-read")
                val edited = import.importDirectoryPackage(
                    fresh.id, readSource("My edited instructions."), read.contentHash, User.Id("synthetic-user"),
                )
                assertEquals(read.id, edited.id)
                assertNotEquals(read.contentHash, edited.contentHash)
                library.delete(seeded.getValue("memory-write").id)
                assertActivation(context, fresh.id, edited)
                Triple(fresh.id, edited, custom)
            }

            start().use { harness ->
                val library = harness.context.getBean(AgentSkillDomainService::class.java)
                val oldProject = library.findByProject(existingProjectId).associateBy(AgentSkill::name)
                assertEquals(setOf("memory-read", "memory-write"), oldProject.keys)
                val retained = oldProject.getValue("memory-read")
                assertEquals(custom.id, retained.id)
                assertEquals(custom.contentHash, retained.contentHash)
                assertTrue(oldProject.getValue("memory-write").instructions.contains("memory_assertion_change"))
                val onlySkill = library.findByProject(freshId).single()
                assertEquals(edited.id, onlySkill.id)
                assertEquals(edited.contentHash, onlySkill.contentHash)
                val editedPackage = assertNotNull(library.exportPackage(edited.id))
                assertEquals("SKILL.md", editedPackage.files.single().path)
                assertTrue(editedPackage.files.single().content.decodeToString().contains("My edited instructions."))
            }
        } finally {
            DriverManager.getConnection(url, username, password).use { connection ->
                connection.createStatement().use { it.execute("DROP SCHEMA IF EXISTS $schema CASCADE") }
            }
        }
    }

    private fun skillImporter(context: ConfigurableApplicationContext) = AgentSkillApplicationService(
        context.getBean(AgentSkillRepository::class.java), context.getBean(AgentRepository::class.java),
        context.getBean(ProjectRepository::class.java), AgentSkillMaterializationPlanAnalyzer { _, _ ->
            AgentSkill.MaterializationPlan(AgentSkill.MaterializationPlan.Policy.NOT_REQUIRED, "Test package has no workspace resources.")
        },
    )

    private suspend fun assertActivation(context: ConfigurableApplicationContext, projectId: Project.Id, skill: AgentSkill) {
        val agents = context.getBean(AgentRepository::class.java)
        val base = agents.findAll().first { it.type is AgentDefinition.Type.Global }
        val agent = agents.save(base.copy(
            id = AgentDefinition.Id("project:${projectId.value}:agent:skill-template-test"),
            name = "Memory test agent",
            projectId = projectId,
            type = AgentDefinition.Type.Project,
            skills = listOf(skill.id),
        ))
        val opened = context.getBean(ActivateAgentSkillToolCallback::class.java).call(
            """{"name":"memory-read"}""",
            ToolExecutionContext(mapOf(TOOL_CONTEXT_PROJECT_ID to projectId.value, TOOL_CONTEXT_AGENT_DEFINITION_ID to agent.id.value)),
        )
        val result = Json.parseToJsonElement(opened).jsonObject
        assertEquals(skill.instructions, result.getValue("instructions").jsonPrimitive.content)
        assertEquals(skill.contentHash, result.getValue("content_hash").jsonPrimitive.content)
    }

    private fun readSource(instructions: String) = AgentSkillPackageSource("memory-read", listOf(AgentSkillFile(
        "SKILL.md",
        "---\nname: memory-read\ndescription: A personal memory skill.\n---\n\n$instructions\n".encodeToByteArray(),
    )))
}
