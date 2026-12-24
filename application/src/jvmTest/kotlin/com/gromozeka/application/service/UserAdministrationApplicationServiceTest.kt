package com.gromozeka.application.service

import com.gromozeka.domain.model.LocalPasswordCredential
import com.gromozeka.domain.model.PersonalAccessToken
import com.gromozeka.domain.model.Project
import com.gromozeka.domain.model.ProjectMembership
import com.gromozeka.domain.model.SecurityAuditEvent
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.UserSession
import com.gromozeka.domain.model.VoiceSpeakerBindingResult
import com.gromozeka.domain.service.LastActiveRuntimeOwnerException
import com.gromozeka.domain.service.PasswordHasher
import com.gromozeka.domain.service.SoleProjectOwnerException
import com.gromozeka.domain.service.UserAdministrationDeniedException
import kotlinx.coroutines.runBlocking
import kotlin.time.Clock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days

class UserAdministrationApplicationServiceTest {
    private val identityRepository = FakeIdentityRepository()
    private val projectMembershipRepository = FakeProjectMembershipRepository()
    private val securityAuditRecorder = FakeSecurityAuditRecorder()
    private val service = UserAdministrationApplicationService(
        identityRepository = identityRepository,
        projectMembershipRepository = projectMembershipRepository,
        passwordHasher = UserAdministrationPasswordHasher(),
        securityAuditRecorder = securityAuditRecorder,
    )
    private val owner = user("owner", User.Role.OWNER)

    init {
        identityRepository.users += owner
        identityRepository.credentials += credential(owner)
    }

    @Test
    fun `runtime owner creates normalized user`() = runUserAdministrationTest {
        val created = service.create(
            actor = owner,
            username = " Developer ",
            displayName = "Developer",
            password = "sufficiently long password".toCharArray(),
            role = User.Role.MEMBER,
        )

        assertEquals("developer", created.username)
        assertEquals(User.Role.MEMBER, created.role)
        assertNotNull(identityRepository.findPasswordCredential(created.id))
        assertEquals(SecurityAuditEvent.Action.USER_CREATED, securityAuditRecorder.records.single().action)
        assertEquals(created.id.value, securityAuditRecorder.records.single().targetId)
    }

    @Test
    fun `unchanged user update does not append audit noise`() = runUserAdministrationTest {
        val member = service.create(
            actor = owner,
            username = "unchanged-member",
            displayName = "Unchanged Member",
            password = "sufficiently long password".toCharArray(),
            role = User.Role.MEMBER,
        )
        val eventsBeforeUpdate = securityAuditRecorder.records.size

        service.update(
            actor = owner,
            userId = member.id,
            displayName = member.displayName,
            status = member.status,
            role = member.role,
        )

        assertEquals(eventsBeforeUpdate, securityAuditRecorder.records.size)
    }

    @Test
    fun `member cannot administer users`() = runUserAdministrationTest {
        val member = service.create(
            actor = owner,
            username = "member",
            displayName = "Member",
            password = "sufficiently long password".toCharArray(),
            role = User.Role.MEMBER,
        )

        assertFailsWith<UserAdministrationDeniedException> {
            service.list(member)
        }
        assertFailsWith<UserAdministrationDeniedException> {
            service.listVoiceSpeakers(member)
        }
        assertFailsWith<UserAdministrationDeniedException> {
            service.bindVoiceSpeaker(
                actor = member,
                identity = UserIdentity.VoiceSpeaker("voice-session", "1"),
                expectedOwnerId = User.Id("speaker"),
                targetUserId = member.id,
            )
        }
    }

    @Test
    fun `last active runtime owner cannot be demoted`() = runUserAdministrationTest {
        assertFailsWith<LastActiveRuntimeOwnerException> {
            service.update(
                actor = owner,
                userId = owner.id,
                displayName = owner.displayName,
                status = User.Status.ACTIVE,
                role = User.Role.MEMBER,
            )
        }
    }

    @Test
    fun `last owner cannot lose login but can lose AI permission`() = runUserAdministrationTest {
        assertFailsWith<LastActiveRuntimeOwnerException> {
            service.update(owner, owner.id, owner.displayName, owner.status, owner.role, loginAllowed = false)
        }
        val updated = service.update(owner, owner.id, owner.displayName, owner.status, owner.role, aiAllowed = false)
        assertTrue(updated.canLogin)
        assertEquals(false, updated.canUseAi)
    }

    @Test
    fun `observed user can gain AI permission without login or implicit linking`() = runUserAdministrationTest {
        val observed = identityRepository.observeTelegramIdentity(
            com.gromozeka.domain.model.UserIdentity.Telegram(123, "owner", "owner"), Clock.System.now())
        val updated = service.update(owner, observed.id, observed.displayName, observed.status, observed.role, aiAllowed = true)
        assertTrue(updated.canUseAi)
        assertEquals(false, updated.canLogin)
        assertTrue(updated.id != owner.id)
        assertFailsWith<IllegalArgumentException> {
            service.update(owner, observed.id, observed.displayName, observed.status, observed.role, loginAllowed = true)
        }
    }

