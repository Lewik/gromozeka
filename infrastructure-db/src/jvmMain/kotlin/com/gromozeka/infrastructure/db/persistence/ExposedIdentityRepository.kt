package com.gromozeka.infrastructure.db.persistence

import com.gromozeka.domain.model.LocalPasswordCredential
import com.gromozeka.domain.model.PersonalAccessToken
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.UserSession
import com.gromozeka.domain.model.VoiceSpeakerBindingResult
import com.gromozeka.domain.repository.IdentityRepository
import com.gromozeka.infrastructure.db.persistence.tables.LocalPasswordCredentials
import com.gromozeka.infrastructure.db.persistence.tables.PersonalAccessTokenScopes
import com.gromozeka.infrastructure.db.persistence.tables.PersonalAccessTokens
import com.gromozeka.infrastructure.db.persistence.tables.UserSessions
import com.gromozeka.infrastructure.db.persistence.tables.Users
import com.gromozeka.infrastructure.db.persistence.tables.UserIdentities
import com.gromozeka.shared.uuid.uuid7
import kotlinx.serialization.json.Json
import org.jetbrains.exposed.v1.jdbc.transactions.TransactionManager
import kotlin.time.Instant
import org.jetbrains.exposed.v1.core.ResultRow
import org.jetbrains.exposed.v1.core.and
import org.jetbrains.exposed.v1.core.eq
import org.jetbrains.exposed.v1.core.isNull
import org.jetbrains.exposed.v1.core.greater
import org.jetbrains.exposed.v1.core.inList
import org.jetbrains.exposed.v1.core.less
import org.jetbrains.exposed.v1.core.or
import org.jetbrains.exposed.v1.jdbc.deleteWhere
import org.jetbrains.exposed.v1.jdbc.insert
import org.jetbrains.exposed.v1.jdbc.selectAll
import org.jetbrains.exposed.v1.jdbc.batchInsert
import org.jetbrains.exposed.v1.jdbc.update
import org.springframework.stereotype.Service

private const val VOICE_IDENTITY_LOCK_NAMESPACE = 0x564F4943

@Service
class ExposedIdentityRepository : IdentityRepository {
    private val identityJson = Json
    override suspend fun countUsers(): Long = dbQuery {
        Users.selectAll().count()
    }

    override suspend fun countActiveOwners(): Long = dbQuery {
        Users.selectAll()
            .where {
                (Users.status eq User.Status.ACTIVE.name) and
                    (Users.role eq User.Role.OWNER.name) and (Users.loginAllowed eq true)
            }
            .count()
    }

    override suspend fun listUsers(): List<User> = dbQuery {
        Users.selectAll()
            .orderBy(Users.displayName)
            .map { it.toUser() }
    }

    override suspend fun findUserById(id: User.Id): User? = dbQuery {
        Users.selectAll()
            .where { Users.id eq id.value }
            .singleOrNull()
            ?.toUser()
    }

    override suspend fun findUserByUsername(normalizedUsername: String): User? =
        findUserByIdentityKey(UserIdentity.LocalLogin(normalizedUsername).key)

    override suspend fun findUserByIdentityKey(key: String): User? = dbQuery {
        findIdentityOwner(key)
    }

    override suspend fun observeTelegramIdentity(identity: UserIdentity.Telegram, now: Instant): User = dbQuery {
        TransactionManager.current().exec("SELECT pg_advisory_xact_lock(${identity.telegramUserId})")
        val existing = findIdentityOwner(identity.key)
        if (existing != null) {
            UserIdentities.update({ UserIdentities.key eq identity.key }) {
                it[identityJson] = this@ExposedIdentityRepository.identityJson.encodeToString<UserIdentity>(identity)
            }
            val identities = existing.identities.map { if (it.key == identity.key) identity else it }
            val displayName = if (identities.all { it is UserIdentity.Telegram } && !existing.loginAllowed) {
                identity.displayName.take(255)
            } else existing.displayName
            Users.update({ Users.id eq existing.id.value }) {
                it[Users.displayName] = displayName
                it[updatedAt] = now
            }
            existing.copy(identities = identities, displayName = displayName, updatedAt = now)
        } else {
            insertUser(
                User(
                    id = User.Id(uuid7()),
                    identities = listOf(identity),
                    displayName = identity.displayName.take(255),
                    status = User.Status.ACTIVE,
                    createdAt = now,
                    updatedAt = now,
                    loginAllowed = false,
                    aiAllowed = false,
                ),
                null,
            )
        }
    }

