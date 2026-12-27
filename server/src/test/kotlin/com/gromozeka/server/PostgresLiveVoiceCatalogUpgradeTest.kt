package com.gromozeka.server

import com.gromozeka.application.service.ProjectAgentSkillTemplates
import com.gromozeka.application.service.RuntimeCatalogBootstrapService
import com.gromozeka.application.service.RuntimeCatalogTemplateApplicationService
import com.gromozeka.domain.model.Prompt
import com.gromozeka.domain.model.RuntimeCatalogTemplateDefaults
import com.gromozeka.domain.model.ai.AiRuntimeAssignment
import com.gromozeka.domain.tool.AgentPreloadedTools
import com.gromozeka.infrastructure.db.persistence.ExposedAgentRepository
import com.gromozeka.infrastructure.db.persistence.ExposedAgentSkillRepository
import com.gromozeka.infrastructure.db.persistence.ExposedProjectProvisioningRepository
import com.gromozeka.infrastructure.db.persistence.ExposedProjectRepository
import com.gromozeka.infrastructure.db.persistence.ExposedPromptRepository
import com.gromozeka.infrastructure.db.persistence.ExposedRuntimeCatalogRepository
import com.zaxxer.hikari.HikariConfig
import com.zaxxer.hikari.HikariDataSource
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.jdbc.datasource.DriverManagerDataSource
import java.util.UUID
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

@EnabledIfEnvironmentVariable(named = "GROMOZEKA_POSTGRES_RUNTIME_TEST", matches = "true")
class PostgresLiveVoiceCatalogUpgradeTest {
    @Test
    fun `upgrade adds Operator and both roles without enabling Live`() = runBlocking {
        withExistingCatalog { fixture ->
            assertNull(fixture.agents.findById(fixture.operator.id))
            assertNull(fixture.prompts.findById(operatorRoleId))
            assertNull(fixture.prompts.findById(liveRoleId))

            fixture.upgrade()

            val operator = assertNotNull(fixture.agents.findById(fixture.operator.id))
            assertEquals(fixture.operator.name, operator.name)
            assertEquals(fixture.operator.prompts, operator.prompts)
            assertEquals(fixture.operator.runtimeSelection, operator.runtimeSelection)
            assertEquals(fixture.operator.tools, operator.tools)
            assertEquals(fixture.operatorRole.content, assertNotNull(fixture.prompts.findById(operatorRoleId)).content)
            assertEquals(fixture.liveRole.content, assertNotNull(fixture.prompts.findById(liveRoleId)).content)
            val catalog = assertNotNull(fixture.catalogs.find()).catalog
            assertNotNull(catalog.modelConfigurations.singleOrNull { it.providerModelId == liveModelId })
            assertNull(catalog.runtimeSelectionFor(AiRuntimeAssignment.Purpose.LIVE_VOICE))
        }
    }

    @Test
    fun `upgrade keeps existing edits and later startup does not reinstall deleted defaults`() = runBlocking {
        withExistingCatalog { fixture ->
            val oldDefault = assertNotNull(fixture.agents.findById(RuntimeCatalogTemplateDefaults.defaultAgentId))
            fixture.agents.save(fixture.operator.copy(
                name = "My Operator",
                tools = AgentPreloadedTools(listOf("grz_message_search")),
                runtimeSelection = oldDefault.runtimeSelection,
            ))
            fixture.prompts.save(fixture.operatorRole.copy(content = "My Operator instructions"))
            val customizedAgent = assertNotNull(fixture.agents.findById(fixture.operator.id))
            val customizedRole = assertNotNull(fixture.prompts.findById(operatorRoleId))

            fixture.upgrade()

            assertEquals(customizedAgent, fixture.agents.findById(fixture.operator.id))
            assertEquals(customizedRole, fixture.prompts.findById(operatorRoleId))
            assertEquals(oldDefault, fixture.agents.findById(RuntimeCatalogTemplateDefaults.defaultAgentId))
            assertNotNull(fixture.prompts.findById(liveRoleId))
            val revisionAfterUpgrade = fixture.catalogs.findRevision()

            fixture.agents.delete(fixture.operator.id)
            fixture.prompts.delete(liveRoleId)
            fixture.bootstrap.initialize()

            assertNull(fixture.agents.findById(fixture.operator.id))
            assertNull(fixture.prompts.findById(liveRoleId))
            assertEquals(customizedRole, fixture.prompts.findById(operatorRoleId))
            assertEquals(revisionAfterUpgrade, fixture.catalogs.findRevision())
        }
    }

