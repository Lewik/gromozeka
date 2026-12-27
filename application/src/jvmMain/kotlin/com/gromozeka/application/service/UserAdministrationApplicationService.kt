package com.gromozeka.application.service

import com.gromozeka.domain.model.LocalPasswordCredential
import com.gromozeka.domain.model.ProjectMembership
import com.gromozeka.domain.model.SecurityAuditEvent
import com.gromozeka.domain.model.SecurityAuditRecord
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.VoiceSpeakerBinding
import com.gromozeka.domain.model.VoiceSpeakerBindingResult
import com.gromozeka.domain.repository.IdentityRepository
import com.gromozeka.domain.repository.ProjectMembershipRepository
import com.gromozeka.domain.service.LastActiveRuntimeOwnerException
import com.gromozeka.domain.service.PasswordHasher
import com.gromozeka.domain.service.SecurityAuditRecorder
import com.gromozeka.domain.service.SoleProjectOwnerException
import com.gromozeka.domain.service.UserAdministrationDeniedException
import com.gromozeka.domain.service.UserAdministrationService
import com.gromozeka.domain.service.DeclarativeStateChangePublisher
import com.gromozeka.domain.service.DeclarativeStateKey
import com.gromozeka.domain.service.NoOpDeclarativeStateChangePublisher
import com.gromozeka.shared.uuid.uuid7
import kotlin.time.Clock
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Isolation
import org.springframework.transaction.annotation.Transactional