    override suspend fun observeVoiceSpeakerIdentity(
        identity: UserIdentity.VoiceSpeaker,
        now: Instant,
    ): User = dbQuery {
        lockVoiceSpeakerIdentity(identity)
        findIdentityOwner(identity.key) ?: insertUser(
            User(
                id = User.Id(uuid7()),
                identities = listOf(identity),
                displayName = "Speaker ${identity.speakerId}",
                status = User.Status.ACTIVE,
                createdAt = now,
                updatedAt = now,
                loginAllowed = false,
                aiAllowed = false,
            ),
            null,
        )
    }

    override suspend fun bindVoiceSpeakerIdentity(
        identity: UserIdentity.VoiceSpeaker,
        expectedOwnerId: User.Id,
        targetUserId: User.Id,
        now: Instant,
    ): VoiceSpeakerBindingResult = dbQuery {
        lockVoiceSpeakerIdentity(identity)
        val identityRow = UserIdentities.selectAll()
            .where { UserIdentities.key eq identity.key }
            .forUpdate()
            .singleOrNull()
            ?: return@dbQuery VoiceSpeakerBindingResult.IdentityNotFound
        val storedIdentity = identityJson.decodeFromString<UserIdentity>(identityRow[UserIdentities.identityJson])
        check(storedIdentity == identity) { "Voice speaker identity payload does not match its key" }
        val currentOwnerId = User.Id(identityRow[UserIdentities.userId])

        val lockedUsers = listOf(currentOwnerId, targetUserId)
            .distinct()
            .sortedBy { it.value }
            .associateWith { userId ->
                Users.selectAll().where { Users.id eq userId.value }.forUpdate().singleOrNull()
            }
        val currentOwner = checkNotNull(lockedUsers[currentOwnerId]) {
            "Voice speaker identity owner does not exist: ${currentOwnerId.value}"
        }.toUser()
        val targetUser = lockedUsers[targetUserId]?.toUser()
            ?: return@dbQuery VoiceSpeakerBindingResult.TargetUserNotFound
        if (currentOwnerId == targetUserId) {
            return@dbQuery VoiceSpeakerBindingResult.Bound(
                user = currentOwner,
                previousOwnerId = currentOwnerId,
                changed = false,
            )
        }
        if (currentOwnerId != expectedOwnerId) {
            return@dbQuery VoiceSpeakerBindingResult.Conflict(currentOwner)
        }
        if (targetUser.status != User.Status.ACTIVE) {
            return@dbQuery VoiceSpeakerBindingResult.TargetUserInactive(targetUser)
        }

        val moved = UserIdentities.update(
            where = {
                (UserIdentities.key eq identity.key) and
                    (UserIdentities.userId eq currentOwnerId.value)
            },
        ) {
            it[UserIdentities.userId] = targetUserId.value
        }
        check(moved == 1) { "Voice speaker identity owner changed while holding its lock" }

        val disablePreviousOwner = currentOwner.role == User.Role.MEMBER &&
            !currentOwner.loginAllowed && !currentOwner.aiAllowed &&
            currentOwner.identities.singleOrNull()?.key == identity.key
        val previousOwnerUpdated = Users.update({ Users.id eq currentOwnerId.value }) {
            it[updatedAt] = now
            if (disablePreviousOwner) it[status] = User.Status.DISABLED.name
        }
        check(previousOwnerUpdated == 1) { "Voice speaker identity owner disappeared during binding" }
        val targetUpdated = Users.update({ Users.id eq targetUserId.value }) {
            it[updatedAt] = now
        }
        check(targetUpdated == 1) { "Voice speaker identity target disappeared during binding" }

        VoiceSpeakerBindingResult.Bound(
            user = checkNotNull(findIdentityOwner(identity.key)),
            previousOwnerId = currentOwnerId,
            changed = true,
        )
    }

