package com.gromozeka.server

import com.gromozeka.domain.model.User
import com.gromozeka.domain.model.UserIdentity
import com.gromozeka.domain.model.VoiceSpeakerBinding
import com.gromozeka.domain.model.VoiceSpeakerBindingResult
import com.gromozeka.domain.service.SecurityAuditService
import com.gromozeka.domain.service.UserAdministrationService
import com.gromozeka.domain.service.UserDirectoryService
import com.gromozeka.domain.tool.AiToolAccessPolicy
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.mockito.Mockito
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Instant

class VoiceSpeakerIdentityToolsTest {
    private val now = Instant.parse("2026-12-20T00:00:00Z")
    private val owner = User(
        id = User.Id("owner"),
        identities = listOf(UserIdentity.LocalLogin("owner")),
        displayName = "Owner",
        status = User.Status.ACTIVE,
        role = User.Role.OWNER,
        createdAt = now,
        updatedAt = now,
    )
    private val directory = object : UserDirectoryService {
        override suspend fun findActiveById(id: User.Id): User? = owner.takeIf { it.id == id }
        override suspend fun listActive(): List<User> = listOf(owner)
    }
    private val identity = UserIdentity.VoiceSpeaker("voice-session", "1")
    private val temporary = User(
        id = User.Id("temporary-speaker"),
        identities = listOf(identity),
        displayName = "Speaker 1",
        status = User.Status.ACTIVE,
        createdAt = now,
        updatedAt = now,
        loginAllowed = false,
        aiAllowed = false,
    )
    private val target = User(
        id = User.Id("target"),
        identities = listOf(UserIdentity.LocalLogin("target")),
        displayName = "Target",
        status = User.Status.ACTIVE,
        createdAt = now,
        updatedAt = now,
    )

    @Test
    fun `owner lists and binds voice speaker through control MCP`() = runBlocking<Unit> {
        val administration = Mockito.mock(UserAdministrationService::class.java)
        Mockito.`when`(administration.listVoiceSpeakers(owner))
            .thenReturn(listOf(VoiceSpeakerBinding(identity, temporary)))
        Mockito.`when`(administration.bindVoiceSpeaker(owner, identity, temporary.id, target.id))
            .thenReturn(VoiceSpeakerBindingResult.Bound(target.copy(identities = target.identities + identity), temporary.id, true))
        val tools = IdentityToolContributor(
            toolFactory = testServerToolFactory(directory),
            userAdministrationService = administration,
            userDirectoryService = directory,
            securityAuditService = Mockito.mock(SecurityAuditService::class.java),
        ).callbacks
        val context = ServerToolContext(owner)

        val list = tools.single { it.definition.name == "grz_voice_speaker_list" }
        val listed = list.invokeStructured(context, buildJsonObject {})
            .getValue("result").jsonObject.getValue("speakers").jsonArray.single().jsonObject
        assertEquals("voice-session", listed.getValue("identity").jsonObject.getValue("voiceSessionId").jsonPrimitive.content)
        assertEquals(identity.key, listed.getValue("identityKey").jsonPrimitive.content)
        assertEquals(temporary.id.value, listed.getValue("user").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals(true, list.definition.annotations?.readOnlyHint)
        assertEquals(AiToolAccessPolicy.SERVER_OWNER, list.metadata.accessPolicy)

        val bind = tools.single { it.definition.name == "grz_voice_speaker_bind" }
        val bound = bind.invokeStructured(context, buildJsonObject {
            put("voiceSessionId", identity.voiceSessionId)
            put("speakerId", identity.speakerId)
            put("expectedOwnerUserId", temporary.id.value)
            put("targetUserId", target.id.value)
        }).getValue("result").jsonObject
        assertEquals("BOUND", bound.getValue("status").jsonPrimitive.content)
        assertTrue(bound.getValue("changed").jsonPrimitive.content.toBoolean())
        assertEquals(target.id.value, bound.getValue("user").jsonObject.getValue("id").jsonPrimitive.content)
        assertEquals(false, bind.definition.annotations?.readOnlyHint)
        assertEquals(true, bind.definition.annotations?.idempotentHint)
        assertEquals(AiToolAccessPolicy.SERVER_OWNER, bind.metadata.accessPolicy)
        Mockito.verify(administration).bindVoiceSpeaker(owner, identity, temporary.id, target.id)
    }

    @Test
    fun `bind returns current owner on a fenced conflict and rejects unbound invocation`() = runBlocking {
        val administration = Mockito.mock(UserAdministrationService::class.java)
        Mockito.`when`(administration.bindVoiceSpeaker(owner, identity, temporary.id, target.id))
            .thenReturn(VoiceSpeakerBindingResult.Conflict(owner))
        val bind = IdentityToolContributor(
            toolFactory = testServerToolFactory(directory),
            userAdministrationService = administration,
            userDirectoryService = directory,
            securityAuditService = Mockito.mock(SecurityAuditService::class.java),
        ).callbacks.single { it.definition.name == "grz_voice_speaker_bind" }
        val args = buildJsonObject {
            put("voiceSessionId", identity.voiceSessionId)
            put("speakerId", identity.speakerId)
            put("expectedOwnerUserId", temporary.id.value)
            put("targetUserId", target.id.value)
        }

        val response = bind.invokeStructured(ServerToolContext(owner), args)
        assertEquals(true, response["success"]?.jsonPrimitive?.content?.toBoolean(), response.toString())
        val conflict = response.getValue("result").jsonObject
        assertEquals("CONFLICT", conflict.getValue("status").jsonPrimitive.content)
        assertEquals(owner.id.value, conflict.getValue("currentOwner").jsonObject.getValue("id").jsonPrimitive.content)
        assertTrue(bind.callResult(args.toString(), null).isError)
        assertTrue(bind.invoke(ServerToolContext(owner), buildJsonObject {
            put("voiceSessionId", identity.voiceSessionId)
        }).isError == true)
    }
}