@Service
class UserAdministrationApplicationService(
    private val identityRepository: IdentityRepository,
    private val projectMembershipRepository: ProjectMembershipRepository,
    private val passwordHasher: PasswordHasher,
    private val securityAuditRecorder: SecurityAuditRecorder,
    private val stateChanges: DeclarativeStateChangePublisher = NoOpDeclarativeStateChangePublisher,
) : UserAdministrationService {
    override suspend fun list(actor: User): List<User> {
        requireOwner(actor)
        return identityRepository.listUsers()
    }

    override suspend fun listVoiceSpeakers(actor: User): List<VoiceSpeakerBinding> {
        requireOwner(actor)
        return identityRepository.listUsers()
            .flatMap { user ->
                user.identities.filterIsInstance<UserIdentity.VoiceSpeaker>()
                    .map { identity -> VoiceSpeakerBinding(identity, user) }
            }
            .sortedWith(compareBy(
                { it.identity.voiceSessionId },
                { it.identity.speakerId },
                { it.user.id.value },
            ))
    }

    @Transactional
    override suspend fun bindVoiceSpeaker(
        actor: User,
        identity: UserIdentity.VoiceSpeaker,
        expectedOwnerId: User.Id,
        targetUserId: User.Id,
    ): VoiceSpeakerBindingResult {
        requireOwner(actor)
        val result = identityRepository.bindVoiceSpeakerIdentity(
            identity = identity,
            expectedOwnerId = expectedOwnerId,
            targetUserId = targetUserId,
            now = Clock.System.now(),
        )
        if (result is VoiceSpeakerBindingResult.Bound && result.changed) {
            securityAuditRecorder.record(
                SecurityAuditRecord(
                    actorUserId = actor.id,
                    action = SecurityAuditEvent.Action.VOICE_SPEAKER_BOUND,
                    targetType = SecurityAuditEvent.TargetType.USER,
                    targetId = result.user.id.value,
                    attributes = mapOf(
                        "voiceSessionId" to identity.voiceSessionId,
                        "speakerId" to identity.speakerId,
                        "identityKey" to identity.key,
                        "previousOwnerId" to result.previousOwnerId.value,
                    ),
                )
            )
            stateChanges.publish(DeclarativeStateKey.users, DeclarativeStateKey.userDirectory)
        }
        return result
    }

    @Transactional
    override suspend fun create(
        actor: User,
        username: String,
        displayName: String,
        password: CharArray,
        role: User.Role,
    ): User {
        requireOwner(actor)
        val normalizedUsername = LocalIdentityInputPolicy.normalizeUsername(username)
        require(identityRepository.findUserByUsername(normalizedUsername) == null) {
            "Username already exists: $normalizedUsername"
        }
        LocalIdentityInputPolicy.validatePassword(password)
        val now = Clock.System.now()
        val user = User(
            id = User.Id(uuid7()),
            identities = listOf(com.gromozeka.domain.model.UserIdentity.LocalLogin(normalizedUsername)),
            displayName = LocalIdentityInputPolicy.normalizeDisplayName(displayName, normalizedUsername),
            status = User.Status.ACTIVE,
            role = role,
            createdAt = now,
            updatedAt = now,
        )
        val created = identityRepository.createUser(
            user,
            LocalPasswordCredential(
                userId = user.id,
                passwordHash = passwordHasher.hash(password),
                passwordChangedAt = now,
            ),
        )
        securityAuditRecorder.record(
            SecurityAuditRecord(
                actorUserId = actor.id,
                action = SecurityAuditEvent.Action.USER_CREATED,
                targetType = SecurityAuditEvent.TargetType.USER,
                targetId = created.id.value,
                attributes = mapOf(
                    "displayName" to created.displayName,
                    "username" to normalizedUsername,
                    "role" to created.role.name,
                ),
            )
        )
        stateChanges.publish(DeclarativeStateKey.users, DeclarativeStateKey.userDirectory)
        return created
    }

    @Transactional(isolation = Isolation.SERIALIZABLE)
    override suspend fun update(
        actor: User,
        userId: User.Id,
        displayName: String,
        status: User.Status,
        role: User.Role,
        loginAllowed: Boolean?,
        aiAllowed: Boolean?,
    ): User {
        requireOwner(actor)
        val existing = identityRepository.findUserById(userId)
            ?: throw IllegalArgumentException("User not found: ${userId.value}")
        val normalizedDisplayName = LocalIdentityInputPolicy.normalizeDisplayName(
            displayName,
            existing.displayName,
        )
        val allowLogin = loginAllowed ?: existing.loginAllowed
        val allowAi = aiAllowed ?: existing.aiAllowed
        require(!allowLogin || existing.identities.any { it is com.gromozeka.domain.model.UserIdentity.LocalLogin }) {
            "Configure a login identity before enabling login"
        }
        if (
            existing.displayName == normalizedDisplayName &&
            existing.status == status &&
            existing.role == role && existing.loginAllowed == allowLogin && existing.aiAllowed == allowAi
        ) {
            return existing
        }
        val removesActiveOwner = existing.canLogin &&
            existing.role == User.Role.OWNER &&
            (status != User.Status.ACTIVE || role != User.Role.OWNER || !allowLogin)
        if (removesActiveOwner && identityRepository.countActiveOwners() <= 1) {
            throw LastActiveRuntimeOwnerException()
        }
        if (existing.canLogin && (status == User.Status.DISABLED || !allowLogin)) {
            requireUserIsNotSoleProjectOwner(existing)
        }

        val updated = identityRepository.updateUser(
            existing.copy(
                displayName = normalizedDisplayName,
                status = status,
                role = role,
                loginAllowed = allowLogin,
                aiAllowed = allowAi,
                updatedAt = Clock.System.now(),
            )
        )
        if (existing.role != role || existing.status != status || existing.loginAllowed != allowLogin) {
            val now = Clock.System.now()
            identityRepository.revokeAllSessions(userId, now)
            if (status == User.Status.DISABLED || !allowLogin) {
                identityRepository.revokeAllPersonalAccessTokens(userId, now)
            }
        }
        securityAuditRecorder.record(
            SecurityAuditRecord(
                actorUserId = actor.id,
                action = SecurityAuditEvent.Action.USER_UPDATED,
                targetType = SecurityAuditEvent.TargetType.USER,
                targetId = updated.id.value,
                attributes = mapOf(
                    "previousDisplayName" to existing.displayName,
                    "displayName" to updated.displayName,
                    "previousRole" to existing.role.name,
                    "role" to updated.role.name,
                    "previousStatus" to existing.status.name,
                    "status" to updated.status.name,
                    "loginAllowed" to updated.loginAllowed.toString(),
                    "aiAllowed" to updated.aiAllowed.toString(),
                ),
            )
        )
        stateChanges.publish(DeclarativeStateKey.users, DeclarativeStateKey.userDirectory)
        return updated
    }

    @Transactional
    override suspend fun resetPassword(
        actor: User,
        userId: User.Id,
        password: CharArray,
    ) {
        requireOwner(actor)
        LocalIdentityInputPolicy.validatePassword(password)
        val existing = identityRepository.findUserById(userId)
            ?: throw IllegalArgumentException("User not found: ${userId.value}")
        val now = Clock.System.now()
        require(existing.username != null) { "User has no local login identity" }
        identityRepository.updatePasswordCredential(
            LocalPasswordCredential(
                userId = existing.id,
                passwordHash = passwordHasher.hash(password),
                passwordChangedAt = now,
            )
        )
        identityRepository.revokeAllSessions(userId, now)
        identityRepository.revokeAllPersonalAccessTokens(userId, now)
        securityAuditRecorder.record(
            SecurityAuditRecord(
                actorUserId = actor.id,
                action = SecurityAuditEvent.Action.USER_PASSWORD_RESET,
                targetType = SecurityAuditEvent.TargetType.USER,
                targetId = userId.value,
            )
        )
    }

    private suspend fun requireUserIsNotSoleProjectOwner(user: User) {
        val soleOwnedProjectIds = projectMembershipRepository.findByUser(user.id)
            .filter { it.role == ProjectMembership.Role.OWNER }
            .mapNotNull { membership ->
                membership.projectId.takeIf {
                    projectMembershipRepository.countOwners(it) <= 1
                }
            }
            .map { it.value }
        if (soleOwnedProjectIds.isNotEmpty()) {
            throw SoleProjectOwnerException(soleOwnedProjectIds)
        }
    }

    private fun requireOwner(actor: User) {
        if (!actor.canLogin || actor.role != User.Role.OWNER) {
            throw UserAdministrationDeniedException()
        }
    }
}
