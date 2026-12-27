package com.gromozeka.infrastructure.db.persistence

import com.gromozeka.domain.model.Conversation
import com.gromozeka.domain.model.LocalPasswordCredential
import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.VoiceSpeakerBindingResult
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import org.flywaydb.core.Flyway
import org.jetbrains.exposed.v1.jdbc.Database
import org.postgresql.ds.PGSimpleDataSource
import java.util.UUID
import kotlin.test.*
import kotlin.time.Clock

class PostgresUserIdentityTest {
    @Test
    fun `identity migration observation concurrency and current authorship`() = runBlocking {
        if (System.getenv("GROMOZEKA_POSTGRES_RUNTIME_TEST") != "true") return@runBlocking
        val schema = "identity_test_${UUID.randomUUID().toString().replace("-", "")}"
        val source = PGSimpleDataSource().apply {
            setURL(System.getenv("GROMOZEKA_POSTGRES_URL") ?: "jdbc:postgresql://localhost:5434/gromozeka")
            user = System.getenv("GROMOZEKA_POSTGRES_USER") ?: "gromozeka"
            password = System.getenv("GROMOZEKA_POSTGRES_PASSWORD") ?: "gromozeka"
            currentSchema = "$schema,public"
        }
        try {
            fun flyway() = Flyway.configure().dataSource(source).schemas(schema).defaultSchema(schema)
                .locations("classpath:db/migration/postgres")
            flyway().target("55").load().migrate()
            source.connection.use { connection -> connection.createStatement().use {
                it.execute("INSERT INTO users(id,username,display_name,status,role,created_at,updated_at) VALUES ('owner','owner','Owner','ACTIVE','OWNER',now(),now())")
                it.execute("INSERT INTO local_password_credentials(user_id,password_hash,password_changed_at) VALUES ('owner','test-hash',now())")
            } }
            flyway().load().migrate()
            Database.connect(source)
            val repository = ExposedIdentityRepository()
            val owner = assertNotNull(repository.findUserByUsername("owner"))
            assertEquals(listOf(UserIdentity.LocalLogin("owner")), owner.identities)
            assertTrue(owner.canLogin && owner.canUseAi)
            assertEquals("test-hash", repository.findPasswordCredential(owner.id)?.passwordHash)
            val telegram = UserIdentity.Telegram(783121, "A friend", "owner")
            val observed = coroutineScope {
                (1..6).map { async { repository.observeTelegramIdentity(telegram, Clock.System.now()) } }.awaitAll()
            }
            val friend = observed.first()
            assertEquals(1, observed.map { it.id }.distinct().size)
            assertNotEquals(owner.id, friend.id)
            assertNull(friend.username)
            assertFalse(friend.canLogin || friend.canUseAi)
            assertNull(repository.findPasswordCredential(friend.id))
            val renamed = repository.observeTelegramIdentity(telegram.copy(displayName = "New name"), Clock.System.now())
            assertEquals(friend.id, renamed.id)
            assertEquals("New name", renamed.displayName)

            val voiceIdentity = UserIdentity.VoiceSpeaker("voice-session", "1")
            val voiceObserved = coroutineScope {
                (1..6).map { async { repository.observeVoiceSpeakerIdentity(voiceIdentity, Clock.System.now()) } }.awaitAll()
            }
            val speaker = voiceObserved.first()
            assertEquals(1, voiceObserved.map { it.id }.distinct().size)
            assertNotEquals(owner.id, speaker.id)
            assertNotEquals(friend.id, speaker.id)
            assertEquals(listOf(voiceIdentity), speaker.identities)
            assertEquals("Speaker 1", speaker.displayName)
            assertEquals(User.Status.ACTIVE, speaker.status)
            assertEquals(User.Role.MEMBER, speaker.role)
            assertNull(speaker.username)
            assertFalse(speaker.canLogin || speaker.canUseAi)
            assertNull(repository.findPasswordCredential(speaker.id))
            assertEquals(speaker.id, repository.findUserByIdentityKey(voiceIdentity.key)?.id)
            assertEquals(speaker.id, repository.observeVoiceSpeakerIdentity(voiceIdentity, Clock.System.now()).id)
            val sameSpeakerInAnotherSession = repository.observeVoiceSpeakerIdentity(
                UserIdentity.VoiceSpeaker("another-session", "1"),
                Clock.System.now(),
            )
            assertNotEquals(speaker.id, sameSpeakerInAnotherSession.id)

            val racingIdentity = UserIdentity.VoiceSpeaker("racing-session", "1")
            val racingOwner = repository.observeVoiceSpeakerIdentity(racingIdentity, Clock.System.now())
            val racingResults = coroutineScope {
                listOf(owner.id, friend.id).map { targetUserId ->
                    async {
                        repository.bindVoiceSpeakerIdentity(
                            identity = racingIdentity,
                            expectedOwnerId = racingOwner.id,
                            targetUserId = targetUserId,
                            now = Clock.System.now(),
                        )
                    }
                }.awaitAll()
            }
            assertEquals(1, racingResults.filterIsInstance<VoiceSpeakerBindingResult.Bound>().count { it.changed })
            assertEquals(1, racingResults.filterIsInstance<VoiceSpeakerBindingResult.Conflict>().size)
            assertTrue(repository.observeVoiceSpeakerIdentity(racingIdentity, Clock.System.now()).id in setOf(owner.id, friend.id))

            val voiceMessage = Conversation.Message(
                id = Conversation.Message.Id("voice-message"),
                conversationId = Conversation.Id("channel"),
                role = Conversation.Message.Role.USER,
                author = Conversation.Message.Author.User(speaker.id, speaker.displayName, voiceIdentity.key),
                content = emptyList(),
                createdAt = Clock.System.now(),
            )
            val bound = assertIs<VoiceSpeakerBindingResult.Bound>(repository.bindVoiceSpeakerIdentity(
                identity = voiceIdentity,
                expectedOwnerId = speaker.id,
                targetUserId = owner.id,
                now = Clock.System.now(),
            ))
            assertTrue(bound.changed)
            assertEquals(speaker.id, bound.previousOwnerId)
            assertEquals(owner.id, bound.user.id)
            assertTrue(bound.user.identities.any { it.key == voiceIdentity.key })
            val linkedVoiceAuthor = assertIs<Conversation.Message.Author.User>(
                dbQuery { resolveCurrentMessageAuthors(listOf(voiceMessage)) }.single().author,
            )
            assertEquals(owner.id, linkedVoiceAuthor.userId)
            assertEquals("Owner", linkedVoiceAuthor.displayName)
            val disabledSpeaker = assertNotNull(repository.findUserById(speaker.id))
            assertEquals(User.Status.DISABLED, disabledSpeaker.status)
            assertTrue(disabledSpeaker.identities.isEmpty())
            assertEquals(owner.id, repository.observeVoiceSpeakerIdentity(voiceIdentity, Clock.System.now()).id)

            val retried = assertIs<VoiceSpeakerBindingResult.Bound>(repository.bindVoiceSpeakerIdentity(
                identity = voiceIdentity,
                expectedOwnerId = speaker.id,
                targetUserId = owner.id,
                now = Clock.System.now(),
            ))
            assertFalse(retried.changed)
            assertEquals(owner.id, retried.user.id)
            val conflict = assertIs<VoiceSpeakerBindingResult.Conflict>(repository.bindVoiceSpeakerIdentity(
                identity = voiceIdentity,
                expectedOwnerId = sameSpeakerInAnotherSession.id,
                targetUserId = friend.id,
                now = Clock.System.now(),
            ))
            assertEquals(owner.id, conflict.currentOwner.id)
            val inactiveTarget = assertIs<VoiceSpeakerBindingResult.TargetUserInactive>(repository.bindVoiceSpeakerIdentity(
                identity = UserIdentity.VoiceSpeaker("another-session", "1"),
                expectedOwnerId = sameSpeakerInAnotherSession.id,
                targetUserId = speaker.id,
                now = Clock.System.now(),
            ))
            assertEquals(speaker.id, inactiveTarget.targetUser.id)
            assertEquals(sameSpeakerInAnotherSession.id,
                repository.observeVoiceSpeakerIdentity(UserIdentity.VoiceSpeaker("another-session", "1"), Clock.System.now()).id)
            assertIs<VoiceSpeakerBindingResult.IdentityNotFound>(repository.bindVoiceSpeakerIdentity(
                identity = UserIdentity.VoiceSpeaker("missing-session", "1"),
                expectedOwnerId = speaker.id,
                targetUserId = owner.id,
                now = Clock.System.now(),
            ))
            assertIs<VoiceSpeakerBindingResult.TargetUserNotFound>(repository.bindVoiceSpeakerIdentity(
                identity = UserIdentity.VoiceSpeaker("another-session", "1"),
                expectedOwnerId = sameSpeakerInAnotherSession.id,
                targetUserId = User.Id("missing-user"),
                now = Clock.System.now(),
            ))

            val message = Conversation.Message(
                id = Conversation.Message.Id("old-message"),
                conversationId = Conversation.Id("channel"), role = Conversation.Message.Role.USER,
                author = Conversation.Message.Author.User(friend.id, "Old name", telegram.key),
                content = emptyList(), createdAt = Clock.System.now(),
            )
            assertEquals("New name", dbQuery { resolveCurrentMessageAuthors(listOf(message)) }.single().author?.displayName)
            source.connection.use { connection -> connection.prepareStatement("UPDATE user_identities SET user_id = ? WHERE identity_key = ?").use {
                it.setString(1, owner.id.value)
                it.setString(2, telegram.key)
                it.executeUpdate()
            } }
            val linked = dbQuery { resolveCurrentMessageAuthors(listOf(message)) }.single().author as Conversation.Message.Author.User
            assertEquals(owner.id, linked.userId)
            assertEquals("Owner", linked.displayName)
            assertEquals(friend.id, (message.author as Conversation.Message.Author.User).userId)
            assertEquals(owner.id, repository.observeTelegramIdentity(telegram, Clock.System.now()).id)
            assertEquals("Owner", repository.findUserById(owner.id)?.displayName)
            repository.updateUser(owner.copy(loginAllowed = false, aiAllowed = false))
            assertEquals(0, repository.countActiveOwners())
            assertFalse(assertNotNull(repository.findUserById(owner.id)).canLogin)
        } finally {
            source.connection.use { it.createStatement().use { statement -> statement.execute("DROP SCHEMA IF EXISTS $schema CASCADE") } }
        }
    }
}