    private fun lockVoiceSpeakerIdentity(identity: UserIdentity.VoiceSpeaker) {
        TransactionManager.current().exec(
            "SELECT pg_advisory_xact_lock($VOICE_IDENTITY_LOCK_NAMESPACE, ${identity.key.hashCode()})",
        )
    }

    private fun findIdentityOwner(key: String): User? {
        val userId = UserIdentities.selectAll().where { UserIdentities.key eq key }
            .singleOrNull()?.get(UserIdentities.userId) ?: return null
        return Users.selectAll().where { Users.id eq userId }.single().toUser()
    }

    override suspend fun createUser(
        user: User,
        credential: LocalPasswordCredential?,
    ): User = dbQuery { insertUser(user, credential) }

    private fun insertUser(user: User, credential: LocalPasswordCredential?): User {
        if (user.canLogin) lockRuntimeLogins()
        require(credential == null || credential.userId == user.id) { "Password credential must belong to the created user" }
        require((user.username != null) == (credential != null)) { "Local login identity requires a password credential" }
        Users.insert {
            it[id] = user.id.value
            it[loginAllowed] = user.loginAllowed
            it[aiAllowed] = user.aiAllowed
            it[displayName] = user.displayName
            it[status] = user.status.name
            it[role] = user.role.name
            it[createdAt] = user.createdAt
            it[updatedAt] = user.updatedAt
        }
        UserIdentities.batchInsert(user.identities) { identity ->
            this[UserIdentities.key] = identity.key
            this[UserIdentities.userId] = user.id.value
            this[UserIdentities.identityJson] = identityJson.encodeToString<UserIdentity>(identity)
        }
        if (credential != null) LocalPasswordCredentials.insert {
            it[userId] = credential.userId.value
            it[passwordHash] = credential.passwordHash
            it[passwordChangedAt] = credential.passwordChangedAt
        }
        return user
    }

    override suspend fun updateUser(user: User): User = dbQuery {
        lockRuntimeLogins()
        val updated = Users.update(
            where = { Users.id eq user.id.value },
        ) {
            it[displayName] = user.displayName
            it[status] = user.status.name
            it[role] = user.role.name
            it[loginAllowed] = user.loginAllowed
            it[aiAllowed] = user.aiAllowed
            it[updatedAt] = user.updatedAt
        }
        check(updated == 1) { "User does not exist: ${user.id.value}" }
        user
    }

    private fun lockRuntimeLogins() {
        TransactionManager.current().exec("SELECT pg_advisory_xact_lock($RUNTIME_LOGIN_GATE_KEY)") { rows -> rows.next() }
    }

    override suspend fun findPasswordCredential(userId: User.Id): LocalPasswordCredential? = dbQuery {
        LocalPasswordCredentials.selectAll()
            .where { LocalPasswordCredentials.userId eq userId.value }
            .singleOrNull()
            ?.toLocalPasswordCredential()
    }

    override suspend fun updatePasswordCredential(credential: LocalPasswordCredential): Unit = dbQuery {
        val updated = LocalPasswordCredentials.update(
            where = { LocalPasswordCredentials.userId eq credential.userId.value },
        ) {
            it[passwordHash] = credential.passwordHash
            it[passwordChangedAt] = credential.passwordChangedAt
        }
        check(updated == 1) { "Password credential does not exist for user ${credential.userId.value}" }
    }

    override suspend fun createSession(session: UserSession): Unit = dbQuery {
        UserSessions.insert {
            it[id] = session.id.value
            it[userId] = session.userId.value
            it[tokenHash] = session.tokenHash
            it[createdAt] = session.createdAt
            it[lastSeenAt] = session.lastSeenAt
            it[expiresAt] = session.expiresAt
            it[revokedAt] = session.revokedAt
            it[clientLabel] = session.clientLabel
        }
    }

