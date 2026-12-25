package com.gromozeka.application.service

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.repository.ProjectProvisioningRepository
import com.gromozeka.domain.repository.ProjectRepository
import com.gromozeka.domain.repository.ConversationRepository
import com.gromozeka.domain.service.ProjectDomainService
import com.gromozeka.domain.service.DeclarativeStateChangePublisher
import com.gromozeka.domain.service.DeclarativeStateKey
import com.gromozeka.domain.service.NoOpDeclarativeStateChangePublisher
import com.gromozeka.domain.service.UserConversationTabLayoutService
import klog.KLoggers
import com.gromozeka.shared.uuid.uuid7
import kotlin.time.Instant
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
/**
 * Application service for project management.
 *
 * Handles project lifecycle including automatic creation on first use
 * and last-used timestamp tracking.
 *
 * Projects organize conversations and workspaces without owning a filesystem
 * path or worker placement.
 */
@Service
class ProjectApplicationService(
    private val projectRepository: ProjectRepository,
    private val conversationRepository: ConversationRepository,
    private val conversationTabLayoutService: UserConversationTabLayoutService,
    private val skillTemplates: ProjectAgentSkillTemplates,
    private val provisioning: ProjectProvisioningRepository,
    private val stateChanges: DeclarativeStateChangePublisher = NoOpDeclarativeStateChangePublisher,
) : ProjectDomainService {
    private val log = KLoggers.logger(this)

    @Transactional
    override suspend fun create(
        name: String,
        description: String?,
        id: Project.Id?,
    ): Project {
        val normalizedName = name.trim()
        require(normalizedName.isNotEmpty()) { "Project name must not be blank" }
        val projectId = id ?: Project.Id(uuid7())
        require(projectRepository.findById(projectId) == null) {
            "Project already exists: ${projectId.value}"
        }
        val now = Instant.fromEpochMilliseconds(System.currentTimeMillis())
        val project = Project(
            id = projectId,
            name = normalizedName,
            description = description?.trim()?.takeIf { it.isNotEmpty() },
            createdAt = now,
            lastUsedAt = now,
        )
        return provisioning.create(project, skillTemplates.instantiate(projectId, now)).also {
            stateChanges.publish(DeclarativeStateKey.projects, DeclarativeStateKey.projectAgentSkills(it.id))
        }
    }

    /**
     * Finds project by unique identifier.
     *
     * @param id project identifier
     * @return project if found, null otherwise
     */
    override suspend fun findById(id: Project.Id): Project? =
        projectRepository.findById(id)

    /**
     * Finds most recently used projects.
     *
     * @param limit maximum number of projects to return (default: 10)
     * @return recent projects ordered by lastUsedAt (newest first)
     */
    override suspend fun findRecent(limit: Int): List<Project> =
        projectRepository.findRecent(limit)

    override suspend fun findAll(): List<Project> = projectRepository.findAll()

    @Transactional
    override suspend fun update(
        id: Project.Id,
        name: String,
        description: String?,
    ): Project {
        val project = projectRepository.findById(id) ?: error("Project not found: ${id.value}")
        val normalizedName = name.trim()
        require(normalizedName.isNotEmpty()) { "Project name must not be blank" }
        val updated = projectRepository.save(
            project.copy(
                name = normalizedName,
                description = description?.trim()?.takeIf(String::isNotEmpty),
            )
        )
        stateChanges.publish(DeclarativeStateKey.projects)
        return updated
    }

    @Transactional
    override suspend fun delete(id: Project.Id) {
        require(projectRepository.findById(id) != null) { "Project not found: ${id.value}" }
        val conversations = conversationRepository.findByProject(id)
        conversations.forEach { conversation ->
            conversationTabLayoutService.removeConversation(conversation.id)
        }
        projectRepository.delete(id)
        stateChanges.publish(
            DeclarativeStateKey.projects,
            DeclarativeStateKey.projectConversations(id),
            DeclarativeStateKey.projectWorkspaces(id),
            DeclarativeStateKey.projectAgentSkills(id),
            DeclarativeStateKey.projectMemberships(id),
            DeclarativeStateKey.agents,
            DeclarativeStateKey.prompts,
            DeclarativeStateKey.workers,
            *conversations
                .flatMap { it.participants.filterIsInstance<Conversation.Participant.User>() }
                .map { DeclarativeStateKey.conversationUnreadState(it.userId) }
                .distinct()
                .toTypedArray(),
        )
    }

    /**
     * Updates project's last-used timestamp to current time.
     *
     * Called when project is accessed (conversation created, context added, etc.).
     *
     * @param id project identifier
     * @return updated project if exists, null otherwise
     */
    @Transactional
    override suspend fun updateLastUsed(id: Project.Id): Project? {
        val project = projectRepository.findById(id) ?: return null
        val updated = project.copy(lastUsedAt = Instant.fromEpochMilliseconds(System.currentTimeMillis()))
        val saved = projectRepository.save(updated)
        stateChanges.publish(DeclarativeStateKey.projects)
        return saved
    }

}