    @Test
    fun `runtime owner lists and binds voice speakers without duplicate audit events`() = runUserAdministrationTest {
        val identity = UserIdentity.VoiceSpeaker("voice-session", "1")
        val speaker = identityRepository.observeVoiceSpeakerIdentity(identity, Clock.System.now())
        val target = service.create(
            actor = owner,
            username = "voice-target",
            displayName = "Voice Target",
            password = "sufficiently long password".toCharArray(),
            role = User.Role.MEMBER,
        )
        securityAuditRecorder.records.clear()

        val before = service.listVoiceSpeakers(owner).single()
        assertEquals(identity, before.identity)
        assertEquals(speaker.id, before.user.id)
        val bound = assertIs<VoiceSpeakerBindingResult.Bound>(service.bindVoiceSpeaker(
            actor = owner,
            identity = identity,
            expectedOwnerId = speaker.id,
            targetUserId = target.id,
        ))

        assertTrue(bound.changed)
        assertEquals(target.id, bound.user.id)
        assertEquals(target.id, service.listVoiceSpeakers(owner).single().user.id)
        assertEquals(SecurityAuditEvent.Action.VOICE_SPEAKER_BOUND, securityAuditRecorder.records.single().action)
        assertEquals(speaker.id.value, securityAuditRecorder.records.single().attributes["previousOwnerId"])

        val retried = assertIs<VoiceSpeakerBindingResult.Bound>(service.bindVoiceSpeaker(
            actor = owner,
            identity = identity,
            expectedOwnerId = speaker.id,
            targetUserId = target.id,
        ))
        assertFalse(retried.changed)
        assertEquals(1, securityAuditRecorder.records.size)
    }

    @Test
    fun `role change revokes sessions and disabling revokes personal access tokens`() =
        runUserAdministrationTest {
        val secondOwner = service.create(
            actor = owner,
            username = "second-owner",
            displayName = "Second Owner",
            password = "sufficiently long password".toCharArray(),
            role = User.Role.OWNER,
        )
        identityRepository.sessions += session(secondOwner)
        identityRepository.personalAccessTokens += personalAccessToken(secondOwner)

        service.update(
            actor = owner,
            userId = secondOwner.id,
            displayName = secondOwner.displayName,
            status = User.Status.DISABLED,
            role = User.Role.MEMBER,
        )

        assertTrue(identityRepository.sessions.single().isRevoked)
        assertTrue(identityRepository.personalAccessTokens.single().isRevoked)
    }

    @Test
    fun `sole project owner cannot be disabled`() = runUserAdministrationTest {
        val projectOwner = service.create(
            actor = owner,
            username = "project-owner",
            displayName = "Project Owner",
            password = "sufficiently long password".toCharArray(),
            role = User.Role.MEMBER,
        )
        projectMembershipRepository.save(
            ProjectMembership(
                projectId = Project.Id("project"),
                userId = projectOwner.id,
                role = ProjectMembership.Role.OWNER,
                createdAt = Clock.System.now(),
                createdByUserId = owner.id,
            )
        )

        assertFailsWith<SoleProjectOwnerException> {
            service.update(
                actor = owner,
                userId = projectOwner.id,
                displayName = projectOwner.displayName,
                status = User.Status.DISABLED,
                role = projectOwner.role,
            )
        }
    }

    @Test
    fun `password reset revokes sessions and personal access tokens`() = runUserAdministrationTest {
        val member = service.create(
            actor = owner,
            username = "member-reset",
            displayName = "Member Reset",
            password = "sufficiently long password".toCharArray(),
            role = User.Role.MEMBER,
        )
        identityRepository.sessions += session(member)
        identityRepository.personalAccessTokens += personalAccessToken(member)

        service.resetPassword(
            actor = owner,
            userId = member.id,
            password = "another sufficiently long password".toCharArray(),
        )

        assertTrue(identityRepository.sessions.single().isRevoked)
        assertTrue(identityRepository.personalAccessTokens.single().isRevoked)
        assertEquals(
            "hash:another sufficiently long password",
            identityRepository.findPasswordCredential(member.id)?.passwordHash,
        )
    }

    private fun user(
        username: String,
        role: User.Role,
    ): User {
        val now = Clock.System.now()
        return User(
            id = User.Id(username),
            identities = listOf(com.gromozeka.domain.model.UserIdentity.LocalLogin(username)),
            displayName = username,
            status = User.Status.ACTIVE,
            role = role,
            createdAt = now,
            updatedAt = now,
        )
    }

    private fun credential(user: User) =
        LocalPasswordCredential(
            userId = user.id,
            passwordHash = "hash:password",
            passwordChangedAt = Clock.System.now(),
        )

    private fun session(user: User): UserSession {
        val now = Clock.System.now()
        return UserSession(
            id = UserSession.Id("session-${user.id.value}"),
            userId = user.id,
            tokenHash = "session-hash",
            createdAt = now,
            lastSeenAt = now,
            expiresAt = now + 1.days,
            revokedAt = null,
            clientLabel = null,
        )
    }

    private fun personalAccessToken(user: User): PersonalAccessToken {
        val now = Clock.System.now()
        return PersonalAccessToken(
            id = PersonalAccessToken.Id("token-${user.id.value}"),
            userId = user.id,
            name = "token",
            tokenHash = "token-hash",
            tokenPrefix = "grz_",
            scopes = setOf(PersonalAccessToken.Scope.MCP_CONTROL),
            createdAt = now,
            expiresAt = null,
            lastUsedAt = null,
            revokedAt = null,
        )
    }
}

private class UserAdministrationPasswordHasher : PasswordHasher {
    override fun hash(password: CharArray): String = "hash:${password.concatToString()}"
    override fun verify(password: CharArray, passwordHash: String): Boolean = hash(password) == passwordHash
    override fun needsRehash(passwordHash: String): Boolean = false
}

private fun runUserAdministrationTest(block: suspend () -> Unit) =
    runBlocking { block() }
