# Gromozeka Development Guide

This document is the repository-level entry point for development without a
running Gromozeka instance. AI connections, model specifications, runtime
assignments, Agents, and Prompts are managed by the central Server. Repository
resources are import templates, not a second live configuration source.

For temporary, unredacted provider protocol capture, see
[Dangerous AI traffic dump](ai-traffic-dump.md). One opt-in flag covers all
implemented AI providers on the process executing the calls.

## Current Architecture

Gromozeka is a Kotlin Multiplatform application with Compose clients, a central
Server, and standalone Workers.

- `:shared` contains cross-cutting primitives and utilities.
- `:domain` contains technology-light models, repository contracts, service
  contracts, presentation contracts, and tool contracts.
- `:application` implements use cases, orchestration, and transactional
  workflows.
- `:infrastructure-db` implements PostgreSQL persistence.
- `:infrastructure-ai` contains provider integrations, MCP, memory, embeddings,
  and tool implementations.
- `:state-sync` provides storage- and transport-neutral invalidation, snapshot
  coalescing, shared loads, and stale-replica protection.
- `:remote-protocol` and `:remote-client` define the client-to-Server boundary.
- `:server` is the control plane and web endpoint.
- `:worker` is a trusted standalone executor.
- `:worker-runtime` contains the shared KMP Worker registration client and
  Gateway runtime: handshake, reconnect, heartbeat, request/response routing,
  cancellation, capability/tool publication, and the durable event outbox with
  bounded HTTP batch delivery. JVM/Spring lifecycle, TLS
  configuration, and tool implementations stay in `:worker`; mobile lifecycle
  and storage stay in `:mobile-worker`.
- `:presentation` contains the shared Compose clients and presentation state.
- `:presentation-android` packages the Android client application.
- `:mobile-worker` contains the shared mobile Worker runtime.
- `:mobile-worker-android` packages the Android mobile Worker application.
- `:application-updates` shares authenticated update polling, verified downloads,
  and native installation between desktop and Android clients and Workers. See
  [Private application updates](application-updates.md) for the independent HTTP
  protocol, package staging, and signing setup.

Dependencies should point toward domain contracts where practical. Framework,
storage, provider, and transport details stay in their infrastructure modules.
Presentation bootstrap may wire infrastructure, but ordinary UI code should use
domain and application abstractions.

The central Server uses one Spring Boot Servlet container: MVC controllers for
HTTP, Spring WebSocket handlers for `/ws` and `/worker/ws`, and ordered Spring
Security filter chains (OAuth endpoints first, native HTTP paths second). There is no parallel Ktor Server listener. The clients
and shared Worker runtime retain Ktor Client and the common Kotlin serialization
protocol. Moving the JVM Server does not move Spring dependencies into KMP clients
or replace coroutine-based application services with Spring AI orchestration.

Worker Gateway binary WebSocket messages have a 128 MiB transport limit on both
Server and JVM Worker. Client `/ws` messages and text messages retain the 16 MiB
limit. The Server uses partial-message delivery with 64 KiB binary and 64K-character
text receive buffers, including the servlet container defaults. Per-connection
assemblers allocate only for messages being received and enforce the complete
encoded-message limit across all fragments; text is counted in UTF-8 bytes.
Partial state is released on completion, rejection and disconnect. Do not set
Tomcat's receive buffers to the full message limit: it allocates those arrays for
every open connection, even in idle sessions.

Remote client disconnect cleanup runs in a cancellation-protected context, removes
the presentation registration before waiting for cancelled work, and attempts each
remaining cleanup independently. Waiting for concurrent requests and stopping each
owned voice service have deadlines; failures are logged with the connection and
resource. A cancellable `join` in an unprotected `finally` can otherwise skip
unregistration even when every joined request has already completed.

