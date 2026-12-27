package com.gromozeka.server

import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.coroutines.runBlocking
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import org.mockito.Mockito

class GromozekaControlMcpSurfaceTest {
    @Test
    fun `control MCP exposes the complete server-managed configuration surface`() = runBlocking<Unit> {
        val server = testUnifiedMcpFactory(
            testNativeToolProvider(
                listOf(
                    ProjectWorkspaceToolContributor(testServerToolFactory(),
                        projectAccessService = mock(),
                        workspaceService = mock(),
                        workspaceManagementService = mock(),
                        workerRegistry = mock(),
                        workerAccessService = mock(),
                    ),
                    AgentCatalogToolContributor(testServerToolFactory(),
                        agentService = mock(),
                        promptService = mock(),
                        skillService = mock(),
                        templateService = mock(),
                        projectAccessService = mock(),
                    ),
                    AiSettingsToolContributor(testServerToolFactory(),
                        aiConfigurationService = mock(),
                        aiCatalogManagementService = mock(),
                        settingsService = mock(),
                    ),
                    AiAdmissionToolContributor(testServerToolFactory(), admission = mock()),
                    McpServerCatalogToolContributor(testServerToolFactory(),
                        managementService = mock(),
                    ),
                    IdentityToolContributor(testServerToolFactory(),
                        userAdministrationService = mock(),
                        userDirectoryService = mock(),
                        securityAuditService = mock(),
                    ),
                    ConversationSearchToolContributor(testServerToolFactory(),
                        conversationSearchService = mock(),
                    ),
                    TranslationToolContributor(testServerToolFactory(),
                        translationService = mock(),
                        clientPresentationRegistry = mock(),
                    ),
                )
            )
        ).create(testControlMcpCaller())

        assertEquals(
            setOf(
                "grz_control_help",
                "grz_project_list",
                "grz_project_get",
                "grz_project_create",
                "grz_project_update",
                "grz_project_delete",
                "grz_workspace_list",
                "grz_workspace_get",
                "grz_workspace_create",
                "grz_workspace_update",
                "grz_workspace_delete",
                "grz_workspace_mount_create",
                "grz_workspace_mount_delete",
                "grz_worker_list",
                "grz_worker_access_get",
                "grz_worker_user_grant",
                "grz_worker_user_revoke",
                "grz_worker_project_grant",
                "grz_worker_project_revoke",
                "grz_worker_runtime_access_set",
                "grz_worker_revoke",
                "grz_runtime_template_get",
                "grz_agent_list",
                "grz_agent_get",
                "grz_agent_tool_catalog",
                "grz_agent_create",
                "grz_agent_update",
                "grz_agent_duplicate",
                "grz_agent_delete",
                "grz_prompt_list",
                "grz_prompt_get",
                "grz_prompt_create",
                "grz_prompt_update",
                "grz_prompt_delete",
                "grz_skill_list",
                "grz_skill_get",
                "grz_skill_import_inline",
                "grz_skill_export_inline",
                "grz_skill_delete",
                "grz_ai_catalog_get",
                "grz_ai_concurrency_group_upsert",
                "grz_ai_concurrency_group_delete",
                "grz_ai_tpm_group_upsert",
                "grz_ai_tpm_group_delete",
                "grz_ai_admission_status",
                "grz_ai_connection_upsert",
                "grz_ai_connection_delete",
                "grz_ai_model_spec_upsert",
                "grz_ai_model_spec_delete",
                "grz_ai_model_configuration_upsert",
                "grz_ai_model_configuration_delete",
                "grz_ai_runtime_assignment_set",
                "grz_default_agent_set",
                "grz_user_profile_get",
                "grz_user_profile_update",
                "grz_user_list",
                "grz_user_create",
                "grz_user_update",
                "grz_user_password_reset",
                "grz_user_directory",
                "grz_voice_speaker_list",
                "grz_voice_speaker_bind",
                "grz_security_audit_list",
                "grz_message_search",
                "grz_project_membership_list",
                "grz_project_membership_set",
                "grz_project_membership_remove",
                "grz_web_tools_update",
                "grz_mcp_server_list",
                "grz_mcp_server_get",
                "grz_mcp_server_create",
                "grz_mcp_server_update",
                "grz_mcp_server_refresh",
                "grz_mcp_server_delete",
                "grz_translation_list",
                "grz_translation_source",
                "grz_translation_get",
                "grz_translation_validate",
                "grz_translation_save",
                "grz_translation_customize",
                "grz_translation_delete",
                "grz_translation_select",
                "grz_translation_synchronize",
            ),
            server.tools.keys,
        )

        assertTrue(server.toolProperties("grz_agent_create").containsKey("projectId"))
        assertFalse(server.toolProperties("grz_agent_update").containsKey("projectId"))
        assertTrue(server.toolProperties("grz_prompt_create").containsKey("projectId"))
        assertFalse(server.toolProperties("grz_prompt_update").containsKey("projectId"))
        assertTrue(server.tools.getValue("grz_project_delete").tool.annotations?.destructiveHint == true)
        assertTrue(server.tools.getValue("grz_ai_catalog_get").tool.annotations?.readOnlyHint == true)

        val mcpConfigSchema = server.toolProperties("grz_mcp_server_create")
            .getValue("config")
            .jsonObject
        assertFalse(mcpConfigSchema.getValue("additionalProperties").jsonPrimitive.boolean)
        assertEquals(
            setOf("id", "namespace", "displayName", "workerId", "transport"),
            mcpConfigSchema.getValue("required").jsonArray
                .map { it.jsonPrimitive.content }
                .toSet(),
        )

        val transports = mcpConfigSchema.getValue("properties").jsonObject
            .getValue("transport").jsonObject
            .getValue("oneOf").jsonArray
        assertEquals(
            setOf("stdio", "bundled_stdio", "streamable_http"),
            transports.map { transport ->
                transport.jsonObject
                    .getValue("properties").jsonObject
                    .getValue("type").jsonObject
                    .getValue("const").jsonPrimitive.content
            }.toSet(),
        )
        val stdioProperties = transports
            .single { transport ->
                transport.jsonObject
                    .getValue("properties").jsonObject
                    .getValue("type").jsonObject
                    .getValue("const").jsonPrimitive.content == "stdio"
            }
            .jsonObject
            .getValue("properties").jsonObject
        assertEquals(
            "boolean",
            stdioProperties.getValue("ephemeralWorkingDirectory").jsonObject
                .getValue("type").jsonPrimitive.content,
        )
        assertTrue(
            mcpConfigSchema.getValue("properties").jsonObject
                .getValue("forwardGrzConversationContext").jsonObject
                .getValue("type").jsonPrimitive.content == "boolean"
        )
    }

