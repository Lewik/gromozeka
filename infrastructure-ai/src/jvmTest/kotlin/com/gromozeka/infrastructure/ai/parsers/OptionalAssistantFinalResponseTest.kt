package com.gromozeka.infrastructure.ai.parsers

import com.anthropic.models.messages.Message
import com.gromozeka.domain.model.Conversation.Message.ContentItem
import com.gromozeka.domain.model.ai.AiConnection
import com.gromozeka.domain.model.ai.AiModelConfiguration
import com.gromozeka.domain.model.ai.AiResponseFormat
import com.gromozeka.domain.model.ai.AiStepOutcome
import com.gromozeka.domain.model.ai.OPTIONAL_ASSISTANT_RESPONSE_SCHEMA_NAME
import com.gromozeka.infrastructure.ai.anthropic.AnthropicSdkMessageMapper
import com.gromozeka.infrastructure.ai.openai.OpenAiResponsesMessageMapper
import com.gromozeka.infrastructure.ai.openai.OpenAiSdkMessageMapper
import com.openai.models.chat.completions.ChatCompletion
import com.openai.models.chat.completions.ChatCompletionCreateParams
import com.openai.models.responses.Response
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue

class OptionalAssistantFinalResponseTest {
    private val format = AiResponseFormat.JsonSchema(OPTIONAL_ASSISTANT_RESPONSE_SCHEMA_NAME, Json.parseToJsonElement("""{
        "type":"object","additionalProperties":false,"required":["fullText","ttsText","voiceTone","attentionRequested"],
        "properties":{"fullText":{"type":["string","null"]},"ttsText":{"type":"string"},"voiceTone":{"type":"string"},"attentionRequested":{"type":"boolean"}}
    }""").jsonObject)
    private val jsonFormat = AiModelConfiguration.AssistantResponseFormat.JSON_SCHEMA
    private val silent = """{"fullText":null,"ttsText":"","voiceTone":"","attentionRequested":false}"""
    private val reply = silent.replace(":null", ":\"null\"")

    @Test fun `only a valid explicit null in one complete final is silent`() {
        fun classify(vararg texts: String) = OptionalAssistantFinalResponse.classify(format, AiStepOutcome.COMPLETE, { texts.toList() })
        assertEquals(AiStepOutcome.SILENT, classify(silent))
        assertEquals(AiStepOutcome.COMPLETE, classify(reply))
        for (invalid in listOf("", "null", "{}", silent.removeSuffix("}"),
            silent.replace("\"fullText\":null,", ""), silent.replace(":null", ":123"),
            silent.replace(":null", ":\" \""), silent.replace(":null", ":\"\""),
            silent.replace("{", "{\"fullText\":\"not silent\","), silent + " {}",
            silent.replace("\"ttsText\":\"\"", "\"ttsText\":\"Speak\""),
            silent.replace("false", "true"), silent.replace("false", "\"false\""),
        )) {
            assertFailsWith<IllegalArgumentException>(invalid) { classify(invalid) }
        }
        assertFailsWith<IllegalArgumentException> { classify() }
        assertFailsWith<IllegalArgumentException> { classify(silent, reply) }
        assertFailsWith<IllegalArgumentException> {
            OptionalAssistantFinalResponse.classify(format, AiStepOutcome.COMPLETE, { listOf(silent) }, { true })
        }
        assertEquals(AiStepOutcome.COMPLETE, OptionalAssistantFinalResponse.classify(
            format.copy(name = "other_schema"), AiStepOutcome.COMPLETE, { error("A different schema must not be inspected") },
        ))
    }

    @Test fun `incomplete failed and refused outcomes cannot be made silent by their text`() {
        for (outcome in listOf(AiStepOutcome.INCOMPLETE, AiStepOutcome.REFUSED, AiStepOutcome.FAILED)) {
            assertEquals(outcome, OptionalAssistantFinalResponse.classify(format, outcome, { listOf(silent) }))
        }
        for (outcome in listOf(AiStepOutcome.TOOL_CALLS, AiStepOutcome.CONTINUE)) {
            assertFailsWith<IllegalArgumentException> {
                OptionalAssistantFinalResponse.classify(format, outcome, { listOf(silent) })
            }
            assertEquals(outcome, OptionalAssistantFinalResponse.classify(format, outcome, { listOf("I will check.") }))
        }
    }

