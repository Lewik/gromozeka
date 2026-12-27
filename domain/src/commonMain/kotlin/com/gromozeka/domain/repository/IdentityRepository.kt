package com.gromozeka.domain.repository

import com.gromozeka.domain.model.LocalPasswordCredential
import com.gromozeka.domain.model.PersonalAccessToken
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.UserSession
import com.gromozeka.domain.model.VoiceSpeakerBindingResult
import kotlin.time.Instant

interface IdentityRepository {
    suspend fun countUsers(): Long
    suspend fun countActiveOwners(): Long
    suspend fun listUsers(): List<User>
    suspend fun findUserById(id: User.Id): User?
    suspend fun findUserByUsername(normalizedUsername: String): User?
    suspend fun createUser(user: User, credential: LocalPasswordCredential? = null): User
    suspend fun findUserByIdentityKey(key: String): User?
    suspend fun observeTelegramIdentity(identity: UserIdentity.Telegram, now: Instant): User
    suspend fun observeVoiceSpeakerIdentity(identity: UserIdentity.VoiceSpeaker, now: Instant): User
    suspend fun bindVoiceSpeakerIdentity(
        identity: UserIdentity.VoiceSpeaker,
        expectedOwnerId: User.Id,
        targetUserId: User.Id,
        now: Instant,
    ): VoiceSpeakerBindingResult
    suspend fun updateUser(user: User): User
    suspend fun findPasswordCredential(userId: User.Id): LocalPasswordCredential?
    suspend fun updatePasswordCredential(credential: LocalPasswordCredential)
    suspend fun createSession(session: UserSession)
    suspend fun findSessionByTokenHash(tokenHash: String): UserSession?
    suspend fun touchSession(id: UserSession.Id, lastSeenAt: Instant)
    suspend fun revokeSession(id: UserSession.Id, revokedAt: Instant)
    suspend fun revokeAllSessions(userId: User.Id, revokedAt: Instant)
    suspend fun deleteExpiredSessions(expiredBefore: Instant): Int
    suspend fun createPersonalAccessToken(token: PersonalAccessToken)
    suspend fun listPersonalAccessTokens(userId: User.Id): List<PersonalAccessToken>
    suspend fun countActivePersonalAccessTokens(userId: User.Id, now: Instant): Long
    suspend fun findPersonalAccessTokenByHash(tokenHash: String): PersonalAccessToken?
    suspend fun touchPersonalAccessToken(id: PersonalAccessToken.Id, lastUsedAt: Instant)
    suspend fun revokePersonalAccessToken(
        userId: User.Id,
        id: PersonalAccessToken.Id,
        revokedAt: Instant,
    ): Boolean
    suspend fun revokeAllPersonalAccessTokens(userId: User.Id, revokedAt: Instant)
}