The separate 64 MiB Worker request payload limit is unchanged.
Worker Gateway protocol 21 encodes opaque request/response payloads as
CBOR byte strings rather than numeric arrays, removing their per-byte expansion.
The same codec is used for transport and persisted Server envelopes; there is no
old-format reader. Server and all Workers require a [coordinated update](worker-request-delivery.md#protocol-21-cutover).
Queue-wide memory/backpressure and cache-backed payload fetching remain separate work.
Protocol 23 adds HTTP quota feedback and model-configuration admission identity to
the Server-owned admission introduced in protocol 22. See [HTTP TPM policies](ai-tpm.md) and [AI concurrency groups](ai-admission.md) for the coordination,
recovery and upgrade contract. It retains protocol 21 byte-string encoding.
Protocol 24 separates context inspection and compact-only operations from ordinary
inference, and moves compaction policy to model configurations. Upgrade Server and
Workers together; finish in-flight AI operations before updating. See
[blocking compaction](ai-http-settings.md#blocking-conversation-compaction).
Protocol 27 adds gated command/SDK-grant registration. Managed commands receive MCP URL,
a scoped credential and the configured Worker CA automatically. Server persists one grant
per command, enforces the initiating user/Agent scope and publishes daily aging reminders.
See [the shared SDK contract](worker-request-delivery.md#shared-python-and-shell-sdk).
Protocol 28 adds explicit count-endpoint suppression to context inspection. Normal
conversation steps reuse a content-bound usage baseline and local estimates on Server;
only missing/invalidated baselines use the configured counter. Model configurations can
select the current count API, local-only counting, or another model configuration.
See [context counting policy](ai-http-settings.md#context-counting-policy).
Protocol 29 adds tool-free `isolated_ai_call_v1` inference and binary workspace file
reads. Server and Workers must be updated together. See [isolated AI calls](ai-call.md).
Protocol 30 adds proactive compaction configuration and detached native-prefix
capability. Full compactions retain a whole-message suffix; prepared-result
publication and cancellation are fenced by Runtime storage. See [proactive compaction](proactive-compaction.md).


`ServerHttpSettings` preserves the existing `GROMOZEKA_REMOTE_*`, static-root,
secure-cookie, and explicitly trusted forwarded-HTTPS settings. Framework proxy
header rewriting is disabled. HTTP authentication resolves existing opaque user
sessions, Worker credentials, MCP PATs, or scoped MCP OAuth tokens; project/resource/tool
authorization remains in the application services. Generated development passwords,
Spring's default form login and HTTP Basic are not alternate login paths. OAuth's small
server-rendered login form calls the existing `AuthenticationService`; its temporary
Servlet session stores CSRF and the pending redirect, not an independent user identity.

### External MCP OAuth

Set `GROMOZEKA_OAUTH_ISSUER` (property `gromozeka.oauth.issuer`) to the **explicit public
HTTPS origin**, e.g. `https://gromozeka.example`. Paths, credentials, query and fragment
are rejected; explicit HTTP loopback origins are allowed for isolated development only.
Do not derive the issuer from Host or enable blanket proxy-header trust. Existing MCP
allowed-host/allowed-origin and explicitly trusted TLS-proxy settings still apply.
Without this property the OAuth configuration/pages are absent; native login and PATs
continue to work. This phase does not redesign manual script-token scopes/lifetimes.

The profile uses Spring Security Authorization Server's code/PKCE-S256, consent, token,
metadata and revocation protocol. `/.well-known/oauth-protected-resource/mcp` describes
`<issuer>/mcp`; `/.well-known/oauth-authorization-server` describes the issuer. Both the
authorization and token request must carry that exact `resource`; the only scope is
`mcp`. This is broad **existing-user** MCP tool authority, including mutations and Worker
operations when that user is allowed to perform them, not a read-only scope or an AI
permission grant. An explicit Authorization header never falls back to an ambient
browser session if its bearer token is invalid.

Registration uses HTTPS Client ID Metadata Documents (CIMD), with bounded transient
caching and durable client snapshots for authenticated authorization attempts. The
fetcher forbids redirects and private/link-local/loopback DNS results at socket resolution,
limits response bytes and timeouts, and never forwards cookies/credentials. Public clients
use `none` authentication; local callback ports may vary but host/path must match registered
metadata. Pre-registered public clients are also supported internally. DCR, OIDC,
client-credentials, DPoP and third-party browser-SPA CORS are not part of this profile;
unsupported endpoint/capability metadata is not advertised. No Spring AI tool scan or
parallel user database is introduced.

Access tokens are opaque and expire after 10 minutes. Clients advertising `refresh_token`
receive a rotating refresh token with an **absolute 30-day grant lifetime**. Spring's
public-client refresh restriction is extended narrowly: its native grant validation and
response generation remain in charge, while one PostgreSQL transaction locks the grant
around the entire token operation. Old refresh hashes remain recognizable; a reused
refresh token from the same client revokes the whole grant, including its successor.
Two concurrent refresh attempts therefore do not both succeed; the loser triggers reuse
revocation. Clients must serialize refresh and must not blindly retry after an uncertain
response. Token responses are buffered until commit. V75 contains the framework JDBC
schema and refresh history, separate from user sessions/PATs.

`/oauth/connections` lists up to 100 active connections for the signed-in user and supports
CSRF-protected revocation. `/oauth2/revoke` accepts a client's access or refresh token and
revokes that grant. Each MCP request checks expiry, issuer/audience and the user's current
active/login status; the existing application authorization still runs for every tool.
A Server restart preserves approved clients/grants, not an unfinished browser CSRF session.
The current server-rendered pages are English.

#### Connecting Claude Code

With the explicit issuer and MCP allowed host configured on the Server, add the endpoint
without a PAT header or preconfigured client ID. Tested with the installed Claude Code
2.1.296; the client discovers CIMD/PKCE automatically:

```bash
claude mcp add --transport http --scope user gromozeka https://gromozeka.example/mcp
claude mcp login gromozeka
claude mcp get gromozeka
```

`add` only saves configuration; check that `get` reports **Connected**, not merely exit 0.
Use the browser to sign in with an existing Gromozeka user and approve MCP access.
For headless/SSH use, `claude mcp login gromozeka --no-browser` prints the authorization
URL. This flag suppresses automatic browser launch; it does not disable the client's
loopback callback listener. A browser on the same machine can complete the callback
directly. Pasting the redirect URL is an alternative when the automatic return cannot
reach that listener, not a mandatory extra step after successful authentication.
Revoke the connection at `<issuer>/oauth/connections`; subsequent client requests must
no longer succeed. `claude mcp logout gromozeka` clears the client's local credentials.

The isolated real-client check used the actual binary's `mcp login/get` and SDK-control
`mcp_call`, not a simulated OAuth client or a model-generated account of tool effects.
It covered browser login/consent, one native project creation, credential reuse in a new
CLI process, refresh after controlled expiry of the disposable access-token DB row, and
browser revocation followed by client rejection. No user/model messages were sent to a
provider. Default client negotiation initially tried MCP 2026-07-28 and then successfully
used 2025-11-25; this is not evidence that the Server supports the 2026 protocol revision.

Do not replace a real macOS user's HOME to isolate a CLI test and assume Keychain will
remain unaffected: the initial experiment coincided with a recurring Keychain dialog and was
stopped. The successful OAuth transport check used a disposable config/credentials
profile and the CLI's native file-storage fallback, making `security` unavailable only
inside that test process's PATH; Chromium used its own headless profile with a mock
Keychain. This is a test isolation measure, not a recommended user configuration and
not validation of macOS Keychain integration. Real user configs and credentials are not
copied into the fixture. Remove the private credential files and all owned processes
when the check ends.

`McpOAuthPolicyTest` covers deterministic input boundaries. The opt-in
`PostgresMcpOAuthProtocolTest` exercises the production Spring filters and JDBC persistence
against a fresh schema upgraded from V74 to V75; it requires
`GROMOZEKA_POSTGRES_RUNTIME_TEST=true` and explicit `GROMOZEKA_POSTGRES_URL`,
`GROMOZEKA_POSTGRES_USER`, `GROMOZEKA_POSTGRES_PASSWORD` (empty password allowed, unset not).
It substitutes only CIMD HTTP retrieval and user-directory fixtures, not token/consent
protocol or storage. It does not connect to a real client's account or call a model.

Native `/mcp` uses the official MCP Java SDK's stateless Servlet transport and
complete schema maps. Each request gets a fresh authenticated native catalog;
there is no second tool registry or Spring AI tool scan. Callback coroutine jobs
belong to that HTTP request and are cancelled/joined with it. SDK errors are
serialized as bounded protocol errors, never Throwable beans with causes or
stack traces. The removed `/mcp/control` route and legacy memory tools are not
exposed. WebSocket callbacks feed a bounded coroutine channel; overload,
failed sends, disconnects, and shutdown close that connection and its owned work.

HTTP regression tests use actual MVC dispatch and the production Security filter
chain without a database or listener. They are separate from opt-in boot/process
smokes and from real provider calls. Server startup/packaging must not trigger a
Wasm build: the static handler serves only an already-built configured directory.

Declarative client state is synchronized by revisions rather than transported
as mutation deltas. Application services publish affected resource keys after
their transaction commits. Clients conflate invalidations, pull the latest
revision, and then reuse the existing typed read request for the current
snapshot. Reconnect starts from a fresh snapshot; it does not replay missed
declarative mutations. Conversation messages and other ordered event streams
remain separate because they cannot be safely conflated.
The conversation timeline reads bounded pages over authenticated HTTP separately
from the command WebSocket. Pages use thread/position cursors and include an event
watermark; the client subscribes after that watermark and applies message events
incrementally. A replay gap resets the visible page instead of replaying an
unbounded backlog. Completion events do not reload history. Timeline previews omit
provider replay state and signatures; the full persisted messages remain available
for model context and explicit detail/edit reads. Older pages preserve scroll
anchors, and search loads a page around its target message.

Active model-call presentation is a separate cumulative state-sync snapshot.
It is intentionally transient: losing it must not affect model execution,
conversation history, cancellation, or terminal runtime events.

The main dogfood chat path is `OPEN_AI_SUBSCRIPTION`, implemented by
`:infrastructure-ai:openai-subscription`. Spring AI adapters remain responsible
for other providers, embeddings, and auxiliary integrations. Provider quirks
belong behind those infrastructure boundaries rather than in domain workflows.

`OPENAI_SIWC` is the separate official Sign in with ChatGPT integration. It uses
dynamic OAuth registration at `https://auth.openai.com` and the public
`https://api.openai.com/v1/responses` and `/models` endpoints. It deliberately
shares the OpenAI Responses request/replay mapper with `OPENAI_API`; authentication,
model discovery, provider identity and fixed protocol policy remain separate.
SIWC requests are stateless (`store=false`), streamed, and never send
`previous_response_id` or `max_output_tokens`. Native compact and provider token
count remain disabled until those exact SIWC routes are verified; local context
measurement and configured text compaction remain available. These are adapter
policies, not user-facing compatibility flags. Materialized image and document
inputs use the shared Responses mapping; provider `file_id` image sources are
rejected because this flow has no Files upload API.

Interactive SIWC authorization starts from the native desktop client's AI
connection settings. The desktop binds a one-time callback to its own
`127.0.0.1` and opens the system browser. Before exchanging the authorization
code, it sends the callback's issued client ID to the authenticated Server over
HTTPS. The Server rejects a returning mismatch and durably checkpoints a new ID,
then the desktop exchanges the code locally and transfers the token response.
The Server supplies its stable `ext_agent_host_id`, revalidates the ID token,
nonce, audience, granted sharing scope and existing account binding, and imports
the credentials. Browser/PWA clients can inspect status but direct users to the
desktop app for initial or terminal reauthorization. There is no Server-hosted
callback, logged authorization URL or SSH port forwarding. An authorization
attempt expires after ten minutes.

After import, the Server refreshes and uses the grant autonomously; the desktop
client is not required to remain online. One execution host owns one rotating
grant. Credentials live under
`<GROMOZEKA_HOME>/openai-siwc`, are owner-only and encrypted with a host-local key;
this prevents accidental plaintext disclosure but does not protect against an
attacker who can read the complete Gromozeka home. Do not use one copied grant
concurrently on multiple hosts. The current host record is intentionally
single-account. Reauthorization uses the issued client ID but no ID-token/email
hint, so ChatGPT shows its account selector. Disabling the connection stops use
but does not revoke the renewable session; disconnect it in ChatGPT Settings when revocation is required.
An account picker, in-app revocation, and Worker enrollment can be added later
without changing the Responses projection.

Subscription WebSocket continuation compares canonical input items, not independently
formatted copies of function calls. The default function namespace is explicit
`functions` for Responses Lite and omitted for ordinary subscription Responses;
provider output replay and persisted history use the same model-profile-aware
normalization. Explicit `web` namespaces and opaque reasoning are preserved.
Changes to tools, instructions, history, reasoning or compaction still require a
full request when the strict prefix/transport signature changes. Mismatch logs
report only allowlisted top-level field/type labels, positions and item counts,
never argument values, text, arbitrary provider keys or signed payloads. This does
not add incremental transport to the separate public SDK/gateway adapters.

Each finite model step returns an explicit `AiStepOutcome`: completion, external
tool requests, provider continuation, truncation, refusal, or failure. The Server
persists completed assistant blocks before executing tools. Provider continuation
also covers client-executed provider tools. Their messages carry the
`providerManagedTool` metadata flag and are excluded from application tool
routing. The adapter executes one persisted pending call in the next finite
step, persists its result through another continuation, and then resumes the
model. Cancellation and the conversation iteration limit still apply.

OpenAI Subscription models with `use_responses_lite=true` receive the `web.run`
function namespace and use the subscription `/alpha/search` endpoint. Ordinary
Responses models keep the hosted `web_search` tool. Both honor the connection's
web-search switch and the agent's native-tool policy. Search uses the same
connection, model, and conversation key as model execution; raw provider replay
is restricted to that connection/model. Reference IDs and text results survive
runtime restarts; encrypted search output is not added to visible history.

Subscription Responses Lite compaction is a separate finite model step. The
adapter checks the configured token threshold before inference, using a local
request estimate and the most recent persisted provider usage for the same
connection/model. It sends `compaction_trigger`, persists the returned opaque
`ContextCompactionResult` with bounded recent user text, and returns `CONTINUE`.
The next step replays that checkpoint instead of the covered history, including
after a Server restart. Compaction never dispatches tools. Ordinary Responses
models keep server-managed `context_management` compaction. Token estimates are
approximate; encrypted payloads and images must not be counted as base64 text.

Provider continuation enqueues another model step under the existing turn limit without inventing a
user message. Incomplete or refused batches never execute external tools.

Assistant remarks, readable reasoning, and opaque-reasoning placeholders are
displayed in received order. This is not token streaming. TTS still consumes only
the existing structured assistant speech fields, never reasoning. Native signed
blocks and provider phases are retained for same-provider replay; readable UI
content is not a replacement for opaque provider state.

Claude Code uses a locally validated JSON envelope, not native external tool use.
Its `tool_calls` branch contains ordered `content` entries: `tool_call` with
`action_name`/`arguments`, or `message` with the usual assistant payload. The
`final_answer` branch ends the turn. The complete assistant text and all action
arguments are validated before dispatch, not just the CLI's terminal text
projection. Completed content blocks may share a message ID; they must not be
deduplicated by that ID. Quoted tool syntax inside a valid answer is ordinary
text, never executable input. Signed thinking is retained separately, unchanged.
Tool results arrive in the next transcript step; remarks cannot stand in for
results. Copilot likewise keeps external execution in Gromozeka while collecting
completed SDK assistant events.

A rejected Claude response invalidates only its native session and process lease.
There is exactly one automatic retry, in a fresh native session rebuilt from the
canonical Gromozeka checkpoint and tail. Rejected text, thinking, corrections and
compaction data are not copied into that retry or accepted replay. A second
invalid response is a visible failure; no candidate actions are dispatched.
Diagnostic IDs, failure categories and response fingerprints identify the rejection
without logging its private text. Successful retry usage includes both attempts,
while context usage describes only the accepted session. This is protocol
validation, not a semantic truth detector for arbitrary prose inside valid JSON.

Claude Code compaction notifications and replay data have separate roles. A
`compact_boundary` is retained as message metadata; the persisted compaction
payload contains the synthetic summary and retained native messages, including
attachments. The Worker mirrors its CLI transcript in the session state so a
new process can continue tracking the retained tail. A fresh or forked session
replays the latest checkpoint and subsequent Gromozeka messages. An explicit
missing-native-session error also retries through that path. Apart from that
case and the bounded response-validation retry above, arbitrary provider failures
and cancellation never restart a call automatically.

Configured Claude Code compaction thresholds use the last measured context usage.
At or above the threshold, Gromozeka invokes the built-in `/compact` between model
steps in the same CLI session, before sending the next input. The CLI's native
auto-compaction remains active. Its `--autocompact` flag selects a window size,
not an exact threshold, so Gromozeka does not substitute that flag for the policy.
Safe mode disables customizations; built-in slash commands remain available for
this explicit control operation. User messages remain wrapped as transcript data.

Run the opt-in Claude Code recovery checks with an authenticated local CLI:
`GROMOZEKA_CLAUDE_COMPACTION_LIVE=true ./gradlew :infrastructure-ai:jvmTest --tests '*ClaudeCodeCompactionLiveTest' -q`.
They use synthetic Haiku conversations and verify both policy-triggered and
native automatic compaction, forks, and missing-session recovery.

Voice input owns its destination from the start of a recording or detected
phrase. PTT retains that target through microphone preparation and recognition;
continuous input carries a separate target with each queued phrase. Both use
`VoiceInputDelivery` for auto-send and composer insertion. Delivery must never
resolve the currently selected tab again or redirect a result when its target
has closed. Provider VAD forwards the speech-start `item_id` through the Server
so transcripts arriving out of order retain their original destinations.

Current-client PTT streams mono PCM chunks immediately through the
`REALTIME_TRANSCRIPTION` runtime assignment. It requests one complete result:
partial and per-segment text remain on the Server, which orders immutable final
segments and returns the assembled phrase when the button is released. The
existing voice-input queue then applies the same target, ordering, draft, and
auto-send rules as bounded transcription. A lost connection fails that phrase
explicitly; this path does not replay audio or attempt seamless resume. Worker
input remains a bounded capture handled by the `SPEECH_TO_TEXT` assignment.

### Realtime transcription

`REALTIME_TRANSCRIPTION` supplies streaming speech recognition for current-client PTT
and thread voice. There is no separate Live tab. The client sends mono PCM16 at 16 kHz,
big endian, and the Server owns ordering, admission, provider lifetime, Stop drain, and
Cancel cleanup.

Current-client PTT requests one complete phrase. Partial and per-segment provider text
remain internal; release drains immutable finals into one result and then uses the normal
voice-input delivery queue. A lost connection fails the phrase explicitly and never
replays unknown audio effects. OpenAI realtime transcription requires a Server-targeted
OpenAI API runtime and the current client's microphone.

Thread voice requires a Soniox realtime runtime with provider endpoint detection and
speaker diarization. Each non-empty finalized item becomes one ordinary conversation
message and is steered immediately to the session's pinned agent. The timeline preserves
provider commit order even if a later final arrives first. A duration-bounded one-minute
Server spool absorbs temporary provider backpressure; overflow is a visible retryable
session failure rather than silent audio loss. Soniox reconnect remains inside the
provider adapter and preserves the same stream only when the provider confirms the
numbered handoff. While local assistant TTS is playing, the client replaces microphone
chunks with equal-length zero PCM, preserving sequence and stream timing without feeding
the assistant's own voice back into Soniox. User barge-in during playback is intentionally
not supported yet. Thread voice does not request provider-native translation; optional UI
translation uses the independent `TEXT_TRANSLATION` runtime.

`OpenAiRealtimeTranscriptionLiveTest` and `SonioxRealtimeTranscriptionLiveTest` remain opt-in
real-provider adapter evaluations. They use synthetic or user-supplied audio and named
environment credentials; they do not start the application or record a microphone.
Their existing `GROMOZEKA_OPENAI_LIVE_*` and `GROMOZEKA_SONIOX_LIVE_*` variables name the
provider test fixtures, not a product Live tab. Local unit tests cover PCM ordering,
terminal drain, reconnect framing, diarized final ordering, ownership, and cancellation.

The separate `stt-async-v6` model configuration can be assigned to `SPEECH_TO_TEXT`
for bounded push-to-talk transcription. The adapter uploads the complete captured WAV,
creates and polls an asynchronous transcription, retrieves its final text, and then
immediately deletes both remote resources after a terminal result. Cancellation or
timeout cleanup is best-effort: an in-flight transcription and its file may remain
until Soniox's fixed 30-day retention removes them. It deliberately disables
diarization and native translation. The realtime `stt-rt-v6` model remains exclusive
to Live.
`SonioxSpeechTranscriptionBackendTest` includes an opt-in real-service check: set
`GROMOZEKA_SONIOX_SPEECH_SMOKE=true`, inject a `SONIOX_API_KEY` with Async STT and
Files permissions, and point `GROMOZEKA_SONIOX_SPEECH_WAV` to a mono 16 kHz PCM WAV. Optional variables are
`GROMOZEKA_SONIOX_SPEECH_LANGUAGE` and comma-separated
`GROMOZEKA_SONIOX_SPEECH_EXPECTED`.

### Thread voice sessions

A thread voice session is owned by one authenticated client connection and is pinned to
one conversation, thread, and connected agent. The client streams ordered mono 16 kHz
PCM16 to the Server. Soniox performs provider endpoint detection and diarization. Each
non-empty finalized segment becomes an ordinary user-role conversation message and is
submitted immediately with `STEER`; finalized segments are never accumulated into a
batch. Stable message ids make a lost admission acknowledgement safe to retry without
creating duplicate speech.

Diarized speakers start as active users without login or AI permission. Their stable
voice identity is preserved on messages. The Server owner can inspect and bind that
identity to an existing active user through `grz_voice_speaker_list` and
`grz_voice_speaker_bind`; a fenced repeated binding is idempotent. The session fails
explicitly if its source thread changes, access is revoked, the provider fails, or the
bounded one-minute PCM spool overflows. Disconnect and Cancel abort unfinished provider
work; Stop drains accepted audio and finalized segments before the terminal state.

### On-demand message translation

`TEXT_TRANSLATION` is a separate optional runtime purpose requiring `TEXT_GENERATION`
and `STRUCTURED_OUTPUT`, because it preserves the selected Agent's ordinary response contract.
It has no chat fallback. The import template assigns `gpt-5.4-mini`; another eligible
model can be selected explicitly without changing ordinary chat runtime selection.

Translation is a per-user presentation setting. The target language defaults to the
interface language and can be overridden globally or for one thread. Desktop can show
the translation beside, below, instead of, or on hover over the original. Compact and
mobile layouts always show it below the original. Canonical conversation messages stay
unchanged: translations are requested lazily for visible messages and are never appended
to conversation history. Each client has one sent translation request at a time. Scrolling
removes hidden messages from its unsent queue. A request that was already sent can finish
and fill the cache before that client sends its next request.

The Server runs only one translation model call at a time across all clients. Cache hits
and not-modified responses do not wait for that slot. Waiting for a slot and running the
model call each have a separate 180-second limit. If no slot becomes available in time,
the request fails without calling the model. The client allows both limits plus 20 seconds
for request preparation and transport.

The client sends only the conversation, thread, target message, context agent, and target
language. After rechecking current project, participant, branch, Agent, catalog, and Worker
access, the Server captures the same normal Agent context through the target message. This
preserves the ordinary system prompts, user profile, pins, skills, environment, authorship,
roles, and message projection. The Server then appends one trusted user-role command asking
the translation runtime to translate only the immediately preceding message. Tool calls are
disabled; when supported by the translation runtime, the ordinary selected tool schemas are
retained so the provider prefix remains as close as possible to a normal Agent request. The
translation uses isolated provider session/continuation state and does not advance the
ordinary chat runtime's continuation. For OpenAI Subscription the transport namespace is
isolated while the ordinary conversation prompt-cache key is retained. When chat and
translation use the same provider model, their request prefix can therefore reuse the same
provider cache; a different eligible model still receives equivalent context.

The Server caches only exact completed requests by a fingerprint covering the complete
projected context and runtime selection. The client keeps a separate bounded display cache
keyed by message content, context revision, context agent, and target language. Loading or
editing earlier history invalidates the display entry and causes the Server to rebuild the
canonical context; stale concurrent responses cannot replace newer UI state.

`TextTranslationOpenAiTest` exercises the real OpenAI SDK adapter with ordinary conversation
messages followed by the same final translation command. Enable it with
`GROMOZEKA_OPENAI_TEXT_TRANSLATION_SMOKE=true`; optional comparison inputs are
`GROMOZEKA_OPENAI_TEXT_TRANSLATION_MODEL` and
`GROMOZEKA_OPENAI_TEXT_TRANSLATION_REASONING`. Run
`:server:test --tests '*TextTranslationOpenAiTest'` with
`--no-daemon --no-configuration-cache`. The probe is not human translation-quality
certification.

## Personal Message Delivery

The authenticated User owns one delivery preference across conversations and clients:
`STEER` (default when unset) or `QUEUE`. It is stored separately in
`user_message_delivery_preferences`, not in the legacy Server-wide `UserProfile`.
Get/set requests have no client-supplied user ID; StateSync invalidations use the
same authenticated user's scope. The setting applies only to newly submitted
human chat input, not peer requests/results, command completions, or other
runtime-owned ingress. Already accepted messages retain their placement.

Admission resolves placement under the conversation coordinator's lock. Steer
for the active agent uses the next safe boundary, including a model-only response
or a continuation gap, without cancelling a model/tool call or splitting a tool
call/result pair. Full-turn input remains queued across every continuation.
Idle input starts normally in either mode. Explicit input to another agent is
not injected into the current agent; broadcast input steers the active responder
while retaining queued responses from other selected agents. Response review's
stale-input guard and Stop/Interrupt controls remain authoritative.

Queued human input is delivered as distinct ordered messages in a reserved batch,
not one model response per message. Both delivery boundaries share the coordinator's
batch selection/reservation lifecycle and the engine's message-appending path.
At turn start, the root claim atomically reserves the contiguous compatible
END_OF_TURN followers; even an empty snapshot is final for that root. Messages
admitted after the claim wait for the next turn. At a Steer safe point, the runtime
reserves the currently eligible AFTER_TOOL_RESULT input before the next model call.
Retries see the same reservation, completion acknowledges it, and abort/incidents
preserve uncompleted inputs; history insertion remains idempotent by message ID.

A turn-start batch requires the same authenticated local human, recipient set and
execution requirements. Another actor/recipient, a history operation, an external
channel or a runtime-owned notification is a boundary, not something to skip over
or execute with the first caller's credentials. Matching broadcast submissions
cause one response per selected agent for the whole batch. Attachments, instructions,
authors and message IDs stay on their original messages. Existing mixed-actor Steer
provenance remains fail-closed; it never borrows the original caller's credentials.

## Compose UI Compatibility

Compose Multiplatform is pinned to `1.13.0-alpha02` to include the
[upstream backing-input focus fix](https://github.com/JetBrains/compose-multiplatform-core/pull/3446)
for iOS Safari 27. Repeated `focus()` requests outside the initiating user gesture
can suppress the software keyboard; do not layer an application monkey patch over
the fixed Compose input strategy.

The [release migration notes](https://github.com/JetBrains/compose-multiplatform/releases/tag/v1.13.0-alpha02)
require Kotlin 2.4.20 or later for Wasm/JS and Android compile SDK 37.1.
The Compose-consuming Android library/application modules use that SDK; their
minimum and target SDK levels are unchanged. Desktop distributions explicitly
keep JRE fonts (`stripJreFonts = false`) to preserve the previous fallback behavior.

Verify JVM UI tests, Wasm browser tests/production distribution, and desktop
packaging when changing this stack. Headless browser tests cannot prove that an
iPhone's software keyboard opens. Device verification must include tapping the
composer, typing, dismissing/reopening the keyboard, and moving between a modal
text field and the composer, including a home-screen launch on iOS 27 or newer.

For automated Web smoke checks, derive pointer coordinates from current semantics
bounds: the Canvas, not the accessibility DOM node, receives clicks and taps.
Editable values may be absent from that DOM even when drawn correctly. Verify
rendered output or an intercepted synthetic form request instead of relying on
`HTMLElement.value`. Use mocked authentication status and synthetic credentials;
never send smoke-test logins to a real Server. For route-based mocks, disable
Service Workers in the test browser context (`serviceWorkers: 'block'`), otherwise
requests can bypass interception. This does not validate the installed PWA lifecycle.

### WebKit Wasm numeric argument workaround

On iOS 27.2, WebKit can corrupt `f32`/`f64` arguments in a
Wasm → strict JavaScript → Wasm call chain
([WebKit 329421](https://bugs.webkit.org/show_bug.cgi?id=329421)).
This can make Skiko reject a dashed path and then fail layout with invalid
dimensions, leaving the web client blank. Both the released Compose version
and a newer Compose/Skiko build reproduced the failure on a physical iPhone.

The Webpack loader in `presentation/webpack/skiko-import-bridge.cjs` wraps only
the Kotlin import object's Skiko functions. Its runtime must remain a separate,
**non-strict CommonJS module**: converting it to an ES module or adding
`"use strict"` restores the failing optimized call path. A strict wrapper with
`try/catch` also failed after JIT warmup. Arguments, return values, exceptions,
and non-function imports pass through unchanged; browser-wide WebAssembly APIs
are not patched. Both helper files are Gradle inputs, and unexpected compiler
import layouts fail the build instead of silently dropping the workaround.

When changing or removing this bridge, verify the minified production bundle
on a physical affected iPhone after repeated calls, as well as ordinary browser
tests. The upstream-style numeric reproducer failed without the bridge and
passed with it after 100,000 calls per path; the authenticated client also
rendered and accepted input. Use HTTPS for device verification: iOS can disable
JIT on plain HTTP, hiding this optimized-path regression. A future WebKit source
fix alone does not prove that deployed iOS versions contain it.

## Interface Localization

`localization/en.json` is the canonical interface catalog. Keep semantic context
in `localization/context.json`, terminology in `localization/glossary.json`, and
generation guidance in `localization/translator-prompt.md`. Packages remain
ordinary JSON; update every bundled locale when adding or changing a message.
Use the active translation in UI helpers and structured `LocalizedText` for
messages resolved at display time. Preserve user content and raw diagnostics.

Personal translation packages and shared/per-client choices belong to the
authenticated User on the Server. Clients retain a bootstrap/offline display
cache. The nine `grz_translation_*` MCP tools expose source context, validation,
package management, selection, and synchronization to Agents. See
[interface translations](../localization/README.md) for the package format,
ownership contracts, and validation commands, and
[Web font fallback](localization-fonts.md) for bundled font resources.

## Suggested Reply Settings

`UserProfile.suggestedRepliesSettings` owns two independent nonblank instructions:
`inlinePrompt` for the main response and `separatePrompt` for dedicated generation
and manual regeneration. Both start with the same concise, language-preserving
instruction and a recommendation of 112 total reply characters. That number is
editable prompt text, not a new output validator or truncation rule. The existing
reply sanitization policy is unchanged. JSON/XML field names, output syntax,
the separate generator's system prompt and the conversation wrapper stay code-owned.
The existing `grz_user_profile_get` and `grz_user_profile_update` tools expose these
settings; updates still replace the complete shared profile, not a partial patch.

`contextMode` selects `RECENT_MESSAGES` (the last ten nonblank readable messages,
up to 4000 characters each) or `FULL_THREAD`. Despite the user-facing name,
`FULL_THREAD` uses the same provider-aware compacted history window as an ordinary
turn: the latest effective checkpoint plus its current tail, not every archived
message body. Text and stored tool previews retain their normal message structure,
while media is replaced with bounded textual placeholders before any artifact bytes
are read so an independently configured text-only suggestions runtime remains usable.
The suggestion instruction is appended as one request message. Initial generation
includes the newly generated answer; manual regeneration ends at the selected source
answer.

The Settings editor keeps both instructions adjacent and offers the context choice
for separate calls. Blank local drafts show validation and are not persisted.
Existing profiles retain their saved mode and use the new preferences' defaults.

## Corporate Compatibility

External integrations must respect the operator's selected provider policy. A
disabled or unconfigured provider must receive no requests, including discovery
calls, health probes, fallback traffic, embeddings, speech, or auxiliary tool
calls. Provider-specific integrations and optimizations are welcome, but they
must stay explicit, isolated, and operator-controlled rather than silently
bypassing deployment policy.

The optional [Telegram group channel](telegram-channel.md) is disabled by default
and intended only for explicitly enabled personal deployments. It is a Server
channel adapter using the conversation actor, not a Worker or a separate LLM loop.

Before adding a runtime or distributable dependency, verify that its license
permits the intended closed-source commercial use and distribution without
reciprocal source-disclosure obligations. Proprietary CLIs and services should
be installed, licensed, and authenticated separately unless their terms clearly
permit redistribution. Experimental adapters around separately installed tools
must be opt-in and identified as unsupported integration paths.

Network destinations, credential ownership, and relevant provider data
retention behavior should be visible to the operator. Do not claim privacy,
zero-data-retention, or compliance properties that are not guaranteed by the
selected provider and account contract. These dependency rules do not change
Gromozeka's own license: commercial use still requires the permission described
in `LICENSE`.

Standalone Server and Worker archives are self-contained. Release builds
download pinned official Temurin JRE and Node.js archives, verify their SHA-256
checksums, and preserve their legal notices inside the resulting packages. The
Server includes Java. The Worker includes Java, Node.js, and the pinned
Gromozeka Browser MCP package. Installed applications never select a system
runtime or download executable code during first launch. Docker images follow
the same runtime boundary. Claude Code, GitHub Copilot CLI, and browser binaries
are never bundled.

## Diagnostic Logging

Persistent runtime logs are size-bounded and rotated. Set `GROMOZEKA_LOG_DIR`
to redirect the complete installation to one base directory; Worker logs stay
under its `workers` child directory. JVM launches can use
`-Dgromozeka.log.dir=/path` or `--gromozeka.log.dir=/path` instead. Standard
Spring Boot `LOGGING_FILE_PATH`, `-Dlogging.file.path=/path`, and
`--logging.file.path=/path` remain exact per-process directory overrides.
Desktop client verbosity can be changed with `GROMOZEKA_LOG_LEVEL` or
`-Dgromozeka.log.level`; production defaults to `INFO` and development to
`DEBUG`.

Android and iOS clients and Mobile Workers keep approximately 3 MB of
diagnostic logs inside their application sandbox. Browser clients log only to
the browser console. Diagnostic logs must not include conversation text,
credentials, raw authorization headers, or exact device locations.

Markdown preparation has a presentation-only recovery boundary. Recoverable parser
and syntax-highlighter failures, including invalid AST or highlight offsets, fall
back to the original plain text. No stored messages or provider payloads are
rewritten. Highlighter spans are validated as a complete set before reaching
Compose; invalid ranges are rejected, not clamped. Each highlight job owns a fresh
builder and is keyed by source, language and theme, so cancelled/stale jobs cannot
replace newer text. Diagnostics retain stack locations and failure stage/length,
but omit exception messages that may contain source excerpts. Cancellation and
fatal errors still propagate; there is no blanket catch around composable calls.

## Runtime Language

- A **Project** is a logical working context.
- A **Conversation** belongs to a Project, is not bound to a Workspace, and has
  an explicit set of connected User and Agent participants. Project membership
  makes a User eligible to join; a connected User participant is required to
  access that Conversation.
- An **Agent** is a server-managed model, prompt, and behavior configuration. It
  is not an executor.
  Its typed [tool access policy](agent-tool-access.md) is independent of preloading
  and applies to ordinary tools and supported provider-native capabilities.
- A **Worker** is a named execution process. The Server is not a Worker.
- Workers have one resource model. Platform, advertised capabilities, ownership,
  and optional user-context binding are independent properties. A user-bound
  Worker can both report context and execute supported operations. Context
  ingestion requires a binding established during approved registration, not a
  particular platform or Worker kind.
- A **Workspace** is a logical Project resource. The only current kind is a
  filesystem tree.
- A **Workspace Mount** records that one Worker sees one Workspace at a
  Worker-local root path.

Worker-scoped operations select an exact Worker. Workspace-scoped operations,
including shell, filesystem, and Git tools, select an exact Workspace Mount.
The Server does not inspect a Worker's filesystem, guess a target, or reassign a
call. It may redeliver the same persisted request ID, never automatically repeat
an action with an uncertain outcome. See [Worker request delivery](worker-request-delivery.md).

Conversation turns and memory pipelines always run on the Server. A Worker can
execute configured tools and finite AI request-response operations, but it does
not own conversation or memory orchestration.

Posting a User message and explicitly invoking an Agent are separate operations.
The Server selects a Conversation's configured automatic responders when accepting
a User post, persists the message once, and runs those Agents sequentially through
the serialized Conversation runtime. Without automatic responders, posting only
appends the message. An explicit Agent invocation (including a UI `@mention`)
starts only that connected Agent, overriding automatic responders. Agent-authored
messages do not trigger automatic replies.

Creating a Conversation or changing its participants to exactly one User and one
Agent enables that Agent's automatic replies. Manual changes persist until an
actual participant-set change; adding participants preserves existing choices,
and disconnecting an Agent removes it from the automatic responders.

Every AI connection has an exact execution target: the Server or one named
Worker. Finite LLM calls, embeddings, speech transcription, and speech synthesis
use that target. Realtime and long-lived streaming AI sessions are Server-only.
Claude Code is the exception to general target selection: its connection always
targets a Worker where Claude Code is separately installed and authenticated.
GitHub Copilot can target the Server or one exact Worker. Gromozeka bundles the
MIT-licensed Java SDK, but the operator installs and licenses Copilot CLI
separately on the selected target. Server-targeted connections can use either
that Server's CLI login or an encrypted per-user GitHub token. Worker-targeted
connections use only that Worker's local CLI login; user tokens are never sent
to Workers. A connection never falls back between auth modes, execution targets,
Workers, or models.
A known offline target can receive a queued finite request within its delivery
TTL. Missing or incompatible targets fail explicitly; Gromozeka does not fall
back to another Worker or to the Server. Live audio stream operations still
require an online target and retain process-local identity checks.

Each Worker registration advertises a stable environment profile collected at
startup. The execution topology uses that profile without changing on every
heartbeat. `grz_get_worker_environment` recollects the complete profile and
volatile capacity, process, executable, and project-mount data on the selected
Worker when current facts are needed.

## Runtime Persistence

PostgreSQL stores the scheduling state, tool executions, memory operations,
commands, monitors, and monitor delivery state in separate JSONB columns.
Runtime transitions lock one conversation row and read and update only the
components they use. Unchanged operations do not rewrite the row.

Durable replay events and diagnostic traces occupy separate append-only rows,
retaining the latest 10,000 events and 2,000 traces per conversation. A transition
commits its state, counters, new journal entries, and scheduling notification
atomically. Existing cursors and payloads survive the storage migration.
Ordinary scheduling and command inventory reads never load these journals.
The UI snapshot reads its state and latest 200 traces from one consistent
PostgreSQL snapshot; targeted Telegram and history lookups select event metadata
or a single matching event.

Runtime lookups by message ID and replay-existence checks read only the current
thread's matching message or link. They must not load the full archive and filter
it in application code. The point reader returns the complete persisted message,
including provider metadata and current author projection, not the bounded UI
preview. Append membership checks use the thread-message repository, and append
positions use a database `MAX` aggregate.

Conversation history is an unbounded archive, while one normal model/compaction read is
a bounded effective window. A repeatable-read transaction starts at the latest full
checkpoint at or before its captured end (inclusive), or at position zero when no full
checkpoint exists. It loads compact ordered headers for that window, applies selective
coverage, and hydrates only selected bodies in bounded batches. Raw archive traversal is
available only as ordered pages; point reads handle exact messages. There is no public
thread-message repository operation that materializes every message body or link at once.

V81 introduced generated context metadata. V99 adds full-checkpoint continuation state:
the latest candidate for every user-instruction ID and the exact preceding human-message
timestamp. New full checkpoints capture that state; the migration reconstructs it in
pages and rewrites compact headers. Sticky-instruction and temporal enrichment can
therefore begin at the checkpoint without reopening older windows.

API and native-CLI turns, external-channel generation, isolated snapshots, proactive and
blocking compaction all use the same effective-window boundary. Explicit edit/delete
operations read active headers plus requested bodies and copy unchanged branch rows in
SQL. Fork is the intentional archive-wide operation, but traverses bodies in pages and
keeps only ID/artifact remapping metadata between pages.

An opaque checkpoint is replayed only when every recorded provider-scope component is
compatible; new checkpoints record provider, connection, model configuration and model.
Otherwise its provider-only payload is skipped rather than recovering an older archive
window; portable tail messages remain, and an incompatible provider-managed tool
call/result pair is removed atomically. A future model-compatibility policy may improve
degraded cross-model context, but ordinary turns must remain bounded.

PostgreSQL can reject escaped Unicode such as NUL while inspecting otherwise valid
stored JSON. V81 represents only this `22P05` case as absent derived metadata; readers
derive exact metadata from that individual body using the existing Kotlin serializer.
Mode resolution normally uses body-free instruction and author metadata, while only
these exceptional rows are hydrated; agent-authored instructions cannot override the
user's mode. The fallback never substitutes guessed metadata, rewrites payload strings
or suppresses other SQL/JSON failures. Derived metadata cannot be edited independently
of its message.

`PostgresRuntimeMessageReadTest` checks thread isolation, bounded rows/body reads,
full-message preservation and SQL aggregation against disposable PostgreSQL. Its
normal long-history fixture contains 256 messages including a compaction result.
For local measurements, `GROMOZEKA_HISTORY_BENCHMARK=true` expands it to 25,720
synthetic messages (roughly 250 MiB of JSON); give `:infrastructure-db:jvmTest` a
2 GiB heap via a local Gradle init script. Test-only code may assemble the raw archive
from pages for comparison with point and effective-window reads. It prints warmed median
timings and asserts read counts rather than machine-dependent timing thresholds. It does
not call a model or measure deployed turn latency.

Run the storage and migration checks against the checkout's PostgreSQL slot:

```bash
GROMOZEKA_POSTGRES_RUNTIME_TEST=true \
GROMOZEKA_POSTGRES_URL=jdbc:postgresql://localhost:<slot-postgres-port>/gromozeka \
./gradlew :infrastructure-db:jvmTest \
  --tests '*PostgresConversationRuntimeCoordinatorTest' \
  --tests '*CompactionCoverageMigrationTest' -q
```

## Development Slots

The Server maintains a personal per-user catalog of warmed development checkouts.
A Slot references an existing Workspace/Mount; preparation, full cloning, copying
and Git operations remain explicit agent work through ordinary tools. Registering
or retiring a Slot never creates or deletes a directory. Slot numbers are stable,
Runtime-wide and never reused; UUIDs remain internal identities.

A SlotLease belongs to a Conversation, not its Agent or internal history Thread.
One Conversation can hold several slots. History compaction/version changes keep
leases; forks do not inherit them. The existing Restart button creates a new
Conversation and is intentionally unchanged: the new conversation has no lease,
and the original occupation remains visible for explicit return or reclaim.
Closing a tab does not implicitly free its slots.

The initial modes are READ and WRITE: readers may coexist with one writer, without
snapshot guarantees. All acquisitions create durable SlotRequests and return
acceptance immediately, even for a free slot. The database-backed processor grants
access and writes a notification in the same short transaction. Notifications use
the existing durable Conversation runtime and safe delivery points, without shell
wait commands or model polling. Pending requests survive history changes; deletion
or loss of requester/Conversation/Agent eligibility rejects pending requests.
Already granted leases require explicit return rather than timeout-based
reclamation. The slot queue is separate from resource-heavy command admission.

`grz_slot_acquire` requires `access`; `slot_number` is optional. When present it is
an exact target, never a hint or fallback. When omitted, Runtime chooses the
lowest-numbered eligible registered slot in the original project/personal catalog.
Acquire always means a **new occupation**: automatic selection excludes every slot
already held by this Conversation (no implicit reuse or READ-to-WRITE upgrade),
and its other pending exact targets. Separate fresh requests may obtain several
slots; a replay with the same request key returns the original request/lease.

Automatic requests remain unbound until granting, even with an empty catalog.
They do not reserve a guessed number or mount. Existing workspace, Worker and
project access checks define eligibility; no extra online/capability filters are
introduced. Lost candidate eligibility or retirement removes only that candidate;
newly registered/permitted candidates are reconsidered on subsequent sweeps.
An exact request whose target loses eligibility is rejected as before.

One short transaction serializes mutations per personal catalog, including exact
acquire, return, reclaim and registration. Within a validated sweep requests are
ordered by `(requestedAt, id)`. An older request that cannot be granted fences its
eligible candidate slots for the rest of that sweep; younger requests may still
use unrelated candidates. This retains per-slot FIFO, including readers waiting
behind a blocked writer, without global head-of-line blocking. For example, an
older exact wait on occupied slot 1 does not prevent a younger automatic request
from using free slot 2. No lease affinity/retention or load-balancing policy is
implied. Eligibility is observed outside the lock; candidate selection, lease,
request state and durable notification commit together inside it.

`SlotRequest.slotNumber` is the immutable requested selector (`null` for automatic);
`grantedSlotNumber` and `leaseId` describe the eventual occupation. Cancellation
returns a granted request unchanged if granting won, never an implicit release.
The notification includes the actual number, lease ID and exact WorkspaceMount.
Catalog/state payloads keep `slots` and add `automaticRequests` plus their readable
Conversation titles, so an unbound wait remains visible and cancellable after
history replacement or Server restart. Migration V71 preserves old exact requests
while adding nullable targets and the indexed personal queue.

Before each Conversation model request, an active lease also makes the current
Server `grz_slot_release` contract available when the Agent's tool access policy
allows it. This is independent of discovery messages retained in history, so
compaction cannot strand an occupation merely by dropping discovery. Other slot
tools remain on-demand; explicit name/revision restrictions are not bypassed.

Command origin is selected automatically from its exact WorkspaceMount and the
calling Conversation's lease before Worker dispatch. The immutable slot/lease
marker is also stored with delayed Worker requests, shown in command results and
completion notifications, and retained after release. Workers inject
`GRZ_SLOT`, `GRZ_SLOT_ID` and `GRZ_SLOT_LEASE_ID` per child process. Server and
Workers are updated together; slot support is not negotiated through tool
contracts. Software chooses how to use the number for
ports/names; it is neither a port allocator nor a per-process unique identifier.
Existing checkout-specific `.env` development-port settings are not rewritten.

`grz_slot_release` identifies an exact lease. Best-effort read-only Git/activity
observations either allow ordinary return or retain the lease and issue a
15-minute confirmation token stored with it. Echoing that token releases as-is;
there is no force flag, byte-level snapshot requirement, automatic Git repair,
process termination or mandatory drain. Expiring a confirmation does not expire
the lease. Consumed receipts are safe to repeat and cannot release a successor.
Unreachable Workers and unavailable inspections are unknown, not clean.

The conversation toolbar opens the Slots inventory and distinguishes occupied
numbers from pending requests, including unbound automatic waits. The inventory
shows locations, occupants and request times; automatic waits show no invented
slot number or location and use the same explicit cancellation operation. Exceptional reclaim can be requested by a tool, but only the
separate authenticated native-client confirmation operation completes it. The
confirmation is for one lease; the former Conversation is notified and its files
and processes are untouched. The model-facing tool has no approval boolean.

A narrower opt-in `SlotClaudeCodeSmokeTest` exercises actual Haiku through the
production Claude Code CLI backend, current `SlotToolContributor` schemas/callbacks,
`SlotApplicationService`, `SlotRequestEnricher` and the real in-memory Conversation
coordinator. It checks omitted-number acceptance, committed concrete grant/mount,
and a policy-scoped versioned release after dropping **all** previous model history
and tool discovery. Model text is not evidence: assertions inspect real callback
results, registry transitions and the coordinator's event. Three bounded model
steps are used; no answer wording/intelligence benchmark or fixture-level retries.
Exact-number semantics and broader denied-policy cases remain deterministic tests.

Run only in the allocated verification window, with an already installed and
authorized Claude Code CLI (`GROMOZEKA_CLAUDE_EXECUTABLE` may select an existing
executable path; no install/auth/configuration changes are made):

```sh
GROMOZEKA_SLOT_CLAUDE_SMOKE=true ./gradlew --no-parallel --max-workers=1 \
  :server:test --tests 'com.gromozeka.server.SlotClaudeCodeSmokeTest'
```

This test needs no dev Server, Worker process, HTTP listener or PostgreSQL. It
creates only a tiny private Spring bean context for the CLI executor/backend,
temporary empty workspace and in-memory synthetic identities/catalogs. It does
not read/write the global AI catalog or contact real slot conversations. Only the
fixture's CLI processes are closed, including on failure/timeout. Native CLI
session persistence is explicitly disabled so hidden provider history cannot make
the release assertion pass. The CLI uses normal local authentication, safe mode,
no native tools and no settings sources; credentials are not copied or printed.
The fixture does **not** prove Worker RPC, actual filesystem inspection, Postgres
persistence, ConversationEngine scheduling or the compaction algorithm itself.
Use the separate storage tests and existing end-to-end fixture for those layers.

The opt-in `SlotLiveFlowTest` exercises actual OpenAI Subscription inference and
a separately managed real Worker, not cassette replay. It requires explicit
`GROMOZEKA_SLOT_LIVE_TEST=true`, a fresh `slot_live_*` PostgreSQL schema, an unused
fixture-state directory, the built Wasm web root, the assigned development port,
and an explicitly selected Codex auth file. The original auth file is never
modified. Public `ready.json` stages and a private `worker.yaml` coordinate the
fixture; use the generated configuration/home only for its temporary Worker.
The UI check uses the fixture's synthetic account and requires the native reclaim
confirmation. `GROMOZEKA_SLOT_LIVE_SKIP_HELD_PAUSE=true` skips only the intermediate
visual pause, not the final confirmation or backend assertions. The fixture drops
its own database schema and credentials; stop its separately managed Worker too.
Never point this test at an existing account/schema or publish raw fixture logs.

## Experimental Cross-Conversation Collaboration

Enable only on an isolated Server with `GROMOZEKA_COLLABORATION_ENABLED=true`.
The default is off. Open two conversations in one project with identical tool
access policies and name them. Agents may use different AI connections, providers,
models and preloaded tool lists; each session uses its own configured runtime.
`grz_agent_sessions` discovers eligible endpoints. `grz_agent_send` requires an
explicit `mode` (there is no default):

- `context_only` adds the message to the recipient thread without activating the
  agent or scheduling an LLM turn. Processing is not guaranteed.
- `activate` queues a turn for the addressed agent without creating an obligation
  to reply to the sender.
- `request` queues work and creates an obligation completed by `grz_agent_reply`.

Every send returns `message_id` and `status=queued`; only `request` also returns
`request_id`. Queued does not mean delivered or completed. Request results are
queued automatically. Delivery stays behind existing work and revalidates access
before execution. User Stop/Interrupt blocks undelivered activations even when no
request or foreground task exists; a racing submit is rejected by invocation-time
validation. Already queued work follows the ordinary Runtime pause/stop controls.
Retries of the same tool call preserve
one delivery; changing the mode with the same identity is an explicit conflict.
Only the unified send tool is registered; removed send-tool names have no aliases.
Discovery returns a display-only `title` (`New conversation` for blank stored titles),
`stored_title`, and `title_is_fallback`. The fallback corresponds to the UI's
`common.newConversation` label; tools use its stable English form. `agent_name`
remains the separate agent-definition name. Reads never rename stored conversations.
Runtime displays the requests, waits, and stored results. No UI tab is required
for server-side delivery. User input and safe-point steering remain available.

Text-only completion with open collaboration obligations is retained as a draft
and passed through a separate, tool-free check on the selected provider. The
check chooses human text, request dispositions and CONTINUE/ASK_USER/WAIT/COMPLETE.
It has one format correction at most. Runtime validates request IDs and wait
handles, preserves native generated content for provider replay, and records
actual delivery in a durable outbox. A stale decision cannot commit over queued
safe-point input. Failed or interrupted reviews retain their draft; they do not
silently publish it or rerun the original model call.

Delivery addresses are `AgentAddress(conversationId, agentId)`: requests, replies,
waits, read-only inheritance and cycle detection survive history-version changes
inside the same conversation. `AgentContextRef` retains the originally captured
`threadId` in requests and outbox records as provenance; delivery never rewrites it.
A new conversation does not inherit obligations, and another agent cannot complete
them. Stop/cancellation still closes requests and prevents late completion. Source
tool contexts and newly captured peer snapshots must be current when selected;
response-review drafts remain bound to their exact history version at commit.

This first iteration deliberately rejects cross-project communication and mismatched
tool access policies. Telegram and other externally bound
conversations keep their ordinary turn lifecycle: no collaboration prompt or response
review, and collaboration tools are hidden from both the catalog and tool discovery.
Direct collaboration calls from those channels remain rejected.
Completed peer results are not human TTS. Read-only constraints are copied into
requested turns, obligation-free activations, and returned results. The trusted
originating message ID in tool context propagates those constraints through further
sends, even when no parent request remains open. Ordinary tool execution still uses the
existing approval/policy mechanisms; peer messages never grant user permission.
The experiment does not enable external protocols, create agents, or move
workspace files between sessions. Do not enable it in production yet.

### Read-only A2A session inspection

`grz_agent_sessions` returns `{sessions:[...],next_cursor:string|null}` with
optional conversation/agent selectors, `details`, saved-open-tab filtering, title
search (literal or RE2), strict last-message time bounds, and keyset pagination.
`limit` defaults to 50 and is capped at 200; filters apply before pagination.
`open_only` defaults to true; explicitly set false to inspect a closed tab. Open
rows include the zero-based `tab_index` from the user's complete saved layout;
closed rows use null. `grz_conversation_tab_move` is an on-demand tool which moves
one eligible open Conversation to a zero-based index without selecting, opening,
closing, waking or activating it. Inspect the latest indices before moving.
`agent_id` requires `conversation_id`, and `details=true` requires both IDs.
Missing conversation IDs, unmatched agents, ineligible and current-conversation
selections return an empty page. An explicit selector never bypasses authorization.
The project/user/tool-policy checks and exclusion of external channels are unchanged.

Each row adds `thread_id` and a compact `runtime` object. Foreground facts describe
**the conversation**, not the selected model's thoughts: `foreground_state` is
`ACTIVE`, `QUEUED`, `IDLE`, or the recorded non-running control (`PAUSED`,
`PAUSE_REQUESTED`, `STOPPING`, `INTERRUPTING`). `active_task_kind` is a diagnostic
payload class name; task bodies/arguments and other agents' identities are omitted.
Queue count, continuation presence, active insertion count and last event sequence
come from the same scheduling read. `IDLE` only means no observed scheduled foreground
work: it does not prove success, liveness, or absence of background commands/monitors.

`last_completion` is the last recorded terminal fact for agent work in the
conversation, not necessarily for the selected agent or the currently active turn.
It survives newer work and passive context delivery. Its status is `COMPLETED`,
`FAILED`, `STOPPED`, `INTERRUPTED`, `CANCELLED`, or `UNKNOWN`, with turn/task IDs,
completion time, a structured reason and summary, a bounded `error_type` and its
truncation flag, `outcome_unknown`, and `problem_count`. Raw exception bodies,
stack traces, model input and command output are not exposed. A completed turn can
still have tool problems; these do not classify the entire turn as failed.

The completion fact is persisted by the same scheduling transitions as the task
termination. Historical records without this fact remain null/unknown; neither
IDLE nor old completion timestamps are used to invent an outcome. Existing
requests, deliveries and history are retained without data rewrites or tool aliases.
A failed/unknown outcome is not permission to replay effects or override a human
pause/stop; inspection never schedules recovery itself.

`agent_requests` describes open obligations for the authenticated user and selected
agent in the conversation, across history versions: incoming/outgoing counts and incoming `WAITING_USER` /
`WAITING_RESULT` counts. These are independent of foreground activity; an open outgoing
request does not imply that its sender is blocked. The existing repository read is
bounded to 128 conversation requests; `possibly_truncated` makes that boundary explicit
and counts describe observed rows, not a guaranteed total. Details add at most 16
request IDs/directions/states/update times and 16 explicit `wait_for` IDs per request,
with truncation flags. Request bodies, results and peer identities are never included.

`read_at` is the time the Server finished these reads, not a sensor measurement or
worker heartbeat. `state_updated_at` is the stored execution-state update time;
null `control_state` / `state_updated_at` explicitly means no stored execution state.
`source=stored_runtime` and `consistency=best_effort` are deliberate: scheduling and
obligations are separate reads, may change concurrently and can be stale after a
failure. No liveness/stuck/intent inference is made from elapsed time. A runtime read
failure fails the tool with a content-free error rather than manufacturing an idle
state; cancellation propagates. Inspection performs
no model call, peer delivery, history load/write, pause/resume or invalidation.

Other peer-read services can use
`AgentCollaborationService.resolveEligibleTarget(source, actor, targetConversationId, targetAgentId = null)`.
The result contains the checked `endpoint`, `conversation` and `agent`; it shares
`send`'s agent selection and the existing `authorize`/`sameBoundary` policy, with no
history/runtime reads or scheduling. Obtain the authenticated source/actor through
`source(context)`. The result is checked at resolution time, not a durable permission
or an atomic snapshot: later work must handle changes to that identity/branch.

Focused checks (run only in an approved verification window; each task reruns):

```bash
./gradlew :application:jvmTest --rerun --tests '*AgentCollaborationServiceTest' --tests '*AgentSessionRuntimeProjectionTest'
./gradlew :server:test --rerun --tests '*AgentSessionInspectionToolTest'
```

`AgentSessionsClaudeCodeSmokeTest` is an opt-in, self-contained protocol check using
existing Claude Code authorization and Haiku. It constructs only the production CLI
executor/backend beans, not a Server, Worker or database. Temporary CLI working files
and owned processes are cleaned on exit; stateless calls do not persist native sessions.
All conversation, agent, actor, project and tool-registry identities are synthetic.

```bash
GROMOZEKA_AGENT_SESSIONS_CLAUDE_SMOKE=true ./gradlew :server:test --rerun --tests '*AgentSessionsClaudeCodeSmokeTest'
```

Apply the verification window's normal JVM/resource limits to these commands.
The model sees the current catalog schema (including a synthetic versioned name),
calls the list, uses its actual result to request selected details, then consumes
that actual tool result. Calls execute the real callback/service/projection for a
paused B with queued work and an explicit result wait. Assertions compare B's complete
in-memory Runtime snapshot/event sequence, requests and outbox, reject history access
and wake signals, and count model invocations (A only, none for B). A fail-fast repository
rejects all writes/delivery/checker operations. Prose is not evidence of side effects.
This checks the model protocol and application read path, **not** Worker RPC, PostgreSQL,
ConversationEngine dispatch or crash recovery. Idle/active/control variants, bounds,
authorization exclusions and stale timestamps are covered by the deterministic tests.

## Conversation Side Panel

The entire side panel uses one selection contract for the built-in sections
(Runtime, Tasks, Slots, Pins, Settings, and the other sections) and Visual tabs.
Visibility and the selected tab are client-local, in-memory state keyed by
`Conversation.Id` and the effective compact/wide layout. They are not synced to
other clients or persisted across client restarts. Switching conversations or
layouts restores that entry rather than carrying over the previous panel.

A new wide-layout entry starts open on Runtime; a compact entry starts closed on
Runtime. Both use the existing `isCompactLayout` decision, including narrow desktop
windows. Application settings outside a conversation have separate state. Visual
snapshots, additions, and data updates never open or select the panel. Removing a
selected Visual resets only the affected conversation/layout selections to Runtime
without changing visibility. Visual drafts and highlights remain independent of
panel navigation and survive hiding or layout changes.

## Conversation Pins

Pins are independent literal text owned by a **Conversation**, not by an agent,
internal history thread or source message. Open the Pins panel from the conversation
toolbar to add arbitrary text, or select one message and choose Pin message to
prepare an editable snapshot of its full user text or assistant final text. This
never copies thinking, tool payloads, native checkpoints or speech-only fields.
Only text is editable; source references are inert provenance, not live links.
Changing/deleting the source does not change a pin. Pins are not Visual documents.

The native panel is closed by default, a right-side panel on desktop and full-screen
on compact clients. External pin changes do not open it. Drafts are retained per
Conversation across closing, reopening and tab changes. Observations refresh on
reopen and through declarative state invalidation/reconnect; a read failure is not
an empty catalog. Editing uses the observed revision; a conflict keeps the draft
and requires an explicit reload or decision, not an automatic write retry.

### Requests and lifecycle

One fresh ordered catalog read adds one final application system-prefix block per
Conversation-bound model request, after normal/read-only enrichers. This includes
ordinary calls and tool continuations, isolated context queries, response review,
suggested replies, model-based squash, and conversation-owned memory stages/retries.
An already captured in-flight request is not changed. Native compaction/clean retries
inside that backend call inherit its captured prefix; provider protocol suffixes
remain in their original positions. Empty pins leave the previous prefix unchanged;
read failures fail explicitly. No pin IDs, timestamps, revisions or source metadata
are put in this block.

Ownership is explicit, not guessed from usage attribution. Standalone clipboard/text
transforms, live interpreter/audio, embeddings, shared cached capability/skill analysis
and memory work without a Conversation owner do not acquire an active tab's pins.
Pin CRUD does not call a model, write history, enqueue work, unpause, wake or interrupt
a target. It only changes the catalog and publishes successful state invalidation.

Compaction and internal thread changes preserve the Conversation's pins. Fork copies
an ordered independent catalog with new pin IDs/revision 1. UI Restart retains its
previous semantics: a new empty Conversation with the **current default agent**,
copying only the pins rather than the old agent/history. It uses the separate
`create_conversation_with_copied_pins` RPC; an older Server must fail, never silently
fall back to ordinary create without pins. Copy/transport failures are content-free.
An uncertain Restart outcome asks the user to check the conversation list before a
manual retry; it does not promise that no new Conversation was created.

`ConversationRepository.createWithCopiedPins` commits the new Conversation,
participants and pin catalog in one SQL transaction. All pin mutations/copies lock
the owner Conversation row. This is **not** a new all-or-nothing guarantee for the
rest of the pre-existing fork/history/artifact-file pipeline.

Fork keeps independent message and artifact identities, including archived compaction
sources. It allocates the ID map in a first paged pass and copies message bodies in a
second paged pass; message inserts, artifact metadata cloning, artifact commitment and
thread links use bounded database batches rather than one transaction per item. Managed files are
copied byte-for-byte to new files; the existing digest and searchable text are reused,
without sharing file ownership or downloading external artifacts. Copy failure or cancellation
cleans up the attempt's drafts; committed artifacts are never removed as speculative cleanup.
This does not make the whole multi-stage fork atomic. `PostgresConversationForkTest` exercises
8,000 messages and 3,500 files against isolated PostgreSQL and records elapsed time and JDBC
execution/commit counts; `LocalArtifactContentStoreTest` checks independent files on Linux
and Windows. Neither test forks real user conversations.

### CRUD, limits and authorization

`ConversationPinService` is the actorless client facade. The Server application
service takes the trusted authenticated actor separately. Human UI list/get/state
subscription require project READ and participation; mutations require WRITE and
participation, without substituting an agent tool policy or requiring AI access.

The five Server tools are `grz_conversation_pin_list`, `_get`, `_create`, `_update`
and `_delete`. Omitted `conversation_id` selects the current Conversation; explicit
null/empty/invalid values do not. List returns ordered metadata and previews up to
256 UTF-16 units, default 50/max 100 per page, with a target-bound best-effort cursor.
Get returns full text. Create takes text, not an ID, source lookup or model-chosen
idempotency key. Update/delete require a positive last-observed `expected_revision`.

Tools additionally use the shared `ConversationAgentAccessService`: active AI-enabled
actor, participation, WRITE even for reads, current source branch, same project and
matching tool policies of **all** attached target agents, including self. Empty,
missing or mixed agent sets fail closed; external-channel conversations are excluded.
There is no AI-connection equality restriction or dependency on collaboration.enabled.
Eligibility is rechecked immediately before CRUD, not cached as a durable permit or
claimed to be an atomic distributed permission snapshot. Existing agent-scoped
collaboration selection/no-self rules remain unchanged.

Shared engineering limits are 32,000 UTF-16 units per nonblank pin, 100 pins and
128,000 units of total text per Conversation. Literal whitespace and valid Unicode
are preserved without trim, truncation or normalization; malformed UTF-16 is rejected
before hashing/storage, including internal creation keys and provenance strings.
Limits are not a token meter and do not override backend SQL text restrictions.
Only text changes on update. A current-revision same-text update is a no-op; even a
same-text stale update conflicts. Error categories are fixed/content-free and
cancellation propagates; pin text is not a permission grant.

Optional internal create keys (maximum 512 units) have durable receipts scoped by
actor and target. The UI keeps one generated key per draft across explicit retries;
tools derive it from trusted source/actor/tool-call identity. Same-key different
payload conflicts. Replay returns the current live pin; replay after deletion fails
without resurrecting it. Receipts are not copied by fork. State invalidation follows
successful committed changes only, not conflict, failed copy, replay or no-op.

### Verification boundaries

Deterministic suites cover shared validation, application/model-request ownership,
authorization, actual callbacks against synthetic storage, transport codec/WS test
peers, panel state/Compose UI and Restart handling. Native prompt/cache tests use the
actual backend command construction with fake executors; they do not prove provider
cache hits. Memory matrix tests cover the bound runtime/retry seam and owner resolver,
not every full memory workflow end to end. Worker-only wiring is checked by its actual
component scan/import graph, not by adding speculative guards.

`PostgresConversationPinRepositoryTest` is opt-in. With
`GROMOZEKA_POSTGRES_RUNTIME_TEST=true`, URL, USER and PASSWORD must all be explicitly
set (an empty password is allowed); without opt-in the assumption runs before any
connection. Run only against an owned disposable cluster/schema. It exercises
migration 71→72, exact text readback, receipts/CAS/limits, copy independence,
trigger-induced transaction rollback and bounded concurrent creates/copies. The
release workflow includes it using the job's disposable PostgreSQL container.

The separate optional `ConversationPinsClaudeCodeSmokeTest` requires
`GROMOZEKA_CONVERSATION_PINS_CLAUDE_SMOKE=true` and installed/authorized Claude Code.
Set `DISABLE_UPDATES=1` only for that test process. It uses synthetic IDs and an empty
temporary workspace: six Haiku protocol calls on A, real create/list/get/update/delete
callbacks and core application effects, a final tool-free response, and no calls on
paused B. Native sessions are not persisted and owned processes/files are closed on
exit. This is not deployed Server/Worker RPC, PostgreSQL or ConversationEngine
end-to-end coverage, and does not evaluate answer intelligence. Gradle `--offline`
does not make an explicitly enabled model smoke network-free. Never run it implicitly
alongside offline tests or retry it merely to obtain a different response/cache hit.

## Isolated Context Questions

`grz_agent_query_context(target_conversation_id, question, target_agent_id?)`
asks one question using an eligible peer's context view and selected model. The
agent selector is required when the target conversation has several agents.
It shares collaboration authorization and external-channel exclusion; it does
not create a collaboration request, wake the peer, resume its pause, drain its
queue, append target history or create a persistent child conversation.

The snapshot pins one history thread and a complete tool-call/result-group
prefix. It includes configured prompts, identity, cached tool/skill catalogs,
environment and read-only Runtime enrichments. Missing mandatory cached data or
an inconsistent cutoff is an operational failure, not a silently reduced
history-only view. In particular, a discarded checkpoint must not make otherwise
usable history look empty. Truly empty or wholly unfinished history can still
produce a normal answer that information is missing. Observations collected
during assembly are not a globally atomic distributed snapshot.

The invoker makes one application-level model call, with a temporary question at
the end, no tools or native capabilities, no automatic compaction and no model or
Worker fallback. Claude native
cache/resume/session persistence are disabled; OpenAI Subscription transport
state uses an independent namespace. Copilot is initially unsupported for this
strict zero-tool contract. A Worker target must advertise
`AI_ISOLATED_CONTEXT_QUERY`; the internal `isolated_context_query_v1` wire kind
also makes a legacy Worker reject the operation before model dispatch after a
reconnect. Ordinary Worker calls keep their existing wire shape.

The result contains the final answer and bounded snapshot provenance, not the
internal request or thinking blocks. Public failures use fixed
`CONTEXT_SNAPSHOT_UNAVAILABLE`, `CONTEXT_QUERY_UNSUPPORTED` or
`CONTEXT_QUERY_FAILED` categories without raw provider exception payloads.
Cancellation propagates. Preserving a base prompt/cache namespace does not
promise a provider cache hit; counters are measurements, not success criteria.

The opt-in direct-backend protocol smoke uses the installed Claude CLI and
existing authorization; it performs a real model call and needs network access
(`--offline` below applies only to Gradle). It does not boot a Server/Worker,
use real conversation IDs, install anything or change global configuration:

```bash
DISABLE_UPDATES=1 GROMOZEKA_RUN_CONTEXT_QUERY_CLAUDE_SMOKE=true \
GROMOZEKA_CONTEXT_QUERY_SMOKE_MODEL=haiku GROMOZEKA_CLAUDE_CODE_REAL=false \
GROMOZEKA_CLAUDE_COMPACTION_LIVE=false \
./gradlew --offline --no-daemon --no-configuration-cache --no-parallel --max-workers=1 \
  -Dorg.gradle.jvmargs='-Xmx3g -Xms256m -XX:MaxMetaspaceSize=768m' \
  -Pkotlin.compiler.execution.strategy=in-process \
  :infrastructure-ai:jvmTest --rerun --tests '*ClaudeCodeContextQueryRealTest'
```

It checks one executor command, a final response, no tool operations, forbidden
native-session repository access and isolation flags. It does not test answer
intelligence or guarantee cache reuse. Capture/invocation and stateless native
checkpoint reconstruction have linked offline producer/consumer regressions;
these are not a full Server/Worker RPC or persisted-fork end-to-end test.

## Tool Output Storage

Tool results retain their original bytes as managed Artifacts. Text responses are
stored as UTF-8; binary responses are never decoded before storage. The Server
sends a bounded text preview to the model only after strict UTF-8 decoding.
Invisible control characters such as NUL are displayed as literal `\u0000`;
invalid UTF-8 produces an explicit unavailable-preview message. Valid UTF-8 alone
does not prove that data is meaningful prose.

Conversation search indexes the complete decodable tool text, including content
past the preview limit. Existing textual tool results are backfilled by a data
migration. Image and PDF results keep their native provider representation.

`grz_save_tool_output` downloads an artifact into the selected Workspace Mount
in bounded chunks. `mode=original` preserves exact bytes. `mode=text` strictly
decodes `source_encoding` and writes UTF-8. Both modes validate the download before
publishing the destination; an existing file requires `overwrite=true`.
Artifact access is checked against its Conversation and the Worker's Project access.

A command result artifact identifies the returned byte range, not necessarily the
whole log. Commands retain the full merged stream in their Worker-local
`output_file`; the Server retains bounded terminal tails and delivered chunks.
These runtime tails use a base64 binary representation inside JSONB, including
NUL and invalid UTF-8. Migrations preserve existing stored text without resetting
the database; bytes already lost by older text decoding cannot be reconstructed.

`grz_send_command_input` writes bounded UTF-8 text to the stdin of a running
command, routed by its task ID to the owning Worker/mount. It adds no newline;
line-oriented programs require an explicit `\n`. `close_input=true` sends EOF
without cancelling the process. Success confirms pipe I/O, not processing by
the child. Failed or cancelled writes can have partial effects and are never
retried automatically. Input cannot reconnect after a Worker restart loses the
original pipe; a surviving command remains readable/cancellable but rejects stdin.
Writes are serialized independently of lifecycle control, so blocked stdin does
not prevent command cancellation. The tool never echoes input in its result.

### Native Visuals

`grz_visual` is a Server-native conversation tool with `reference`, `create`,
`list`, `get`, `update`, `highlight`, and `close` actions. `reference` is the authoritative
small markup vocabulary. Visuals are tabs beside Runtime in its existing side
panel, shared by conversation participants and rendered by common Compose code,
not HTML/WebView. KXML is pinned as a multiplatform dependency. Visual actions and
selects use the application's tonal `CompactButton`, text/number/textarea inputs
use `CompactTextField`, and spacing/control density come from `GromozekaTheme`.
They inherit theme shapes, typography and 40/48 dp compact/touch minimum heights;
markup does not introduce a separate design system. Explicit palette colors and
textarea row counts remain supported.

Document spacing is renderer-owned. Every standalone text block or native control
has the same exterior half-spacing h (currently 4 dp). The outer document wrapper
adds h vertically and h + 4 dp horizontally. Adjacent content blocks have 2h between
them; document edges have 2h vertically and 2h + 4 dp horizontally. Layout containers have zero
padding and zero gap, including nested divs and grid cells. Inline text fragments
share one rendered text block. Borders/backgrounds only paint and never change
spacing; adjacent framed cells may touch. Native control interiors and host chrome
keep their own component metrics. Markup has no padding/gap/margin controls. The
host does not add a second full content inset around the document.

The Server owns the accepted `{form, data}` snapshot. Input edits are local until
a button submits `{visual-id, event-id, button-id, state}`. Only submitted `form`
is accepted; incoming `data` is context for the handler, never a write-back.
Action receipts reserve an event before external effects and prevent duplicate
stdin/LLM delivery. Uncertain actions are not automatically replayed. LLM-handled
clicks are persisted as USER messages with typed `visual_interaction` content,
not JSON disguised as typed chat text. The event captures the Visual title,
button label/IDs, document revision and full submitted snapshot. Chat shows a
compact action card with expandable read-only event data. Opening details does
not re-submit a form; action messages cannot be edited as utterances. Provider
adapters render the event explicitly as a user-side UI action with its full
snapshot, escaping envelope delimiters. Script stdin keeps its ordinary JSON
contract. Application snapshots are not ingested as user-authored memory claims.
A form revision and the originating button event ID preserve whole-form write
intent through coalesced snapshots. Data-only updates never erase local drafts;
an explicit form replacement resets every field, even when saved values are
unchanged, and removes omitted members. Acknowledgements of a client's own click
do not undo typing performed after that click. Neutral,
noninteractive Material `BadgedBox`/`Badge` overlays mark each dirty Visual tab
and each changed input, textarea, select, checkbox or slider. The top-end dots
have no tooltip and stay inside their anchors without changing layout bounds.
Each field is compared independently with its accepted server value; the tab
shows the aggregate form state. Clicking does not clear indicators prematurely,
and reverting values clears them without submitting. Number editor drafts are
compared as numbers without conflating numeric and string select options.

`highlight` is a one-shot presentation command, not a state update. It targets up
to 16 currently rendered explicit element IDs, including containers and inline
text; a new set replaces the previous one and `[]` clears it. The Server validates
IDs against the current document and delivers a revision-bound directive to the
acting user's connected clients, without persistence or offline replay. Clients
keep the set locally across tab switches. Targets and the entire rectangular tab
(including its padding and close-button area) get a soft white glow and an 18 dp
arrow badge pointing into the target. Native controls and their glow share the
same Shape from the theme; both the shadow and its interior cutout use that shape.
The tab and plain containers keep their rectangular outline. A soft inset halo
also keeps the tab's top/bottom edges visible within the native tab row's clipping,
without adding layout padding or moving its selection indicator. No additional border,
background fill, text recoloring or animation is applied; ordinary component
borders and the selected-tab indicator stay unchanged. Clicking any target or tab
arrow clears the whole set on that client only, without activating a button or
link underneath, selecting/closing the tab, or submitting/resetting local drafts.
Duplicate directives are ignored, document replacement invalidates stale sets,
and client reload clears them. Neither snapshots, handler input, `get`, reminders,
nor dismissal acknowledgements carry highlight state. Dirty-form dots remain
separate noninteractive indicators.

Automatic Visual and command-state injection is disabled. The core conversation
engine does not read Visual storage, synthesize inventories, compare revisions, or
append unchanged/baseline markers before a model call. `include_state_in_context`
remains in the persisted Visual record for the later Runtime-based panel design,
but currently has no effect on model context. Button submissions still carry their
typed full snapshot, and `grz_visual get` remains the explicit way to inspect saved
document/state.

`RUNTIME` is a generic Harness-authored protocol role, not a Visual-specific
encoding. Runtime messages are persisted, selected, compacted, replayed to clients,
and projected into provider requests through the same ordinary history path as
user-side content. Provider adapters serialize their content as user-side model
input. The engine has no keyed Runtime revisions, replay boundary, generation
pruning, compact shell, or Runtime-specific sparse-body read. Ordinary history
preview limits still apply at the UI boundary. Runtime messages do not mark a
conversation unread and are excluded from user-authored memory claims.

Runtime JSON is trusted Harness input and may intentionally contain instructions
or permissions; its authority comes from Runtime authorship, not from treating the
JSON as inert text. Authenticated submission selects Runtime explicitly through
the message role; the Server normalizes its author to `Author.Runtime` while
retaining the authenticated user as the runtime-task actor. A future panel
implementation should publish state through normal Runtime messages rather than
adding Visual knowledge back to the engine. V95 only adds generic body-free context
metadata needed by the existing sparse history selection; it does not backfill
Runtime messages.

`create` requires both complete state sections, `form` and `data`. `update.state`
contains one or both complete sections: omitted roots remain unchanged, supplied
roots replace their entire previous objects. Members omitted inside a supplied
section disappear at every depth. An empty section clears it if schema and
bindings permit; an empty `update.state` object is rejected. The same rules
apply to handler output. The resulting full state is validated atomically before
publication. Send `document` only for structural/control/schema changes, not for
ordinary content updates. Model-facing create/update results contain compact
acknowledgements (ID, revisions, status, handler task and diagnostics), never HTML
or state. Only `get` returns the full document and saved state; `list` is compact.
Schema or rendering errors leave the last valid state intact. Runtime diagnostics
are shown in host-owned panel chrome outside the document and are available via
`get`; user markup cannot hide this footer.

An optional handler is an owned ordinary managed command on one explicit mount.
Its `CommandTask.visualId` records the role. A separate Worker reader consumes
its retained merged output with a byte cursor and bounded NDJSON framing; it is
not a command monitor. Gateway retries of output are idempotent by generation
and byte cursor. The command receives button JSON on stdin and emits complete
root-section updates,
flushing one JSON object per line. Commands never receive every keystroke.
Closing a visual, replacing its handler, or explicitly cancelling its command
cancels the old process. A conversation response interrupt cancels ordinary
commands but excludes Visual-owned handlers, even when no model turn is active.
Both the in-memory and PostgreSQL coordinators enforce this boundary; explicit
single-task cancellation and Worker shutdown still stop handlers.
Worker session changes stop the visual without restarting the handler. Temporary
gateway disconnects or Server restarts do not kill a handler in the same Worker
process; only a changed session or a terminal command proves it has stopped.
The panel may retain a stopped snapshot so the failure remains visible.

Handler command secret references use private environment substitution at launch;
markup and state references remain literal and are never expanded into UI data.
The protocol uses separate authenticated Worker operations for handler control
and output, with exact session/mount/conversation ownership checks. These
operations require matching Worker Gateway protocol versions.

For interactive preview, run the test Server and Worker under a separate process
supervisor, not as long-running managed commands of the authoring conversation:
interrupting that conversation legitimately cancels its ordinary command tasks.
On macOS, manually bootstrapped user `launchd` services can live outside the chat
without login-time autostart or automatic crash restart. Stop them explicitly
with `launchctl bootout gui/<uid>/<label>` when the preview is no longer needed.
Keep local preview credentials, service definitions and logs outside version control.

Command state synchronization retries temporary connection/database failures with
backoff. A permanent rejected write is exposed as `synchronization_error` in the
Worker-local result and logged; it stops write retries, preserves output files,
and never reruns the command. Cancellation reads remain independent. After fixing
the cause, Worker startup reconciles the saved process outcome with the Server.

## Computer Use

Computer Use is pixel-based control of one exact Worker's real interactive
desktop. Prefer Browser Use when DOM and accessibility state are available;
Computer Use is the intrusive fallback for native applications, remote desktop
content, OS dialogs, and other surfaces exposed only as pixels.

The model uses three synchronous tools:

1. `grz_computer_targets` lists displays on the selected Worker.
2. `grz_computer_observe` returns a PNG and a short opaque `observation_ref`
   for that screenshot's coordinate frame.
3. `grz_computer_act` applies one bounded ordered action list exactly once and
   returns a fresh screenshot.

Computer Use has no durable session or reconciliation state. Each request is a
plain Worker-targeted tool execution. A cryptographically random process-local
reference resolves to immutable coordinate geometry, expires after five
minutes, and is consumed by one action request. It is valid only for the exact
Worker process that captured it, but it does not claim that the visible desktop
has remained unchanged. Calls on the same display are serialized only while
they execute.

Desktop actions are never repeated or reassigned automatically. A Gateway
disconnect leaves execution running and its result is saved until Server
acknowledgement. A Worker process crash after execution starts but before the
result is saved produces `OUTCOME_UNKNOWN`; the model must observe again before
deciding what to do. Delivery TTL limits when an action may start, independently
of its execution timeout and the caller's wait. Cancelling the turn persists a
request-scoped cancellation, delivered on reconnect if necessary; the backend
checks it between actions and releases any pressed keys or mouse buttons in a
`finally` block. Cancellation and execution timeout can leave partial effects.

Screenshots are ordinary tool-result Artifacts. Only the three latest Computer
Use screenshots are materialized into an LLM request; older images remain
durable but become compact text placeholders in provider context. Clients
communicate only with the Server and never connect directly to a Worker.

The current JVM backend supports interactive macOS, Windows, and X11 sessions.
Headless and Wayland Workers omit the Computer Use tools. macOS Workers query
Screen Recording and Accessibility before advertising the tools and again
before each request. The standalone macOS LaunchAgent uses a stable native app
launcher installed and signed only once, so these permissions do not attach to
a versioned shell or JRE and survive Worker updates.
Computer Use intentionally controls the real pointer, keyboard, focus, and
clipboard; there is no separate ownership or takeover UI.

Desktop Clients do not bundle or manage a Worker. Client and Worker are separate
applications with independent release archives, configuration, and lifecycle.
Workers always connect through the standard Worker Gateway. On macOS, the
standalone Worker can use its per-user LaunchAgent and stable helper under
Application Support so Screen Recording, Accessibility, and microphone consent
survive Worker updates. The Windows standalone Worker also supports an automatic
LocalSystem service. In that mode, only the main process connects to the Gateway;
an internal helper controls the active console user's unlocked desktop over a
local named pipe. The helper uses that user's token and environment, receives no
Worker credential, and belongs to a kill-on-close Windows job. The pipe checks
both endpoint process IDs. The service's command/file tools retain LocalSystem
permissions. Helper generations are embedded in opaque display IDs, invalidating
observations across helper restarts and Windows logon changes without changing
the Worker protocol. A missing interactive desktop is a transient tool error,
not a reason to omit Computer Use from the service's advertised tool catalog.
The full-desktop `grz_capture_screenshot` tool uses that same helper in service
mode, capturing all monitors in the user session instead of the service desktop.
On ordinary Workers, screenshot capture requires Screen Recording on macOS but
does not require Accessibility permission or the COMPUTER_USE capability.
Lock screens, UAC secure desktops, and arbitrary RDP-session selection remain
unsupported. See the [Worker distribution guide](../deploy/distribution/WORKER_README.md)
for service installation, updates, permissions, and credential ownership.
Ordinary Windows launches still control their own interactive session directly. Browser Bridge
and Claude Code remain separately installed user tools.

Deployments may attach a human-facing interactive desktop to a Worker. When
configured, `grz_worker_interactive_access_get` returns a stable Server URL;
opening it checks the current Gromozeka session and Worker access before issuing
a short-lived, one-time handoff to the deployment's desktop transport. Transport
details such as Amazon DCV remain optional Server/deployment adapters rather
than part of the generic Worker protocol.

## Identity And Authentication

The Server owns user identity. One stable User can have multiple typed identities;
local login is optional, and password credentials are stored separately. The
`loginAllowed` and `aiAllowed` flags independently control sign-in and AI access.
An observed Telegram identity creates a User with both flags disabled and no
project grants. Observation does not authenticate that person, enable Telegram
sign-in, or automatically link them to a similarly named account. Future OAuth or
OIDC login must attach to the same User instead of creating a parallel account model.

One Server deployment is one isolated Gromozeka Runtime. A Runtime can contain
multiple Users, Projects, and Workers, but it does not contain several pooled
customer organizations. A future managed control plane may provision several
Runtimes for one account or organization; each Runtime still owns its own
database, queues, secrets, users, and workers. On-premises installations use
the same Runtime shape without the managed control plane.

Public registration is closed. An empty Server prints a one-time first-owner
bootstrap token to its log. Clients use that token once to create the first
User, after which ordinary login issues an opaque, revocable Server session.
Only a hash of each session token is persisted. Local passwords are stored as
Argon2id hashes, and repeated failed logins are rate-limited.

Browser clients use an HttpOnly, SameSite session cookie. Secure cookies are
enabled by default when the Server listens on a non-loopback address and can be
overridden explicitly with `GROMOZEKA_AUTH_SECURE_COOKIE=true|false`.

Runtime Owners can inspect an append-only audit trail of successful identity
and access changes. Audit events contain typed actor, target, project, and
non-secret change metadata. They never contain passwords, raw access or
enrollment tokens, prompts, tool payloads, or conversation content. Login
attempts and ordinary activity remain operational logs rather than durable
security-audit events.

## Memory Banks

A `MemoryNamespace` is an internal memory-bank boundary. Tools do not accept a
raw namespace. Conversations use their bound Project bank, `project:<project-id>`.
`global` is reserved for explicit tests and benchmarks, not a production fallback.

### Manual semantic memory

`memory_entity_create`, `memory_entity_rename`, `memory_entity_get`, and
`memory_entity_search` use the same project bank from a conversation or from
`/mcp`. Direct MCP clients select an authorized project with `_grz.project_id`;
managed command scripts use their bound project. The server checks project
`READ` for lookups and `WRITE` for mutations. Publication identity comes from
trusted runtime context, not tool arguments.

Deleting a project does not delete its semantic memory bank. The bank stays in
PostgreSQL, but project memory tools can no longer access it. A new project with
the same name does not inherit the bank.

These tools do not run an AI pipeline and do not depend on automatic remember
or recall. Reads return the bank `revision`; pass it to another read to reuse
that snapshot. Reads can instead take `known_at`, an instant with an explicit
UTC offset. It selects the last revision with a recording timestamp at or before
that instant. The server assigns this timestamp once in the write transaction;
it does not represent the database commit time. For equal timestamps, the
higher revision number wins. Use at most one selector. Revision `0` is the empty
bank, and an unknown positive revision is an error. Without either selector, a
new read uses the latest published revision.

A rename keeps the Entity ID, closes the previous name version, and publishes
the new version atomically. The old canonical name is not added as an alias. If
an existing alias becomes the canonical name, it is no longer listed as an
alias. Renaming to the current name does not publish a revision.

A current canonical name lookup key belongs to only one Entity in a bank.
Aliases can overlap across Entities. An Entity can have up to ten aliases,
not counting its canonical name. `memory_entity_search` matches an entire name
or alias. It does not match prefixes or substrings. It returns each matching
Entity's ID, canonical name, and match kind, with canonical matches first.
Use `memory_entity_get` at the same revision to read all aliases. If `has_more`
is true, not every exact match fit the requested limit or the result size.
Try a more specific name rather than assuming the first match is unique.

Name matching uses Unicode 17.0 default case folding and collapses Unicode
whitespace in lookup keys. It does not change stored display names. Invalid
UTF-16 is rejected before an Entity version is written. After deployment, a
change to the lookup-key rules requires rebuilding the stored keys.

`memory_assertion_record` stores an Assertion with an exact excerpt from an
immutable Source. Pass `source.content` (with an optional `locator` and
`observed_at`) or `source.id`. Use `anchor.quote` for a unique exact match, or
`anchor.start_offset` and `anchor.end_offset` for a half-open UTF-16 range. The
server does not rewrite the text, resolve named-secret references in these
arguments, or fetch or verify an external locator.

Pass `frame.id` to reuse immutable content, or pass `frame.definition` and
`frame.role_values` to create a Frame. The definition can be an existing `id`
or a new schema with `name`, `description`, and `roles` (role IDs mapped to
descriptions). `role_values` maps those role IDs to ordered lists. A string is
an existing Entity ID. Use `{"text":"localhost"}` for literal text or
`{"integer":8765}` for a signed 64-bit integer. Text keeps its original spelling
and is limited to 512 Unicode code points. At least one value in the Frame
must reference an Entity so the Assertion can be found by Entity. Reads return
role values in the same form.

The service publishes all new records in one bank revision. Two sources may
present the same Frame through separate Assertions; neither record is a
judgment that the content is true.

The bank checks for duplicates before publishing. An occupied canonical Entity
name, or an exact match for a new Source, FrameDefinition, or Frame, returns
`status: "duplicate"`, `record_type`, `existing_id`, and the current `revision`.
No part of the write is applied. For a new Source, the text, locator, and stored
observation time must all match. For a new FrameDefinition, the name,
description, and role descriptions must match. For a new Frame, the definition
ID and all typed role values in their original order must match. Use the
existing ID when you intend to reference one of these records.

Recording or revising also rejects an active Assertion with the same Source ID,
exact range, and Frame ID. A rejected revision does not close its target.
An inactive Assertion does not block a later recording of that passage.

For Assertion writes or semantic search, select an embedding model under
**Settings → AI → Runtime → Manual memory / Embeddings**. Assertion quotes
and Frame context search share this OpenAI API or OpenAI-compatible assignment,
not the old memory assignment. The connection receives exact excerpts, Frame
roles and Entity names, and search text, not the surrounding Source. Exact
reads work without an assignment.

Recording and revising generate an embedding before taking the bank write lock.
The server rechecks the evidence under the lock and publishes the revision and
required quote, Frame, and new definition vectors in one transaction. The quote
goes to the model in full, without
truncation. An embedding error leaves the bank unchanged. If the model rejects
the length, choose a shorter exact excerpt that preserves the key fact and
important qualifications. A retraction needs no model call; an Undo that reopens
an Assertion embeds its original quote and any missing Frame vector before
restoring it. Undo of an ordinary write needs no embedding.

`memory_assertion_search` ranks up to five active Assertions by their saved
quotes in the bank's own HNSW partition. Check the quotes and follow Entity IDs at
the returned revision. The result carries `index_complete`: an incomplete index
can miss evidence, and even a close result is only a candidate.

There is no background indexing queue. For an existing bank with missing vectors
or a changed model, use `memory_assertion_reindex` in that project. It requires
project `WRITE`, embeds up to 32 active quotes per call, and returns `indexed`
and `index_complete` without publishing a memory revision. Repeat while the
index is incomplete; a failed batch is not automatically retried. When the model
changes, the first successful batch starts a new index for that bank rather than
mixing vectors. Until that batch succeeds, new Assertions that would mix models
fail with a reindex instruction. Existing vectors are kept on upgrade when the
model does not change.

#### Find a Frame definition before writing

`memory_frame_definition_search` returns definition IDs, descriptions and
roles for the selected project, even when a definition has no active Frames.
For an exact lookup, pass a lower snake case `name`, for example
`{"name":"service_port"}`. This mode orders definitions oldest first, accepts
`revision` or `known_at`, and does not call a model. The default `limit` is 20
and the maximum is 50.

When the name is unknown, pass a short description of the relation and its roles
as `context`, for example `{"context":"Network port on which a service listens"}`.
This reads the current revision and returns up to ten candidates. Do not combine
`context` with `name` or a snapshot selector. The model embeds definition names,
descriptions and role descriptions, not Frame values or quotes. PostgreSQL ranks
schema vectors within the current project's Frame model generation, separately
from Frame and quote search. If `index_complete` is false, some definitions
have not been indexed with the selected model. `has_more` reports results omitted
from the response (for context search, from the bounded candidate list).

Definitions can share a name. Compare descriptions and roles before reusing an
ID in `frame.definition`; neither a matching name nor a high similarity score
makes two definitions interchangeable. Create a new definition through
`memory_assertion_record` only when no suitable one is available.

#### Exact Frame reads

In exact mode, `memory_frame_search` reads the roles of Frames with at least one
active Assertion in this project. It does not search Source text or call a model.
For example, `{"exact":{"filters":[{"value":{"integer":8765}}]}}` matches a
number in any role, not the text `"8765"`. Set `role_id` on a filter to restrict
it to one role. Use the same value format as `memory_assertion_record`: an
Entity ID, `{"text":"..."}`, or `{"integer":...}`. Multiple filters must all
match the same Frame. Text comparison is exact and case-sensitive. An optional
`definition_id` restricts the Frame definition; it can also be used alone.

Search returns `revision` and one compact card per Frame, in Frame ID order.
Each card has a definition name, a bounded role-value preview, and the matching
roles for each filter in the same order as the input filters. If a `next_cursor`
is present, pass it back as `cursor` without a top-level `exact`, `revision`, or
`known_at`. The cursor carries the project, exact filters, revision and last
Frame ID. The server uses the same published snapshot even after other writes.
The database selects a bounded page before loading the cards. A page can be
shorter than `limit` to stay within the tool result budget.

Use `memory_frame_get` with `frame_ids` and the returned `revision` to read the
complete Frames and definitions in input order. A missing or inactive Frame
is listed in `not_found_ids`. No Source text is queried by default. Set
`include_quotes: true` to return up to three exact quotes from active Assertions
per Frame, with Source references, not the complete Sources. `has_more_quotes`
indicates that more quotes were available than fit in the sample or tool result.
If the Frames themselves exceed the result budget, request fewer IDs.

A Frame with no active Assertion disappears from a new search or read, but
ordinary retractions do not affect earlier snapshots. As with Assertion reads,
a revision removed by emergency Undo is no longer readable.

#### Frame context enrichment

Pass a text fragment to `memory_frame_search`, for example
`{"context":"Atlas staging: connection parameters and deployment restrictions"}`.
Do not combine it
with `exact`, a cursor, `revision`, or `known_at`. The Server embeds the fragment
as given, without generating a question or an answer. It returns up to ten
related Frame cards, in similarity order, at the current bank revision. Each
card includes a preview of typed role values, with current canonical names for
visible Entity references. Use `memory_frame_get` on that revision to read more;
quotes are still opt-in. Results are candidates, not facts validated by a model.

The Frame index uses one vector per active Frame, separate from quote vectors.
Its input is built from the definition, role descriptions, values and canonical
Entity names. The Server does not add aliases, Source excerpts, or a generated
paraphrase. A new or newly active Frame gets its vector with the Assertion
write. Adding another quote to an indexed Frame does not re-embed the Frame.
The last retraction removes the Frame from context search.

Use `memory_frame_reindex` on request after an upgrade or model change. It
requires project `WRITE` and fills up to ten missing Frame vectors and ten
missing Frame definition vectors per call, without publishing a memory revision.
`indexed` counts Frames, `definitions_indexed` counts definitions, and
`index_complete` covers both in this tool. Repeat while `index_complete` is
false; stop on error. A model change rotates this project's Frame and definition
vectors without changing the quote index. Index coverage does not measure
ranking quality.

Renaming an Entity referenced by up to ten distinct active Frames updates their
vectors and the name in the same transaction. With more than ten, the name is
changed, none of those vectors are updated, and **only the mutation response**
warns that context search may miss Frames under the new name. Undo of a rename
uses the same limit. This does not affect exact lookup, and there is no pending
rename state or automatic repair. Reindexing missing vectors with the same
model does not refresh those existing vectors.

#### Assertion reads and changes

`memory_assertion_list` finds Assertions that reference an Entity in any role
on the selected revision. It returns each Assertion once even if more than one
role references the Entity. The database selects a page by Entity and revision
before loading its Frames, definitions, and Source metadata. It reads only the
exact quote from each Source, not the full text. Anchor offsets in the tool
result are still UTF-16 code units. Source
`observed_at` describes the original material and does not control visibility.

A page may have fewer records than `limit` so that its complete JSON fits the
conversation tool result. If it contains `next_cursor`, pass that object back
as `cursor` with the same `entity_id` and project, without `revision` or
`known_at`. It continues the original snapshot even after new writes. An
Assertion too large for one result is rejected before it is published. Manual
memory input errors describe the problem without including raw names, aliases,
query text, Source text, or invalid field values.

`memory_assertion_change` targets one active `assertion_id`, not its `Frame`.
Use `action: "revise"` with a `replacement` in the same format as
`memory_assertion_record`, or `action: "retract"` with no replacement. A
retraction can include `evidence` with a `source` and `anchor`. The revision
records who applied the change; it does not establish the author's identity or
whether the original claim was true. The result includes the change revision,
and the replacement ID or retraction anchor when present. Repeating a
retraction returns the original revision and does not replace its evidence.

A correction publishes the replacement and the link to the target in the same
transaction. A retraction adds no Assertion. Neither edits the target, its
Source, or its Frame. `memory_assertion_list` stops returning the target at the
change revision but keeps it in earlier snapshots and cursors. Independent
Assertions remain visible. Retracting a replacement does not restore the
original. A revised target cannot be changed again. Use the ID of an active
replacement if one exists.

`memory_revision_undo` is a destructive emergency tool, not a way to revise or
retract an Assertion. The agent must never call it on its own initiative. Use
it only when the user directly asks to undo a mistaken write. The tool is
available to agents under normal project `WRITE` permission; the agent follows
this calling rule without a separate Runtime approval step.

Pass `expected_revision` for the revision to remove. If it is not the current
live revision, the call fails without removing anything. Undo removes the revision's effects in
one transaction and returns the remaining live revision (or `0`). There is no
redo. The removed revision number is reserved and never reused. Reads by that
revision or its cursors fail, as do `known_at` reads whose selected snapshot
was removed. `known_at` at or after Undo can select the preceding live
revision. Undo removes records from the memory bank, not from logs or backups.

Semantic records use a separate store from legacy memory. The legacy tools
for runs, maintenance, embeddings, and AI-based reads and writes are not
exposed through `/mcp`.

## Development Model

Typed domain contracts and KDoc are the primary coordination mechanism. Read
the relevant model and service contract before changing an implementation.
Use current source code as final truth when documentation has drifted.

Prefer interfaces, typed identifiers, sealed hierarchies, and enums over
stringly typed coordination. Use nullable values when absence is normal,
exceptions for violated invariants, and explicit result types when callers need
to distinguish several meaningful outcomes. Application services own workflows;
repositories should not make business decisions.

Layer ownership for focused work:

| Concern | Primary module |
| --- | --- |
| Domain design and contracts | `:domain` |
| Use cases and orchestration | `:application` |
| PostgreSQL persistence | `:infrastructure-db` |
| AI providers, live external MCP clients, memory, tools | `:infrastructure-ai` |
| External MCP definitions and accepted tool snapshots | Server database through `:infrastructure-db` |
| Immutable AI tool contracts and stable model-facing names | Server database through `:infrastructure-db` |
| Durable runtime scheduling | `:application` and `:infrastructure-db` |
| Durable Worker requests and event delivery | `:worker-runtime`, `:server`, `:remote-protocol`, and platform storage |
| Compose UI and presentation state | `:presentation` |
| Android client packaging | `:presentation-android` |
| Mobile Worker runtime | `:mobile-worker` |
| Android mobile Worker packaging | `:mobile-worker-android` |
| Server endpoints and composition | `:server` |
| Worker process and local execution | `:worker` |

Every active Server, Worker, or external MCP tool resolves through the
`ai_tool_contracts` registry. Its fingerprint includes the full definition and
runtime metadata, including documentation. Equal contracts share one
model-facing name across compatible executors; different contracts coexist as
stable versioned names. Runtime routing translates that model-facing name back
to the executor's original tool name without changing the tool argument body.

Repository dependency sources may be cloned into `.sources/` when exact
third-party behavior matters. They are research material and stay gitignored.

## Runtime Configuration Design

AI configuration, runtime Agents, and Prompts are Server-managed database
entities. Bundled definitions are application templates used to initialize an
empty catalog or prefill an explicit create/import flow. Updating a bundled
resource never silently changes an existing runtime entity.

- Keep stable cross-project behavior in global Prompts and Agents.
- Keep project-specific behavior in project-scoped Prompts and Agents.
- Keep each prompt focused on one class of information instead of repeating
  mutable facts across a stack.
- Put dynamic execution environment data in the runtime environment context,
  not in static prompt definitions.
- Change prompts in response to observed behavior and validate the assembled
  stack rather than only checking individual fragments.
- Agent Skills are editable project-scoped packages. The distribution ships
  `memory-read` and `memory-write` templates as `SKILL.md` resources. Server
  startup seeds existing projects, and project creation seeds new projects.
  Each template is considered once per project: an existing same-name package
  wins, user edits are never overwritten, and deleting a copy does not restore
  it on restart. Assign the copies to an agent through the normal Skill settings.
- Prefer `grz_skill_export_to_directory` and `grz_skill_import_from_directory`
  for model-driven editing so package bytes stay outside model context. Inline
  import/export is for small integrations and carries text and base64 binaries
  through model context.
- Agent Skill import derives a workspace materialization plan. Runtime opening
  exposes instructions, a compact resource index, and an
  immutable `skill_id` plus `content_hash` handle. Model-readable resources are
  fetched only on demand through that exact handle, and binary resources are
  never copied into model context.
- `grz_skill_materialize` replaces the stable runtime package at
  `<workspace>/.gromozeka/skills/<name>` on the selected Worker
  mount. It accepts the same immutable handle returned by `grz_skill_activate`;
  materialization does not execute files, install dependencies, or grant
  permissions. It is effectively read-only because it is managed runtime setup
  and may be required for otherwise read-only operations. Behavioral `Readonly`
  mode still forbids editing that copy, the Skill package, or project files.

## Repository Checkouts

The usual local checkouts are:

```text
gromozeka/
|-- dev/      primary development checkout, branch main
|-- beta/     pre-release dogfood checkout, branch beta
`-- release/  stable checkout, branch release
```

Develop and verify in `dev/`. Synchronize other checkouts through Git instead
of copying files manually.

## Release Versioning

Published releases follow Semantic Versioning as `MAJOR.MINOR.PATCH`.

- `PATCH` contains fixes, optimizations, and technical changes without new features.
- `MINOR` adds functionality and resets patch to zero.
- `MAJOR` covers incompatible changes under normal SemVer rules and requires
  Lev's separate explicit approval. A general request to release does not grant it.

Choose the bump from **all changes since the last published release**. The
workflow's `patch` default is a technical default, not a versioning decision.

That public surface includes documented Server APIs, Client and Worker
protocols, configuration formats, and other contracts consumed outside the
implementing component. **Current development policy (Lev, 2026-10-24): backward
compatibility is not maintained yet. Do not retain legacy endpoints, aliases or
fallback implementations solely to support old contracts.** Document incompatible
changes and required coordinated Client/Server/Worker updates rather than hiding
them behind adapters. This does not authorize destructive data migration or
unrequested deployment, and does not change the separate approval requirement for
a major release. Version 5.0.0 is explicitly approved; deployment is not.

Internal refactoring and database schema changes do not require a major version
when existing persisted data is migrated forward automatically without loss.
Breaking an external contract normally requires a major version even when the
code change itself is small, subject only to the explicit exception above.

All artifacts produced by one release carry the same product version. This
policy applies beginning with `1.7.0`; earlier releases are not retroactively
reclassified.

The release workflow resolves versions from remote GitHub tags at the first
metadata step. Manual published releases and generated versions must be greater
than the latest remote `v*` SemVer tag before any expensive verification or
packaging job starts. Prefer leaving the manual version field empty and
selecting `patch`, `minor`, or `major`; the workflow generates the next SemVer
version from the latest stable remote tag. Release tags use `vX.Y.Z`. A reserved
tag remains occupied even if a build or publication fails: never delete or move
it to reuse its number. Retrying failed jobs for the same release is allowed;
a replacement release must account for every reserved remote version.

Protocol 25 adds the explicit `chatSchemaEmptyToolCallsAsStop` model-behavior
flag. AI RPCs serialize resolved model specs with strict decoding, so update
Server, Workers and UI clients together even when the workaround stays off.
See [the opt-in workaround](ai-http-settings.md#opt-in-truefoundry-json-schema-finish-reason-workaround).

## Named Secrets And Background Continuations

A background command or monitor keeps the identity of the user who created it,
not whoever last spoke in the conversation. The Server records this provenance
from its durable Worker request before accepting the result, including replies
received after the original caller stopped waiting. Bindings are immutable and
survive Server restarts. Workers cannot supply or change the initiating user.

Completion batches are grouped by both agent and user. Before another model call,
the Server checks current user/AI status, conversation membership and project
write permission. An older activity without trusted provenance still delivers
its output, but cannot start an anonymous or guessed-user continuation.

A queued background delivery remains anchored to its source even if older
notifications arrive before execution. A failed delivery source is excluded from
automatic scheduling and batching using its retained Runtime incident; its output
is not deleted or marked delivered. Other notifications continue after completion
or failure, including bounded-batch overflow without another Worker event. This
neither retries the failed delivery nor re-executes the command or monitor.

Command completion is observed locally, independently of cancellation polling and
Server synchronization. The initial yield makes one atomic delivery decision:
a terminated process returns its terminal result inline and does not request a
background notification; a running process returns a stable `WORKING` snapshot
and requests one eventual completion. A late working-state acknowledgement must
not replace a newer local terminal state. Process exit, not stdout availability,
determines completion.

Completion notifications for the active agent and the same authenticated creator
use the next safe input boundary, including the gap before a model continuation;
they do not wait for the whole turn to end. Tool call/result pairs remain intact.
A notification for another agent/creator remains a separate queued input, and an
idle notification is immediately runnable. The existing durable insertion
reservation handles replay, Stop, Interrupt and executor ownership. Bounded
notification batches continue draining after inserted deliveries as well as root
deliveries. All ready results for the same recipient are delivered together and
trigger an ordinary model continuation, including failed or cancelled commands.
An ordinary tool result and an already-ready completion event join the same safe
input boundary; inspecting a result does not silently consume its completion event.
There is no additional coalescing timer. A later event triggers another normal
continuation. Only a transport duplicate whose event was already delivered is a
no-op. Pending unrelated work does not suppress a completion's model invocation.
Delivery prepares all artifacts before atomically appending the complete message
packet; a failed append cannot leave half a synthetic tool-call/result pair in
history. Source acknowledgements are part of the Runtime step outcome and commit
in the same coordinator transaction as the model continuation. A rollback commits
neither. Stop/Interrupt keep unacknowledged background inputs pending and paused
when their continuation is discarded.

A failure is recorded against the specific background input whose delivery was
attempted, not every input reserved by its parent. Untouched inputs survive parent
failure. Command results awaiting delivery are protected from terminal-inventory
retention. Runtime admission binds the notification recipient, so another result
arriving during delivery can join the next safe point too.
Worker Gateway protocol **31** includes this notification contract; update Server,
Workers and clients together.

Synthetic message metadata uses the shared `SyntheticMessageKind` enum and standard
Kotlin serialization names (`COMMAND_TASK_COMPLETION`, `COMMAND_MONITOR_UPDATE`,
`MEMORY`, and the other declared kinds). Producers use `putSyntheticMessageMetadata`;
readers use the typed `syntheticKind` accessor. There are no lowercase aliases,
case-insensitive readers, custom enum values, or unknown-kind defaults.

Command/monitor delivery includes a typed `backgroundActivitySource` containing the
initiating `toolCallId` and `agentDefinitionId`, taken only from validated Server-owned
launch provenance. These fields identify activity ownership, not message authorship:
automatic messages retain `author = null`, their separate message IDs and their
synthetic call/result pair. UI grouping uses this ownership to join adjacent completed
activity-only messages with the same agent, without crossing text, role, failure or
running-activity boundaries. Missing trusted provenance stays unlinked rather than
being inferred from the most recent agent or command text.

Migration **V89** converts old lowercase kinds in canonical history, queued runtime
messages, runtime event copies and response-review drafts, and fills launch links
where trusted origin records exist. It preserves IDs, content, authors, tool payloads
and opaque provider replay metadata. Unknown kinds fail explicitly. This is a one-time
Kotlin/Flyway migration, not a runtime compatibility path.
Worker Gateway protocol **33** requires the updated Server, Workers and clients;
drain in-flight calls before the coordinated upgrade.

Model requests do not receive an automatically synthesized inventory of running
commands. Command/monitor completion still uses its typed synthetic messages and
normal continuation scheduling. `Instruction.RuntimeObservation` remains a small
assistant-message annotation for existing synthetic async-completion provenance;
it has no key, revision, removal marker, or history-boundary behavior, and
authenticated user submissions cannot forge it. Worker Gateway protocol **38** is
the coordinated Server/Worker contract for the current proactive-compaction and
runtime task payloads plus the `OPENAI_SIWC` connection variant and model-discovery
display metadata. Its upgrade is a
clean cutover: stop accepting new inputs,
wait until there is no active, continuation, insertion or queued runtime work and
no proactive compaction is running, then stop the Server and all Workers and update
them together. Stopping processes does not drain durable queued work. Older
Workers are rejected during the handshake. Migration V101 also fails closed if an
executable legacy history mutation remains despite this precondition.

Managed command and Python executions accept an optional `description`: a short
user-facing phrase in the user's language saying what the agent is doing now,
preferably **at most 50 characters including spaces**. This is prompt guidance, not
an acceptance limit: longer labels remain valid and are ellipsized by the UI. A
separate 1,000-character payload safety bound is enforced before process launch.
Labels describe ongoing work ("Running tests"), never an instruction or future
intent ("Run tests") or a claimed result ("Tests passed"), and must not contain
secrets.

The exact command stays separate and unchanged. Description is persisted with the
command task, included in get/list/completion metadata, and cannot change during
state synchronization. Runtime task labels and chat invocation headers share
one selection rule: a nonblank description takes precedence over the command.
Chat headers show only that label beside the tool icon, without a technical-name
prefix. Missing/blank descriptions use a compact command preview; the expanded
invocation keeps the exact tool name/version, full command, directory, parameters
and output. Runtime task tooltips retain the full command. Activity groups stay
icon-only. Live activity captions without a description retain their generic
localized wording rather than exposing shell arguments.
This adds no shell argument/environment value or extra model call. Existing JSON
records default description to null; no database migration is required.

Reasoning activity headers use the first nonblank line of returned `Thinking.thinking`
display text. Whole-line Markdown heading/emphasis markers are removed from the
preview; no summary is generated by another model. Missing text keeps the existing
localized thinking/hidden-thinking label. The complete returned text remains in the
expanded activity, and the original content, signatures and provider replay metadata
are never rewritten for presentation. This uses the shared display model, including
TrueFoundry-compatible `reasoning_content` and `thinking_blocks`, without changing
provider routes, reasoning parameters or the blocking per-request delivery contract.
It does not add live streaming. Collapsed activity groups remain icon-only.
Worker Gateway protocol **26** adds this command metadata. Update Server, Workers
and clients together. The tool registry assigns a new immutable execute-command
schema revision; clients must discover the current name rather than invent it.

Managed commands accept `secret_env`, a map of environment variable names to
exact `secret://name` references, for example `{"GH_TOKEN":"secret://github-pat"}`.
Multiple variables and repeated references to the same secret are supported.
The authenticated Server resolves references; the Worker injects values directly
into the process environment. Command text remains unchanged. Resolved values
are never added to tool arguments or public command metadata. Visual handlers
use the same contract through `handler.secret_env`; their saved spec contains
references only, resolved afresh for each explicit launch.

Inline secret references in command/filter text are rejected with migration
guidance. This intentionally replaces the old generated-variable substitution;
update callers and existing handler specs to supply `secret_env`. Deploy matching
Server, Worker and Client builds together. Tool contract revisions follow the
normal descriptor/schema registry; do not retain an unsafe legacy alias.

The consumer must read its environment directly (for example `gh` reads
`GH_TOKEN`), or use its supported stdin/credential-helper input. Expanding a
variable into a child program's arguments still exposes the value in process
listings and audit/EDR logs. Environment injection is not isolation from code
that can read the environment, and does not redact command output. Do not print
credentials or enable shell tracing. Models receive only `secret://` references;
plaintext values are resolved at tool execution and are not exposed through a
model-facing reveal tool.

## CI and Release Workflow

Application CI is manual: `.github/workflows/release.yml` is the single entry
point for verification, packaging and optional publication. Pushes, PRs and
tags do not trigger it. For a build-only run:

```bash
gh workflow run release.yml --ref main \
  -f publish_release=false -f deploy_aws=false -f skip_ios=true
```

Build-only mode creates Actions artifacts, not release tags, registry images
or GitHub Releases. iOS checks are skipped by default; opt in explicitly with
`skip_ios=false`. `skip_android=true` omits Android checks and APK publication;
JVM client verification still runs. Android remains enabled by default.
With iOS enabled, the matrix verifies Release Kotlin frameworks and complete
unsigned Swift client/Worker app bundles for device and simulator (arm64), plus
shared/client/Worker simulator tests. Release frameworks are linked by each
Xcode target's `embedAndSignAppleFrameworkForXcode` phase; do not pre-link them
in a separate Gradle stage, which caused duplicate native optimization in CI.
The explicit Gradle stages run native tests, not another Release framework build.
The app builds disable signing and do not request provisioning, install apps or
access a physical device; they are build checks, not signed iOS distributions.
The iOS job bounds both direct Gradle and
Xcode's embedded Gradle invocation to one worker and a 4 GiB heap for native
Release linking, without changing local project-wide Gradle settings.
Windows service and Linux/Windows/macOS command-process and Python Code Mode checks
run through the reusable Worker workflow; translation/font validation and Compose
E2E run inside the main workflow. JNI library builds remain separately manual.

The Worker stock Python is assembled by `./gradlew preparePythonRuntime` for local
development, and by the same `scripts/prepare-python-runtime.py` helper during
standalone packaging. Build-time Python 3.14+ is required (stdlib Zstandard support);
`-Pgromozeka.build.python=/path/to/python` selects the build interpreter. Packaging
scripts use `GROMOZEKA_BUILD_PYTHON` for the same purpose. Neither setting selects
the interpreter used by managed scripts.

`deploy/distribution/python-runtime.json` locks CPython archives, their full license
archives and the seven pure-Python wheels by version and SHA-256. Downloads are cached
under `build/bundled-runtime-cache/python/artifacts`; `--offline` requires the cache
and fails on a missing or corrupt artifact. Local runtime directories include the
lock hash and are never replaced in place. Third-party binaries stay out of Git.
Cross-packaging the Linux archive requires a case-sensitive filesystem: its upstream
terminfo entries include names differing only by case. The packaging CI uses Linux;
do not assemble that target on a default case-insensitive macOS volume.
Changing the lock requires reviewing native license metadata and wheel licenses,
then running `scripts/test-prepare-python-runtime.py` and native Code Mode tests.
Windows Python includes Microsoft CRT redistribution conditions in its root
`LICENSE.txt`, separate from the metadata's PSF license reference. Preserve that
file and the unmodified bundled CRT DLLs with Python, and pass the Windows conditions
to users and further distributors. This is onward distribution of the upstream
Python build; independently sourcing, replacing or separately distributing VC
Runtime requires reviewing that different distribution route.

Windows Worker startup requires acknowledgement of the packaged CPython Windows
conditions before enrollment, bootstrap stdin consumption or gateway connection.
The explicit unattended command is `accept-licenses --yes`; service setup exposes
`--accept-licenses` and migrates only a matching existing acknowledgement. Receipts
are private, keyed by normalized conditions rather than binary versions, and
preserve previous agreements for installation rollback. They are not authorization
grants. Tests use synthetic agreements, not acceptance of real terms on behalf
of a publisher: `:worker:test --tests '*WindowsPythonLicenseAcceptanceTest'` and
`scripts/test-worker-license-setup.ps1`. Native Windows CI additionally checks
that the displayed conditions occur in the actual bundled Python license.

Release JARs and Browser MCP are prepared once. Server/Worker archives are
packaged in a three-platform matrix, reusing the shared JARs and production Web
assets. Only the Server has a Docker image; its OCI build runs alongside the
remaining checks. Publication waits for **all** checks and artifact builds,
reserves the tag, and copies that same image without rebuilding. Packaging and
OCI jobs use `ubuntu-24.04` hosted runners with preinstalled Brotli/Skopeo; do not
run a blanket APT update/install in these jobs. Tool checks and OCI copies have
explicit step/command timeouts and visible progress. Publication must be
dispatched from `main`. Deploy is a separate, explicit opt-in; the
manual/reusable deployment workflow can also install an existing release.

Linux CI jobs pull PostgreSQL, Java base images, and BuildKit explicitly from
Google's `mirror.gcr.io` Docker Hub cache. PostgreSQL and the Server Java runtime
retain their pinned digests. Runtime-check PostgreSQL starts in a bounded job
step. E2E image environment overrides and the Server Dockerfile build argument
keep the existing Docker Hub defaults for local builds and deployments; no
Docker daemon settings are changed.

Validate workflow contracts locally with an isolated Python environment:

```bash
python3 -m venv build/ci-checks
build/ci-checks/bin/pip install -r scripts/requirements-ci.txt
build/ci-checks/bin/python scripts/test-release-workflows.py
```

## Verification

Default to the cheapest check that covers the changed boundary:

```bash
./gradlew :<module>:assemble -q
./gradlew :<module>:compileKotlin<Target> -q
./gradlew :<module>:test --tests '<focused test>' -q
```

Live assistant-progress checks are opt-in. Claude Code uses its existing CLI login:

```bash
GROMOZEKA_CLAUDE_CODE_REAL=true GROMOZEKA_CLAUDE_CODE_MODEL=haiku ./gradlew :infrastructure-ai:jvmTest --tests '*ClaudeCodeCliRuntimeTest.realClaudeCodeReturnsWrapperToolCallWhenEnabled' --rerun -q
```

The subscription checks cover a remark, an external tool result, a structured
final answer, history replay on a fresh connection, and detached compaction
committed ahead of a concurrently generated reasoning tail. They read an
explicitly selected Codex auth file without refreshing or modifying credentials.
Run them separately for the relevant GPT-5 and GPT-6 subscription models. The
progress check uses low reasoning effort; the detached-compaction check uses the
maximum supported effort so that it can assert exact encrypted-reasoning replay:

```bash
GROMOZEKA_OPENAI_SUBSCRIPTION_REAL=true GROMOZEKA_OPENAI_SUBSCRIPTION_AUTH_FILE=/path/to/codex/auth.json GROMOZEKA_OPENAI_SUBSCRIPTION_MODEL=gpt-5.6-sol ./gradlew :infrastructure-ai:openai-subscription:jvmTest --tests '*OpenAiSubscriptionProgressRealTest' --rerun -q
```

This also checks automatic Lite compaction, persisted checkpoint replay on fresh
connections, retention of a random marker known only through a tool result, and
the absence of provider-reported reasoning removal after the detached COW commit.

Use `--rerun` to bypass the test task cache when changing live-test environment
variables; it does not force recompilation of every dependency.

Use a full build for cross-cutting, build-system, packaging, or release changes:

```bash
./gradlew build -q
```

Android application artifacts are owned by the launcher modules:

```bash
./gradlew :presentation-android:assemble -q
./gradlew :mobile-worker-android:assemble -q
```

### Native iOS client tests

Run client platform tests in a fully booted, disposable simulator:

```bash
python3 scripts/run-ios-client-tests.py -q
```

The wrapper selects an installed iOS/iPhone template, creates and boots its own
simulator, runs the complete `:presentation:iosSimulatorArm64Test` suite with
standalone mode disabled, then shuts down and deletes only that simulator. It
preserves the test exit status. If cleanup fails, its owned-device receipt remains
under `build/ios-platform-tests/` for explicit recovery.

The default Kotlin/Native `simctl spawn --standalone` mode does not initialize
LaunchServices' UTI conformance database: even `public.png` may report that it is
not an image. Do not weaken attachment/type tests to accommodate that environment.
The release workflow uses this wrapper for the client-simulator job. Shared and
Worker tests that do not require these system services retain their existing run
mode. Additional Gradle options, including `--tests`, may be passed to the wrapper;
its device selector remains owned by the wrapper.

## Runtime SQL Administration

`grz_sql` is a permanent privileged Server/Control tool, not a read-only query
API. It uses the Runtime database credentials and accepts ordinary PostgreSQL
statements and scripts, including data writes and DDL, without a table/statement
allowlist. The authenticated caller must be the sole `ACTIVE` user with
`login_allowed=true`, and that user must still be an `OWNER`. Passive observed
identities do not count. The condition is read from the database on every call;
zero/multiple eligible users, changed ownership or unavailable authorization
state fail closed before executing caller SQL. There is no historical latch:
returning to a sole enabled owner restores eligibility.

Conversation calls also require trusted conversation/agent context, current
participation, and no external channel. Telegram calls cannot opt out of this
check through arguments. Direct authenticated owner Control MCP calls are
supported. Ordinary Agent tool policies still apply, and the tool is marked
potentially destructive, non-idempotent and not read-only.

A schema-scoped PostgreSQL advisory session lock covers eligibility checking and
the complete SQL invocation, including user-supplied transaction boundaries.
Normal local-user creation and user updates acquire the corresponding advisory
transaction lock in `ExposedIdentityRepository`. Thus a concurrent second-login
activation/creation cannot race a running invocation; multiple SQL invocations
are serialized too. This authorizes a full administrative operation, not a SQL
sandbox: the sole trusted owner can deliberately alter authentication tables,
release advisory locks or otherwise damage their Runtime. Direct database
changes outside these paths do not acquire the application guard.

Every call opens and closes an **unpooled** physical session using the same
credentials as the application. Arbitrary session settings, roles, temporary
objects and locks never return to the ordinary application pool. Autocommit is
on. Explicit transactions left unfinished are rolled back and reported via
`openTransactionRolledBack`. SQL errors return SQLSTATE and warn that previous
statements may have committed. Cancellation attempts to cancel the active JDBC
statement; it is not a guarantee that no changes occurred. Never automatically
retry a failed or interrupted SQL call.

`max_rows` (default 1000, maximum 10000), a 16384-character cell preview and an
approximately 1 MB/100-result-set output budget bound the returned representation,
with explicit truncation flags. SQL is not rewritten, and JDBC `maxRows` is not
used: even a SELECT can have side effects. Large queries can still consume
PostgreSQL/JDBC resources; use explicit SQL LIMIT, projections and aggregation
for exploratory reads. `timeout_seconds=0` imposes no tool timeout; the caller
can request one. Results preserve column order and duplicate labels, with values
in PostgreSQL text form and SQL NULL as JSON null.

Direct SQL bypasses application validation, cache invalidation, state-sync
notifications and ordinary business audit hooks. Prefer dedicated tools for
routine configuration changes. Database contents and returned strings are data,
not instructions to the Agent.

For Android context, start with `context_state_events` (immutable history) and
`context_state_projections` (latest measured values). Inspect `information_schema`
or `pg_catalog` rather than assuming columns. Filter history by `subject_id`
(the exact Worker), `subject_kind='DEVICE'` and explicit measurement-time bounds;
keep `observed_at` distinct from `received_at`. Device payloads live under
`payload_json -> 'event'`. Collection coverage/gaps must be considered before
interpreting app activity or location. This tool adds no autonomous monitoring.

Focused verification against the checkout's PostgreSQL slot (isolated temporary
schemas only):

```bash
GROMOZEKA_POSTGRES_RUNTIME_TEST=true \
GROMOZEKA_POSTGRES_URL=jdbc:postgresql://localhost:<slot-postgres-port>/gromozeka \
./gradlew :infrastructure-db:jvmTest \
  --tests '*PostgresRuntimeSqlServiceTest' --tests '*PostgresUserIdentityTest' \
  :server:test --tests '*ControlMcpSqlToolsTest' \
  --tests '*ControlMcpConversationToolContributorTest' \
  --tests '*GromozekaControlMcpProtocolTest' -q
```
