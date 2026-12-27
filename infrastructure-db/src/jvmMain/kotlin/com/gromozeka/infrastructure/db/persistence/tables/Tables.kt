package com.gromozeka.infrastructure.db.persistence.tables

import org.jetbrains.exposed.v1.core.Column
import org.jetbrains.exposed.v1.core.ReferenceOption
import org.jetbrains.exposed.v1.core.Table
import org.jetbrains.exposed.v1.datetime.timestamp
import kotlin.time.Instant

internal object Projects : Table("projects") {
    val id = varchar("id", 255)
    val name = varchar("name", 255)
    val description = text("description").nullable()
    val createdAt = timestamp("created_at")
    val lastUsedAt = timestamp("last_used_at")

    override val primaryKey = PrimaryKey(id)
}

internal object Users : Table("users") {
    val id = varchar("id", 255)
    val loginAllowed = bool("login_allowed")
    val aiAllowed = bool("ai_allowed")
    val displayName = varchar("display_name", 255)
    val status = varchar("status", 32)
    val role = varchar("role", 32)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object UserIdentities : Table("user_identities") {
    val key = varchar("identity_key", 255)
    val userId = varchar("user_id", 255).references(Users.id, onDelete = ReferenceOption.CASCADE).index()
    val identityJson = text("identity_json")
    override val primaryKey = PrimaryKey(key)
}

internal object ProjectMemberships : Table("project_memberships") {
    val projectId = varchar("project_id", 255)
        .references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val userId = varchar("user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.CASCADE)
    val role = varchar("role", 32)
    val createdAt = timestamp("created_at")
    val createdByUserId = varchar("created_by_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.RESTRICT)

    override val primaryKey = PrimaryKey(projectId, userId)
}

internal object Workers : Table("workers") {
    val id = varchar("id", 64)
    val displayName = varchar("display_name", 255)
    val ownerUserId = varchar("owner_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.RESTRICT)
    val platform = varchar("platform", 64).nullable()
    val subjectUserId = varchar("subject_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.RESTRICT)
        .nullable()
    val runtimeWideAccess = bool("runtime_wide_access")
    val status = varchar("status", 32)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object WorkerUserGrants : Table("worker_user_grants") {
    val workerId = varchar("worker_id", 64)
        .references(Workers.id, onDelete = ReferenceOption.CASCADE)
    val userId = varchar("user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.CASCADE)
    val createdAt = timestamp("created_at")
    val createdByUserId = varchar("created_by_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.RESTRICT)

    override val primaryKey = PrimaryKey(workerId, userId)
}

internal object WorkerProjectGrants : Table("worker_project_grants") {
    val workerId = varchar("worker_id", 64)
        .references(Workers.id, onDelete = ReferenceOption.CASCADE)
    val projectId = varchar("project_id", 255)
        .references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val createdAt = timestamp("created_at")
    val createdByUserId = varchar("created_by_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.RESTRICT)

    override val primaryKey = PrimaryKey(workerId, projectId)
}

internal object WorkerEnrollmentTokens : Table("worker_enrollment_tokens") {
    val tokenHash = varchar("token_hash", 64)
    val ownerUserId = varchar("owner_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.CASCADE)
    val createdAt = timestamp("created_at")
    val expiresAt = timestamp("expires_at")
    val consumedAt = timestamp("consumed_at").nullable()

    override val primaryKey = PrimaryKey(tokenHash)
}

internal object LocalPasswordCredentials : Table("local_password_credentials") {
    val userId = varchar("user_id", 255).references(Users.id, onDelete = ReferenceOption.CASCADE)
    val passwordHash = text("password_hash")
    val passwordChangedAt = timestamp("password_changed_at")

    override val primaryKey = PrimaryKey(userId)
}

internal object UserSessions : Table("user_sessions") {
    val id = varchar("id", 255)
    val userId = varchar("user_id", 255).references(Users.id, onDelete = ReferenceOption.CASCADE)
    val tokenHash = varchar("token_hash", 64).uniqueIndex()
    val createdAt = timestamp("created_at")
    val lastSeenAt = timestamp("last_seen_at")
    val expiresAt = timestamp("expires_at")
    val revokedAt = timestamp("revoked_at").nullable()
    val clientLabel = varchar("client_label", 255).nullable()

    override val primaryKey = PrimaryKey(id)
}

internal object PersonalAccessTokens : Table("personal_access_tokens") {
    val id = varchar("id", 255)
    val userId = varchar("user_id", 255).references(Users.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 128)
    val tokenHash = varchar("token_hash", 64).uniqueIndex()
    val tokenPrefix = varchar("token_prefix", 32)
    val createdAt = timestamp("created_at")
    val expiresAt = timestamp("expires_at").nullable()
    val lastUsedAt = timestamp("last_used_at").nullable()
    val revokedAt = timestamp("revoked_at").nullable()

    override val primaryKey = PrimaryKey(id)
}

internal object PersonalAccessTokenScopes : Table("personal_access_token_scopes") {
    val tokenId = varchar("token_id", 255)
        .references(PersonalAccessTokens.id, onDelete = ReferenceOption.CASCADE)
    val scope = varchar("scope", 64)

    override val primaryKey = PrimaryKey(tokenId, scope)
}

internal object AiUserCredentials : Table("ai_user_credentials") {
    val userId = varchar("user_id", 255).references(Users.id, onDelete = ReferenceOption.CASCADE)
    val connectionId = varchar("connection_id", 255).references(AiConnections.id, onDelete = ReferenceOption.CASCADE)
    val ciphertext = text("ciphertext")
    val nonce = varchar("nonce", 64)
    val encryptionVersion = integer("encryption_version")
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(userId, connectionId)
}

internal object NamedSecrets : Table("named_secrets") {
    val id = varchar("id", 255)
    val userId = varchar("user_id", 255).references(Users.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 64)
    val description = varchar("description", 512)
    val ciphertext = text("ciphertext")
    val nonce = varchar("nonce", 64)
    val encryptionVersion = integer("encryption_version")
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)

    init {
        uniqueIndex(userId, name)
    }
}

internal object SecurityAuditEvents : Table("security_audit_events") {
    val id = varchar("id", 255)
    val occurredAt = timestamp("occurred_at")
    val actorUserId = varchar("actor_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.RESTRICT)
    val action = varchar("action", 64)
    val targetType = varchar("target_type", 64)
    val targetId = varchar("target_id", 255)
    val projectId = varchar("project_id", 255).nullable()
    val attributesJson = text("attributes_json")

    override val primaryKey = PrimaryKey(id)
}

internal object Workspaces : Table("workspaces") {
    val id = varchar("id", 255)
    val projectId = varchar("project_id", 255).references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 255)
    val kind = varchar("kind", 50)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object WorkspaceMounts : Table("workspace_mounts") {
    val id = varchar("id", 255)
    val workspaceId = varchar("workspace_id", 255).references(Workspaces.id, onDelete = ReferenceOption.CASCADE)
    val projectId = varchar("project_id", 255)
    val workerId = varchar("worker_id", 255)
    val rootPath = varchar("root_path", 1000)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object Contexts : Table("contexts") {
    val id = varchar("id", 255)
    val projectId = varchar("project_id", 255).references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 255)
    val content = text("content")
    val filesJson = text("files_json")
    val linksJson = text("links_json")
    val tags = text("tags")
    val extractedAt = timestamp("extracted_at")
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object Agents : Table("agents") {
    val id = varchar("id", 255)
    val projectId = varchar("project_id", 255)
        .references(Projects.id, onDelete = ReferenceOption.CASCADE)
        .nullable()
    val name = varchar("name", 255)
    val promptsJson = text("prompts_json")  // JSON array of Prompt IDs
    val skillsJson = text("skills_json")
    val runtimeSelectionJson = text("runtime_selection_json")
    val runtimeOverridesJson = text("runtime_overrides_json")
    val toolsJson = text("tools_json")
    val toolAccessJson = text("tool_access_json")
    val description = text("description").nullable()
    val type = varchar("type", 50)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object AgentSkills : Table("agent_skills") {
    val id = varchar("id", 255)
    val projectId = varchar("project_id", 255).references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val name = varchar("name", 64)
    val description = text("description")
    val instructions = text("instructions")
    val license = text("license").nullable()
    val compatibility = text("compatibility").nullable()
    val metadataJson = text("metadata_json")
    val allowedTools = text("allowed_tools").nullable()
    val materializationPolicy = varchar("materialization_policy", 32)
    val materializationReason = text("materialization_reason")
    val materializationModelConfigurationId = varchar("materialization_model_configuration_id", 255).nullable()
    val materializationAnalyzedAt = timestamp("materialization_analyzed_at").nullable()
    val contentHash = varchar("content_hash", 64)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object ProjectAgentSkillTemplateSeeds : Table("project_agent_skill_template_seeds") {
    val projectId = varchar("project_id", 255).references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val templateName = varchar("template_name", 64)

    override val primaryKey = PrimaryKey(projectId, templateName)
}

internal object AgentSkillFiles : Table("agent_skill_files") {
    val skillId = varchar("skill_id", 255).references(AgentSkills.id, onDelete = ReferenceOption.CASCADE)
    val path = varchar("path", 1000)
    val content = binary("content")

    override val primaryKey = PrimaryKey(skillId, path)
}

internal object Conversations : Table("conversations") {
    val externalChannel = text("external_channel").nullable()
    val id = varchar("id", 255)
    val projectId = varchar("project_id", 255).references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val displayName = varchar("display_name", 255)
    val currentThreadId = varchar("current_thread_id", 255)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object ConversationUserParticipants : Table("conversation_user_participants") {
    val conversationId = varchar("conversation_id", 255)
        .references(Conversations.id, onDelete = ReferenceOption.CASCADE)
    val userId = varchar("user_id", 255)
        .references(Users.id)

    override val primaryKey = PrimaryKey(conversationId, userId)
}

internal object ConversationAgentParticipants : Table("conversation_agent_participants") {
    val conversationId = varchar("conversation_id", 255)
        .references(Conversations.id, onDelete = ReferenceOption.CASCADE)
    val agentDefinitionId = varchar("agent_definition_id", 255)
        .references(Agents.id)
    val autoRespond = bool("auto_respond").default(false)

    override val primaryKey = PrimaryKey(conversationId, agentDefinitionId)
}

internal object ConversationUnreadStates : Table("conversation_unread_states") {
    val conversationId = varchar("conversation_id", 255)
    val userId = varchar("user_id", 255)
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(conversationId, userId)
}

internal object Artifacts : Table("artifacts") {
    val searchText = text("search_text").nullable()
    val id = varchar("id", 255)
    val projectId = varchar("project_id", 255).references(Projects.id, onDelete = ReferenceOption.CASCADE)
    val conversationId = varchar("conversation_id", 255)
        .references(Conversations.id, onDelete = ReferenceOption.CASCADE)
    val createdByUserId = varchar("created_by_user_id", 255)
        .references(Users.id, onDelete = ReferenceOption.SET_NULL)
        .nullable()
    val fileName = varchar("file_name", 255)
    val mediaType = varchar("media_type", 255)
    val sizeBytes = long("size_bytes").nullable()
    val imagePixelWidth = integer("image_pixel_width").nullable()
    val imagePixelHeight = integer("image_pixel_height").nullable()
    val contentSource = text("content_source")
    val purpose = varchar("purpose", 64)
    val state = varchar("state", 32)
    val createdAt = timestamp("created_at")
    val committedAt = timestamp("committed_at").nullable()

    override val primaryKey = PrimaryKey(id)
}

internal object AiConcurrencyGroups : Table("ai_concurrency_groups") {
    val id = varchar("id", 128)
    val groupKey = varchar("group_key", 512)
    val displayName = varchar("display_name", 255)
    val maxConcurrentCalls = integer("max_concurrent_calls").nullable()

    override val primaryKey = PrimaryKey(id)
}

internal object AiTpmGroups : Table("ai_tpm_groups") {
    val id = varchar("id", 128)
    val groupKey = varchar("group_key", 512)
    val payloadJson = text("payload_json")
    override val primaryKey = PrimaryKey(id)
}

internal object AiConnections : Table("ai_connections") {
    val id = varchar("id", 255)
    val payloadJson = text("payload_json")

    override val primaryKey = PrimaryKey(id)
}

internal object AiModelSpecs : Table("ai_model_specs") {
    val provider = varchar("provider", 50)
    val modelId = varchar("model_id", 255)
    val payloadJson = text("payload_json")

    override val primaryKey = PrimaryKey(provider, modelId)
}

internal object AiModelConfigurations : Table("ai_model_configurations") {
    val id = varchar("id", 255)
    val connectionId = varchar("connection_id", 255).references(AiConnections.id)
    val payloadJson = text("payload_json")

    override val primaryKey = PrimaryKey(id)
}

internal object AiRuntimeAssignments : Table("ai_runtime_assignments") {
    val purpose = varchar("purpose", 100)
    val modelConfigurationId = varchar("model_configuration_id", 255).references(AiModelConfigurations.id)
    val payloadJson = text("payload_json")

    override val primaryKey = PrimaryKey(purpose)
}

internal object RuntimeCatalogConfiguration : Table("runtime_catalog_configuration") {
    val id = varchar("id", 32)
    val defaultAgentId = varchar("default_agent_id", 255).references(Agents.id)
    val webToolsJson = text("web_tools_json")
    val revision = long("revision")
    val liveVoiceDefaultsApplied = bool("live_voice_defaults_applied").default(false)

    override val primaryKey = PrimaryKey(id)
}

internal object McpServers : Table("mcp_servers") {
    val id = varchar("id", 64)
    val workerId = varchar("worker_id", 255)
    val revision = long("revision")
    val refreshAvailable = bool("refresh_available")
    val payloadJson = text("payload_json")
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object AiToolCapabilityCatalogs : Table("ai_tool_capability_catalogs") {
    val sourceId = varchar("source_id", 255)
    val fingerprint = varchar("fingerprint", 64)
    val modelConfigurationId = varchar("model_configuration_id", 255)
    val payloadJson = text("payload_json")
    val generatedAt = timestamp("generated_at")

    override val primaryKey = PrimaryKey(sourceId, fingerprint)
}

internal object AiToolContracts : Table("ai_tool_contracts") {
    val fingerprint = varchar("fingerprint", 64)
    val logicalName = varchar("logical_name", 255)
    val modelName = varchar("model_name", 64)
    val variant = integer("variant")
    val sourceId = varchar("source_id", 255)
    val payloadJson = text("payload_json")
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(fingerprint)
}

internal object ConversationTabLayouts : Table("conversation_tab_layouts") {
    val userId = varchar("user_id", 255).references(Users.id, onDelete = ReferenceOption.CASCADE)
    val conversationIdsJson = text("conversation_ids_json")
    val revision = long("revision")
    val updatedAt = timestamp("updated_at").nullable()

    override val primaryKey = PrimaryKey(userId)
}

internal object Threads : Table("threads") {
    val id = varchar("id", 255)
    val conversationId = varchar("conversation_id", 255).references(Conversations.id, onDelete = ReferenceOption.CASCADE)
    val originalThreadId = varchar("original_thread_id", 255).nullable()
    val lastTurnNumber = integer("last_turn_number").default(0)
    val createdAt = timestamp("created_at")
    val updatedAt = timestamp("updated_at")

    override val primaryKey = PrimaryKey(id)
}

internal object ThreadMessages : Table("thread_messages") {
    val threadId = varchar("thread_id", 255).references(Threads.id, onDelete = ReferenceOption.CASCADE)
    val messageId = varchar("message_id", 255).references(Messages.id)
    val position = integer("position")

    override val primaryKey = PrimaryKey(threadId, messageId)
}

internal object Messages : Table("messages") {
    val id = varchar("id", 255)
    val conversationId = varchar("conversation_id", 255).references(Conversations.id, onDelete = ReferenceOption.CASCADE)
    val originalIdsJson = text("original_ids_json")
    val replyToId = varchar("reply_to_id", 255).nullable()
    val role = varchar("role", 50)
    val createdAt = timestamp("created_at")
    val searchText = text("search_text")
    val messageText = text("message_text")
    val compactionHeader = text("compaction_header").nullable()
    val toolCallIds = array<String>("tool_call_ids")
    val toolResultIds = array<String>("tool_result_ids")
    val providerManagedTool = bool("provider_managed_tool")
    val toolResultsOnly = bool("tool_results_only")
    val fullCompactionAnchor = bool("full_compaction_anchor")
    val responseReviewContinuation = bool("response_review_continuation")
    val messageJson = text("message_json")
    val contextMetadataJson = text("context_metadata_json")

    override val primaryKey = PrimaryKey(id)
}

internal object ToolExecutions : Table("tool_executions") {
    val id = varchar("id", 255)
    val conversationId = varchar("conversation_id", 255).references(Conversations.id, onDelete = ReferenceOption.CASCADE)
    val messageId = varchar("message_id", 255)
    val toolName = varchar("tool_name", 100)
    val input = text("input")
    val output = text("output").nullable()
    val executedAt = timestamp("executed_at")
    val completedAt = timestamp("completed_at").nullable()
    val durationMs = long("duration_ms").nullable()
    val status = varchar("status", 50)
    val error = text("error").nullable()

    override val primaryKey = PrimaryKey(id)
}

internal object TokenUsageStatisticsTable : Table("ai_usage_records") {
    val id = varchar("id", 255)
    val userId = varchar("user_id", 255).nullable()
    val projectId = varchar("project_id", 255).nullable()
    val agentDefinitionId = varchar("agent_definition_id", 255).nullable()
    val conversationId = varchar("conversation_id", 255).nullable()
    val threadId = varchar("thread_id", 255).nullable()
    val lastMessageId = varchar("last_message_id", 255).nullable()
    val timestamp = timestamp("timestamp")
    val runtimePurpose = varchar("runtime_purpose", 128)
    val executionTarget = varchar("execution_target", 255)
    val connectionKind = varchar("connection_kind", 64)
    val connectionId = varchar("connection_id", 255)
    val modelConfigurationId = varchar("model_configuration_id", 255)
    val promptTokens = integer("prompt_tokens")
    val completionTokens = integer("completion_tokens")
    val cacheCreationTokens = integer("cache_creation_tokens").default(0)
    val cacheReadTokens = integer("cache_read_tokens").default(0)
    val thinkingTokens = integer("thinking_tokens").default(0)
    val provider = varchar("provider", 50)
    val modelId = varchar("model_id", 255)
    val contextInputTokens = integer("context_input_tokens").nullable()
    val pricingCatalogVersion = varchar("pricing_catalog_version", 128).nullable()
    val pricingEffectiveAt = timestamp("pricing_effective_at").nullable()
    val inputNanoUsdPerMillion = long("input_nano_usd_per_million").nullable()
    val cacheCreationNanoUsdPerMillion = long("cache_creation_nano_usd_per_million").nullable()
    val cacheReadNanoUsdPerMillion = long("cache_read_nano_usd_per_million").nullable()
    val outputNanoUsdPerMillion = long("output_nano_usd_per_million").nullable()
    val estimatedCostNanoUsd = long("estimated_cost_nano_usd").nullable()

    override val primaryKey = PrimaryKey(id)
}

internal object EmbeddingCache : Table("embedding_cache") {
    val textHash = varchar("text_hash", 64)
    val embeddingVector = text("embedding_vector")
    val model = varchar("model", 100)
    val createdAt = timestamp("created_at")

    override val primaryKey = PrimaryKey(textHash, model)
}