    @Test fun `OpenAI Responses maps deliberate silence but keeps a native compaction checkpoint`() {
        val mapper = OpenAiResponsesMessageMapper("openai-api", "openai-config", "gpt-5")
        fun native(text: String, prefix: String = "") = com.openai.core.jsonMapper().readValue("""{
            "id":"resp-1","model":"gpt-5","status":"completed","output":[${prefix}
                {"type":"message","id":"msg-1","role":"assistant","status":"completed","phase":"final_answer",
                 "content":[{"type":"output_text","text":${JsonPrimitive(text)},"annotations":[]}]}
            ]
        }""", Response::class.java)
        val silence = mapper.toRuntimeResponse(native(silent), jsonFormat, format)
        assertEquals(AiStepOutcome.SILENT, silence.outcome)
        assertTrue(silence.messages.isEmpty())
        val checkpoint = """{"type":"compaction","id":"cmp-1","encrypted_content":"opaque"},"""
        assertIs<ContentItem.ContextCompactionResult>(mapper.toRuntimeResponse(native(silent, checkpoint), jsonFormat, format)
            .messages.single().content.single())
        assertEquals("null", assertIs<ContentItem.AssistantMessage>(mapper.toRuntimeResponse(native(reply), jsonFormat, format)
            .messages.single().content.single()).structured.fullText)
    }

    @Test fun `OpenAI Chat Completions requires a stop and an explicit nullable answer`() {
        val mapper = OpenAiSdkMessageMapper(AiConnection.Kind.OPENAI_API)
        val params = ChatCompletionCreateParams.builder().model("gpt-4o-mini").addUserMessage("test").build()
        fun native(text: String, reason: String) = com.openai.core.jsonMapper().readValue("""{
            "id":"completion-1","model":"gpt-4o-mini","choices":[{"index":0,"finish_reason":"$reason",
                "message":{"role":"assistant","content":${JsonPrimitive(text)}}}]
        }""", ChatCompletion::class.java)
        assertEquals(AiStepOutcome.SILENT, mapper.toRuntimeResponse(native(silent, "stop"), jsonFormat, params, format).outcome)
        assertEquals(AiStepOutcome.INCOMPLETE, mapper.toRuntimeResponse(native(silent, "length"), jsonFormat, params, format).outcome)
        assertEquals("null", assertIs<ContentItem.AssistantMessage>(mapper.toRuntimeResponse(native(reply, "stop"), jsonFormat, params, format)
            .messages.single().content.single()).structured.fullText)
    }

    @Test fun `Claude Messages maps a complete explicit null but not a refusal or truncation`() {
        val mapper = AnthropicSdkMessageMapper(AiConnection.Kind.ANTHROPIC_API)
        fun native(text: String, reason: String) = com.anthropic.core.jsonMapper().readValue("""{
            "id":"msg-1","model":"claude-haiku-4-5-20251001","stop_reason":"$reason",
            "usage":{"input_tokens":20,"output_tokens":10},"content":[{"type":"text","text":${JsonPrimitive(text)}}]
        }""", Message::class.java)
        val silence = mapper.toRuntimeResponse(native(silent, "end_turn"), jsonFormat, format)
        assertEquals(AiStepOutcome.SILENT, silence.outcome)
        assertTrue(silence.messages.isEmpty())
        assertEquals(10, silence.usage?.completionTokens)
        assertEquals(AiStepOutcome.REFUSED, mapper.toRuntimeResponse(native(silent, "refusal"), jsonFormat, format).outcome)
        assertEquals(AiStepOutcome.INCOMPLETE, mapper.toRuntimeResponse(native(silent, "max_tokens"), jsonFormat, format).outcome)
        assertEquals("null", assertIs<ContentItem.AssistantMessage>(mapper.toRuntimeResponse(native(reply, "end_turn"), jsonFormat, format)
            .messages.single().content.single()).structured.fullText)
    }
}
