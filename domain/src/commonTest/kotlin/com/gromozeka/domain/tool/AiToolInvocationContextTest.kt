package com.gromozeka.domain.tool

import com.gromozeka.domain.tool.AiToolContextField.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import kotlin.test.*

class AiToolInvocationContextTest {
    private val server = AiToolMetadata(executionScope = AiToolExecutionScope.SERVER)
    private val rename = server.withContextRequirements(USER, CONVERSATION)
    private val file = AiToolMetadata(executionScope = AiToolExecutionScope.WORKSPACE)
    private val worker = AiToolMetadata(executionScope = AiToolExecutionScope.WORKER)
    private val noBindings = AiToolContextBindings()
    private fun descriptor(metadata: AiToolMetadata) = AiToolDescriptor(
        AiToolDefinition("test", "Test", """{"type":"object","properties":{"text":{"type":"string"}},"required":["text"],"additionalProperties":false}"""), metadata)
    private fun schema(
        metadata: AiToolMetadata,
        bindings: AiToolContextBindings = noBindings,
        surface: AiToolInvocationSurface = AiToolInvocationSurface.CONVERSATION_RUNTIME,
    ) = Json.parseToJsonElement(descriptor(metadata).withInvocationContext(surface, bindings).definition.inputSchema).jsonObject
    private fun envelope(
        metadata: AiToolMetadata,
        bindings: AiToolContextBindings = noBindings,
        surface: AiToolInvocationSurface = AiToolInvocationSurface.CONVERSATION_RUNTIME,
    ) = schema(metadata, bindings, surface).getValue("properties").jsonObject.getValue("_grz").jsonObject
    private fun parse(
        metadata: AiToolMetadata,
        input: String,
        bound: ToolExecutionContext? = null,
        surface: AiToolInvocationSurface = AiToolInvocationSurface.CONVERSATION_RUNTIME,
    ) = metadata.parseInvocationInput(Json.parseToJsonElement(input), bound, surface)