    override suspend fun findSessionByTokenHash(tokenHash: String): UserSession? = dbQuery {
        UserSessions.selectAll()
            .where { UserSessions.tokenHash eq tokenHash }
            .singleOrNull()
            ?.toUserSession()
    }

    override suspend fun touchSession(id: UserSession.Id, lastSeenAt: Instant): Unit = dbQuery {
        UserSessions.update(
            where = {
                (UserSessions.id eq id.value) and
                    UserSessions.revokedAt.isNull()
            },
        ) {
            it[UserSessions.lastSeenAt] = lastSeenAt
        }
    }

    override suspend fun revokeSession(id: UserSession.Id, revokedAt: Instant): Unit = dbQuery {
        UserSessions.update(
            where = {
                (UserSessions.id eq id.value) and
                    UserSessions.revokedAt.isNull()
            },
        ) {
            it[UserSessions.revokedAt] = revokedAt
        }
    }

    override suspend fun revokeAllSessions(userId: User.Id, revokedAt: Instant): Unit = dbQuery {
        UserSessions.update(
            where = {
                (UserSessions.userId eq userId.value) and
                    UserSessions.revokedAt.isNull()
            },
        ) {
            it[UserSessions.revokedAt] = revokedAt
        }
    }

    override suspend fun deleteExpiredSessions(expiredBefore: Instant): Int = dbQuery {
        UserSessions.deleteWhere {
            UserSessions.expiresAt less expiredBefore
        }
    }

    override suspend fun createPersonalAccessToken(token: PersonalAccessToken): Unit = dbQuery {
        PersonalAccessTokens.insert {
            it[id] = token.id.value
            it[userId] = token.userId.value
            it[name] = token.name
            it[tokenHash] = token.tokenHash
            it[tokenPrefix] = token.tokenPrefix
            it[createdAt] = token.createdAt
            it[expiresAt] = token.expiresAt
            it[lastUsedAt] = token.lastUsedAt
            it[revokedAt] = token.revokedAt
        }
        PersonalAccessTokenScopes.batchInsert(token.scopes) { scope ->
            this[PersonalAccessTokenScopes.tokenId] = token.id.value
            this[PersonalAccessTokenScopes.scope] = scope.name
        }
    }

    override suspend fun listPersonalAccessTokens(userId: User.Id): List<PersonalAccessToken> = dbQuery {
        val rows = PersonalAccessTokens.selectAll()
            .where { PersonalAccessTokens.userId eq userId.value }
            .orderBy(PersonalAccessTokens.createdAt)
            .toList()
        val scopesByToken = loadPersonalAccessTokenScopes(rows.map { it[PersonalAccessTokens.id] })
        rows.map { it.toPersonalAccessToken(scopesByToken.getValue(it[PersonalAccessTokens.id])) }
    }

    override suspend fun countActivePersonalAccessTokens(userId: User.Id, now: Instant): Long = dbQuery {
        PersonalAccessTokens.selectAll()
            .where {
                (PersonalAccessTokens.userId eq userId.value) and
                    PersonalAccessTokens.revokedAt.isNull() and
                    (
                        PersonalAccessTokens.expiresAt.isNull() or
                            (PersonalAccessTokens.expiresAt greater now)
                        )
            }
            .count()
    }

    override suspend fun findPersonalAccessTokenByHash(tokenHash: String): PersonalAccessToken? = dbQuery {
        val row = PersonalAccessTokens.selectAll()
            .where { PersonalAccessTokens.tokenHash eq tokenHash }
            .singleOrNull()
            ?: return@dbQuery null
        val tokenId = row[PersonalAccessTokens.id]
        val scopes = loadPersonalAccessTokenScopes(listOf(tokenId)).getValue(tokenId)
        row.toPersonalAccessToken(scopes)
    }

    override suspend fun touchPersonalAccessToken(
        id: PersonalAccessToken.Id,
        lastUsedAt: Instant,
    ): Unit = dbQuery {
        PersonalAccessTokens.update(
            where = {
                (PersonalAccessTokens.id eq id.value) and
                    PersonalAccessTokens.revokedAt.isNull()
            },
        ) {
            it[PersonalAccessTokens.lastUsedAt] = lastUsedAt
        }
    }