    @Test
    fun `fresh catalog creates Live defaults without leaving a pending upgrade`() = runBlocking {
        withCatalogSchema { fixture, _ ->
            fixture.bootstrap.initialize()
            assertNotNull(fixture.agents.findById(fixture.operator.id))
            assertNotNull(fixture.prompts.findById(operatorRoleId))
            assertNotNull(fixture.prompts.findById(liveRoleId))

            fixture.prompts.delete(liveRoleId)
            fixture.bootstrap.initialize()
            assertNull(fixture.prompts.findById(liveRoleId))
        }
    }

    private class Fixture(val flyway: Flyway) {
        val templates = RuntimeCatalogTemplateApplicationService()
        val seed = templates.createSeed()
        val operator = seed.agents.single { it.id == RuntimeCatalogTemplateDefaults.operatorAgentId }
        val operatorRole = seed.prompts.single { it.id == operatorRoleId }
        val liveRole = seed.prompts.single { it.id == liveRoleId }
        val agents = ExposedAgentRepository(Json)
        val prompts = ExposedPromptRepository()
        val catalogs = ExposedRuntimeCatalogRepository(Json)
        val bootstrap = RuntimeCatalogBootstrapService(
            templates = templates,
            bootstrapRepository = catalogs,
            projects = ExposedProjectRepository(),
            skillTemplates = ProjectAgentSkillTemplates(),
            provisioning = ExposedProjectProvisioningRepository(ExposedAgentSkillRepository(Json)),
        )

        suspend fun initializeBeforeUpgrade(sql: JdbcTemplate) {
            seed.prompts.filterNot { it.id == operatorRoleId || it.id == liveRoleId }.forEach { prompts.save(it) }
            seed.agents.filterNot { it.id == operator.id }.forEach { agents.save(it) }
            sql.update("INSERT INTO runtime_catalog_configuration (id, default_agent_id, revision) VALUES ('primary', ?, 0)",
                seed.aiCatalog.defaultAgentId.value)
            catalogs.replace(0, seed.aiCatalog.copy(
                modelSpecs = seed.aiCatalog.modelSpecs.filterNot { it.id == liveModelId },
                modelConfigurations = seed.aiCatalog.modelConfigurations.filterNot { it.providerModelId == liveModelId },
            ))
        }

        fun upgrade() {
            flyway.migrate()
            bootstrap.initialize()
        }
    }

    private suspend fun withExistingCatalog(block: suspend (Fixture) -> Unit) =
        withCatalogSchema(targetVersion = "114") { fixture, sql ->
            fixture.initializeBeforeUpgrade(sql)
            block(fixture)
        }

    private suspend fun withCatalogSchema(
        targetVersion: String? = null,
        block: suspend (Fixture, JdbcTemplate) -> Unit,
    ) {
        val url = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_URL"))
        val user = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_USER"))
        val databasePassword = requireNotNull(System.getenv("GROMOZEKA_POSTGRES_PASSWORD"))
        val schema = "live_voice_upgrade_${UUID.randomUUID().toString().replace("-", "")}"
        val admin = DriverManagerDataSource(url, user, databasePassword)
        fun migrations() = Flyway.configure().dataSource(admin).schemas(schema).defaultSchema(schema)
            .locations("classpath:db/migration/postgres")

        try {
            val initialMigration = migrations()
            if (targetVersion != null) initialMigration.target(targetVersion)
            initialMigration.load().migrate()
            HikariDataSource(HikariConfig().apply {
                jdbcUrl = url
                username = user
                password = databasePassword
                maximumPoolSize = 2
                connectionInitSql = "SET search_path TO \"$schema\", public"
            }).use { pool ->
                Database.connect(pool)
                block(Fixture(migrations().load()), JdbcTemplate(pool))
            }
        } finally {
            JdbcTemplate(admin).execute("DROP SCHEMA IF EXISTS $schema CASCADE")
        }
    }

    private companion object {
        val operatorRoleId = Prompt.Id("global:operator.role.md")
        val liveRoleId = Prompt.Id("global:live-voice.role.md")
        const val liveModelId = "gpt-live-1.2"
    }
}