    @Test
    fun `control help documents browser use self setup without exposing its token`() = runBlocking<Unit> {
        val provider = AiSettingsToolContributor(testServerToolFactory(),
            aiConfigurationService = mock(),
            aiCatalogManagementService = mock(),
            settingsService = mock(),
        )
        val result = provider.callbacks
            .single { it.definition.name == "grz_control_help" }
            .invokeStructured(testControlMcpContext(), buildJsonObject {})
        val guide = result.getValue("result").jsonObject
            .getValue("guide").jsonPrimitive.content

        assertContains(guide, "bundled_stdio")
        assertContains(guide, "runtime \"browser_use\"")
        assertContains(guide, "namespace \"playwright\"")
        assertContains(guide, "ephemeralWorkingDirectory true")
        assertContains(guide, "Settings > Downloads")
        assertContains(guide, "coexist with the official Playwright Extension")
        assertContains(guide, "Settings > Tools > Browser Use > Extension token")
        assertContains(guide, "every ordinary tab")
        assertContains(guide, "Never ask the user to paste PLAYWRIGHT_MCP_EXTENSION_TOKEN")
    }

    private fun NativeMcpHttpSession.toolProperties(name: String) =
        requireNotNull(tools.getValue(name).tool.inputSchema?.properties)

    private inline fun <reified T> mock(): T = Mockito.mock(T::class.java)
}