    @Test fun renameRequiresConversationOnlyOutsideBoundRuntime() {
        assertEquals(setOf("async", "conversation_id"), envelope(rename).getValue("properties").jsonObject.keys)
        assertEquals(listOf(JsonPrimitive("conversation_id")), envelope(rename).getValue("required").jsonArray.toList())
        assertEquals(setOf("text", "_grz"), schema(rename).getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
        assertEquals(setOf("async"), envelope(rename, AiToolContextBindings.ConversationRuntime).getValue("properties").jsonObject.keys)
    }

    @Test fun fileNeedsMountForInternalAndExternalCallsUnlessExplicitlyBound() {
        for (bindings in listOf(noBindings, AiToolContextBindings.ConversationRuntime)) {
            val value = envelope(file, bindings)
            assertEquals(listOf(JsonPrimitive("workspace_mount_id")), value.getValue("required").jsonArray.toList())
            assertFalse("worker_id" in value.getValue("properties").jsonObject)
        }
        val bound = ToolExecutionContext(mapOf(TOOL_CONTEXT_WORKSPACE_MOUNT_ID to "mount"))
        assertFalse("required" in envelope(file, AiToolContextBindings.from(bound)))
        assertEquals("mount", parse(file, "{}", bound).executionTarget?.workspaceMountId?.value)
        assertFailsWith<IllegalArgumentException> { parse(file, """{"_grz":{"workspace_mount_id":"other"}}""", bound) }
        assertFails { parse(file, "{}", ToolExecutionContext(mapOf(TOOL_CONTEXT_CONVERSATION_ID to "conversation"))) }
    }

    @Test fun ownerCatalogHasOnlyOptionalAsyncAndUserIsNeverSelectable() {
        val catalog = server.copy(accessPolicy = AiToolAccessPolicy.SERVER_OWNER).withContextRequirements(USER)
        assertEquals(setOf("async"), envelope(catalog).getValue("properties").jsonObject.keys)
        assertFailsWith<IllegalArgumentException> { parse(catalog, """{"_grz":{"user_id":"owner"}}""") }
        assertFailsWith<IllegalArgumentException> { catalog.requireInvocationContext(null) }
        catalog.requireInvocationContext(ToolExecutionContext(mapOf(TOOL_CONTEXT_USER_ID to "authenticated")))
    }

    @Test fun noDuplicateProjectOrWorkerSelectorRequired() {
        val scoped = server.withContextRequirements(PROJECT, CONVERSATION, AGENT, THREAD)
        assertEquals(setOf("conversation_id", "agent_id"), envelope(scoped).getValue("required").jsonArray.map { it.jsonPrimitive.content }.toSet())
        assertEquals(listOf(JsonPrimitive("workspace_mount_id")), envelope(file.withContextRequirements(PROJECT)).getValue("required").jsonArray.toList())
        assertEquals(setOf("async", "project_id", "conversation_id", "agent_id"), envelope(scoped).getValue("properties").jsonObject.keys)
    }

    @Test fun conditionalContextDoesNotBecomeAnUnconditionalRequirement() {
        val visual = server.withContextRequirements(USER, optional = setOf(CONVERSATION, AGENT))
        visual.requireInvocationContext(ToolExecutionContext(mapOf(TOOL_CONTEXT_USER_ID to "user")))
        assertFalse("required" in envelope(visual))
        assertFalse("_grz" in schema(visual).getValue("required").jsonArray.map { it.jsonPrimitive.content })
    }

    @Test fun parserPreservesBusinessTargetAndLiteralText() {
        val original = """{"conversation_id":"business-target","text":"  אבג\r\n🙂  ","_grz":{"conversation_id":"calling-context"}}"""
        val result = parse(rename, original)
        assertEquals("calling-context", result.selectors[CONVERSATION])
        assertEquals("business-target", result.arguments.getValue("conversation_id").jsonPrimitive.content)
        assertEquals("  אבג\r\n🙂  ", result.arguments.getValue("text").jsonPrimitive.content)
        assertFalse("_grz" in result.arguments)
        assertFailsWith<IllegalArgumentException> { result.requireResolvedSelectors(ToolExecutionContext()) }
    }

    @Test fun cannotOverrideBoundConversationProjectOrAgent() {
        val metadata = server.withContextRequirements(CONVERSATION, PROJECT, AGENT)
        val bound = ToolExecutionContext(mapOf(TOOL_CONTEXT_CONVERSATION_ID to "c", TOOL_CONTEXT_PROJECT_ID to "p", TOOL_CONTEXT_AGENT_DEFINITION_ID to "a"))
        for (field in listOf(CONVERSATION, PROJECT, AGENT)) {
            assertFailsWith<IllegalArgumentException> { parse(metadata, """{"_grz":{"${field.selector}":"other"}}""", bound) }
        }
        parse(metadata, """{"_grz":{"conversation_id":"c","project_id":"p","agent_id":"a"}}""", bound).requireResolvedSelectors(bound)
    }

    @Test fun rejectsOldNestedUnknownTrustedAndWrongTypedFields() {
        for (input in listOf(
            """{"execution_target":{"workspace_mount_id":"m"}}""",
            """{"_grz":{"execution_target":{"workspace_mount_id":"m"}}}""",
            """{"_grz":{"workspace_mount_id":"m","worker_id":"w"}}""",
            """{"_grz":{"workspace_mount_id":"m","workspace_root_path":"/etc"}}""",
            """{"_grz":{"workspace_mount_id":"m","memory_namespace":"other"}}""",
            """{"_grz":{"workspace_mount_id":"m","toolCallId":"trusted"}}""",
            """{"_grz":{"workspace_mount_id":"m","thread_id":"other"}}""",
            """{"_grz":{"workspace_mount_id":42}}""",
            """{"_grz":{"workspace_mount_id":null}}""",
            """{"_grz":{"workspace_mount_id":" "}}""",
            """{"_grz":null}""", """{"_grz":[]}""", "[]",
        )) assertFails(input) { parse(file, input) }
    }

    @Test fun ownerRoutedToolsCannotBeRetargeted() {
        for (scope in listOf(AiToolExecutionScope.COMMAND_TASK_OWNER, AiToolExecutionScope.COMMAND_MONITOR_OWNER)) {
            val metadata = AiToolMetadata(executionScope = scope).withContextRequirements(CONVERSATION)
            assertNull(parse(metadata, """{"task_id":"task","_grz":{"conversation_id":"c"}}""").executionTarget)
            for (key in listOf("worker_id", "workspace_mount_id", "delivery_ttl_seconds"))
                assertFailsWith<IllegalArgumentException> { parse(metadata, """{"_grz":{"$key":"other"}}""") }
        }
    }

    @Test fun timingDefaultsLimitsAndWorkerBindingAreShared() {
        val bound = ToolExecutionContext(mapOf(TOOL_CONTEXT_WORKER_ID to "w"))
        val target = parse(worker, """{"_grz":{"delivery_ttl_seconds":300}}""", bound).executionTarget!!
        assertEquals("w", target.workerId?.value)
        assertEquals(300_000L, target.requestPolicy?.deliveryTtlMillis)
        assertNull(parse(worker, "{}", bound).executionTarget!!.requestPolicy)
        assertEquals(30_000L, com.gromozeka.domain.service.WorkerRequestPolicy().deliveryTtlMillis)
        assertEquals(30_000L, parse(worker, """{"_grz":{"execution_timeout_seconds":10}}""", bound).executionTarget!!.requestPolicy?.deliveryTtlMillis)
        assertEquals(604_800_000L, parse(worker, """{"_grz":{"wait_timeout_seconds":604800}}""", bound).executionTarget!!.requestPolicy?.waitTimeoutMillis)
        assertEquals(300, schema(worker).getValue("properties").jsonObject.getValue("_grz").jsonObject
            .getValue("properties").jsonObject.getValue("delivery_ttl_seconds").jsonObject.getValue("maximum").jsonPrimitive.int)
        assertEquals(1_800_000L, target.requestPolicy?.executionTimeoutMillis)
        assertEquals(2_100_000L, target.requestPolicy?.waitTimeoutMillis)
        for ((field, value) in listOf("delivery_ttl_seconds" to "301", "execution_timeout_seconds" to "86401", "wait_timeout_seconds" to "null", "wait_timeout_seconds" to "1.5", "wait_timeout_seconds" to "\"3\""))
            assertFailsWith<IllegalArgumentException> { parse(worker, """{"_grz":{"$field":$value}}""", bound) }
    }

    @Test fun namespaceAndCallIdentityMustComeFromTrustedContext() {
        val metadata = server.withContextRequirements(MEMORY_NAMESPACE, TOOL_CALL_ID)
        assertFailsWith<IllegalArgumentException> { metadata.requireInvocationContext(ToolExecutionContext()) }
        metadata.requireInvocationContext(ToolExecutionContext(mapOf(TOOL_CONTEXT_MEMORY_NAMESPACE to "authorized", "toolCallId" to "trusted")))
        assertEquals(setOf("async"), envelope(metadata).getValue("properties").jsonObject.keys)
    }

    @Test fun contextRequirementsRoundtripAndAffectCanonicalFingerprint() {
        val base = descriptor(server)
        val required = base.copy(metadata = server.withContextRequirements(USER, CONVERSATION))
        val optional = base.copy(metadata = server.withContextRequirements(USER, optional = setOf(CONVERSATION)))
        assertEquals(required, Json.decodeFromString<AiToolDescriptor>(Json.encodeToString(required)))
        assertNotEquals(base.contractFingerprint(), required.contractFingerprint())
        assertNotEquals(required.contractFingerprint(), optional.contractFingerprint())
        assertEquals(required.contractFingerprint(), base.copy(metadata = server.withContextRequirements(CONVERSATION, USER)).contractFingerprint())
    }

    @Test fun workerProjectGrantSelectorIsOptionalOutsideRuntimeAndCannotOverrideBinding() {
        val value = envelope(worker)
        assertTrue("project_id" in value.getValue("properties").jsonObject)
        assertEquals(listOf(JsonPrimitive("worker_id")), value.getValue("required").jsonArray.toList())
        assertFalse("project_id" in envelope(worker, AiToolContextBindings.ConversationRuntime).getValue("properties").jsonObject)
        val parsed = parse(worker, """{"_grz":{"worker_id":"w","project_id":"p"}}""")
        assertEquals("p", parsed.selectors[PROJECT])
        assertFailsWith<IllegalArgumentException> { parsed.requireResolvedSelectors(ToolExecutionContext()) }
        assertFailsWith<IllegalArgumentException> { parse(worker, """{"_grz":{"worker_id":"w","project_id":"foreign"}}""",
            ToolExecutionContext(mapOf(TOOL_CONTEXT_PROJECT_ID to "p"))) }
    }

    @Test fun asyncIsAnOptionalBooleanAndDoesNotChangeBusinessArguments() {
        assertFalse(parse(server, "{}").async)
        assertFalse(parse(server, """{"_grz":{"async":false}}""").async)
        val parsed = parse(server, """{"text":"literal","_grz":{"async":true}}""")
        assertTrue(parsed.async)
        assertEquals(Json.parseToJsonElement("""{"text":"literal"}"""), parsed.arguments)
        assertTrue(parsed.selectors.isEmpty())
        assertNull(parsed.executionTarget)
        val field = envelope(server).getValue("properties").jsonObject.getValue("async").jsonObject
        assertEquals(JsonPrimitive("boolean"), field["type"])
        assertEquals(JsonPrimitive(false), field["default"])
        for (bad in listOf("null", "1", "0", "[]", "{}", "\"true\"", "\"false\"")) {
            assertFailsWith<IllegalArgumentException> { parse(server, "{\"_grz\":{\"async\":$bad}}") }
        }
        assertFailsWith<IllegalArgumentException> { parse(server, """{"_grz":{"async":true,"user_id":"forged"}}""") }
    }

    @Test fun externalSurfacesNeitherAdvertiseNorAcceptDurableAsync() {
        for ((surface, bindings) in listOf(
            AiToolInvocationSurface.EXTERNAL_MCP to AiToolContextBindings.ExternalMcp,
            AiToolInvocationSurface.COMMAND_SCRIPT to AiToolContextBindings.CommandScript,
        )) {
            val plainProperties = schema(server, bindings, surface).getValue("properties").jsonObject
            assertFalse("_grz" in plainProperties)
            assertFalse(parse(server, "{}", surface = surface).async)
            for (value in listOf("false", "true")) {
                assertFailsWith<IllegalArgumentException> {
                    parse(server, "{\"_grz\":{\"async\":$value}}", surface = surface)
                }
            }
        }
        val externalRename = envelope(rename, AiToolContextBindings.ExternalMcp, AiToolInvocationSurface.EXTERNAL_MCP)
        assertEquals(setOf("conversation_id"), externalRename.getValue("properties").jsonObject.keys)
    }

    @Test fun invocationSurfaceReportsContextThatAnEntryPointCannotProvide() {
        val send = server.withContextRequirements(USER, CONVERSATION, THREAD, AGENT, TOOL_CALL_ID, TARGET_MESSAGE)
        assertEquals(setOf(TARGET_MESSAGE), send.unresolvedRequiredContext(AiToolContextBindings.ExternalMcp))
        assertEquals(emptySet(), send.unresolvedRequiredContext(AiToolContextBindings.ConversationRuntime))

        val memory = server.withContextRequirements(MEMORY_NAMESPACE, optional = setOf(TARGET_MESSAGE))
        assertEquals(setOf(MEMORY_NAMESPACE), memory.unresolvedRequiredContext(AiToolContextBindings.ExternalMcp))

        val idempotent = server.withContextRequirements(USER, CONVERSATION, TOOL_CALL_ID)
        assertEquals(emptySet(), idempotent.unresolvedRequiredContext(AiToolContextBindings.ExternalMcp))
    }

    @Test fun invocationSurfaceIsTrustedTypedExecutionContext() {
        val context = ToolExecutionContext().withInvocationSurface(AiToolInvocationSurface.EXTERNAL_MCP)
        assertEquals(AiToolInvocationSurface.EXTERNAL_MCP, context.invocationSurfaceOrNull())
        assertFailsWith<IllegalArgumentException> {
            context.withInvocationSurface(AiToolInvocationSurface.CONVERSATION_RUNTIME)
        }
        assertNull(ToolExecutionContext().invocationSurfaceOrNull())
        assertTrue(AiToolInvocationSurface.CONVERSATION_RUNTIME.supportsDurableAsync)
        assertTrue(AiToolInvocationSurface.CONVERSATION_RUNTIME.recordsToolCallInConversation)
        assertFalse(AiToolInvocationSurface.EXTERNAL_MCP.supportsDurableAsync)
        assertFalse(AiToolInvocationSurface.COMMAND_SCRIPT.recordsToolCallInConversation)
        assertFalse(AiToolInvocationSurface.SYSTEM.supportsDurableAsync)
        assertEquals("\"external_mcp\"", Json.encodeToString(AiToolInvocationSurface.EXTERNAL_MCP))
        assertEquals(AiToolInvocationSurface.EXTERNAL_MCP,
            Json.decodeFromString<AiToolInvocationSurface>("\"external_mcp\""))
    }

    @Test fun businessSchemasCannotClaimReservedEnvelope() {
        for (name in listOf("_grz", "execution_target")) {
            val value = descriptor(server).copy(definition = descriptor(server).definition.copy(inputSchema = """{"type":"object","properties":{"$name":{"type":"object"}}}"""))
            assertFailsWith<IllegalArgumentException> {
                value.withInvocationContext(AiToolInvocationSurface.CONVERSATION_RUNTIME, noBindings)
            }
        }
    }
}