    override suspend fun revokePersonalAccessToken(
        userId: User.Id,
        id: PersonalAccessToken.Id,
        revokedAt: Instant,
    ): Boolean = dbQuery {
        PersonalAccessTokens.update(
            where = {
                (PersonalAccessTokens.id eq id.value) and
                    (PersonalAccessTokens.userId eq userId.value) and
                    PersonalAccessTokens.revokedAt.isNull()
            },
        ) {
            it[PersonalAccessTokens.revokedAt] = revokedAt
        } == 1
    }

    override suspend fun revokeAllPersonalAccessTokens(
        userId: User.Id,
        revokedAt: Instant,
    ): Unit = dbQuery {
        PersonalAccessTokens.update(
            where = {
                (PersonalAccessTokens.userId eq userId.value) and
                    PersonalAccessTokens.revokedAt.isNull()
            },
        ) {
            it[PersonalAccessTokens.revokedAt] = revokedAt
        }
    }

    private fun ResultRow.toUser(): User =
        User(
            id = User.Id(this[Users.id]),
            identities = UserIdentities.selectAll().where { UserIdentities.userId eq this@toUser[Users.id] }
                .map { identityJson.decodeFromString<UserIdentity>(it[UserIdentities.identityJson]) },
            displayName = this[Users.displayName],
            status = User.Status.valueOf(this[Users.status]),
            role = User.Role.valueOf(this[Users.role]),
            loginAllowed = this[Users.loginAllowed],
            aiAllowed = this[Users.aiAllowed],
            createdAt = this[Users.createdAt],
            updatedAt = this[Users.updatedAt],
        )

    private fun ResultRow.toLocalPasswordCredential(): LocalPasswordCredential =
        LocalPasswordCredential(
            userId = User.Id(this[LocalPasswordCredentials.userId]),
            passwordHash = this[LocalPasswordCredentials.passwordHash],
            passwordChangedAt = this[LocalPasswordCredentials.passwordChangedAt],
        )

    private fun ResultRow.toUserSession(): UserSession =
        UserSession(
            id = UserSession.Id(this[UserSessions.id]),
            userId = User.Id(this[UserSessions.userId]),
            tokenHash = this[UserSessions.tokenHash],
            createdAt = this[UserSessions.createdAt],
            lastSeenAt = this[UserSessions.lastSeenAt],
            expiresAt = this[UserSessions.expiresAt],
            revokedAt = this[UserSessions.revokedAt],
            clientLabel = this[UserSessions.clientLabel],
        )

    private fun loadPersonalAccessTokenScopes(
        tokenIds: List<String>,
    ): Map<String, Set<PersonalAccessToken.Scope>> {
        if (tokenIds.isEmpty()) return emptyMap()
        val scopes = PersonalAccessTokenScopes.selectAll()
            .where { PersonalAccessTokenScopes.tokenId inList tokenIds }
            .groupBy(
                keySelector = { it[PersonalAccessTokenScopes.tokenId] },
                valueTransform = {
                    PersonalAccessToken.Scope.valueOf(it[PersonalAccessTokenScopes.scope])
                },
            )
            .mapValues { (_, values) -> values.toSet() }
        return tokenIds.associateWith { scopes[it].orEmpty() }
    }

    private fun ResultRow.toPersonalAccessToken(
        scopes: Set<PersonalAccessToken.Scope>,
    ): PersonalAccessToken =
        PersonalAccessToken(
            id = PersonalAccessToken.Id(this[PersonalAccessTokens.id]),
            userId = User.Id(this[PersonalAccessTokens.userId]),
            name = this[PersonalAccessTokens.name],
            tokenHash = this[PersonalAccessTokens.tokenHash],
            tokenPrefix = this[PersonalAccessTokens.tokenPrefix],
            scopes = scopes,
            createdAt = this[PersonalAccessTokens.createdAt],
            expiresAt = this[PersonalAccessTokens.expiresAt],
            lastUsedAt = this[PersonalAccessTokens.lastUsedAt],
            revokedAt = this[PersonalAccessTokens.revokedAt],
        )
}
