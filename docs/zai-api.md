# Z.AI API integration

Gromozeka supports the Z.AI Standard Model API as a first-class `ZAI_API` connection.
It reuses the controlled OpenAI Chat Completions transport while keeping Z.AI request
rules and catalog identity separate from generic `OPENAI_COMPATIBLE` gateways.

## Endpoint and credentials

The bundled connection uses the global Standard API endpoint:

```text
https://api.z.ai/api/paas/v4/
```

Its default credential reference is the `ZAI_API_KEY` environment variable. A deployment
may instead store an inline or file-backed API key through the normal AI catalog secret
boundary. Never place `Authorization` in `httpSettings.extraHeaders`.

The integration intentionally does not configure the GLM Coding Plan endpoint. Coding Plan
keys, supported-tool restrictions and billing are separate from Standard API keys.

## Bundled GLM-5.4 route

The catalog template includes a disabled `zai-api` connection and a
`zai-api-glm-5.4` model configuration. The model specification declares:

- text generation and function tools;
- a 1,000,000-token context window and 131,072-token output limit;
- adaptive reasoning with `low`, `high` and `max` effort;
- `max_tokens` request encoding;
- automatic tool choice only;
- inline XML assistant response framing instead of OpenAI JSON Schema.

Enable the connection and provide its secret before selecting the model configuration for
an Agent. Structured-output, image/file input, provider-native tools and streaming are not
advertised by this first integration slice.

## Tool and reasoning contract

Z.AI Chat Completions accepts at most 128 function tools. Function names must match
`[A-Za-z0-9_-]{1,64}`. Gromozeka validates both constraints before HTTP dispatch.

`AiToolChoice.None` sends neither tool definitions nor `tool_choice`; Z.AI documents only
automatic selection. Required tool choices fail before dispatch. Returned
`reasoning_content` is retained in the provider payload and replayed only for the same
connection, model and conversation thread. Some valid GLM tool-call responses omit
`reasoning_content`; continuation remains supported in that case.

## Validation

The opt-in live test is:

With `ZAI_API_KEY` supplied through the caller's secret environment:

```bash
GROMOZEKA_ZAI_LIVE_SMOKE=true \
  ./gradlew :infrastructure-ai:jvmTest \
  --tests 'com.gromozeka.infrastructure.ai.openai.ZaiApiLiveTest'
```

It performs a real GLM tool call, supplies a synthetic tool result, verifies the no-tools
continuation request and checks the final answer. The test is skipped unless explicitly
enabled.

## References

- [GLM-5.4](https://docs.z.ai/guides/llm/glm-5.4)
- [Chat Completion API](https://docs.z.ai/api-reference/llm/chat-completion)
- [Function Calling](https://docs.z.ai/guides/capabilities/function-calling)
- [API Key Management Guide](https://docs.z.ai/devpack/notice/api-key-management)
