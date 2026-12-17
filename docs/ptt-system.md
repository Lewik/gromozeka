# Push-To-Talk And Speech Transcription

## User Model

The PTT route depends on the selected audio source:

- **Current client** captures one selected client microphone and streams PCM through
  the Server to the model assigned to `REALTIME_TRANSCRIPTION`.
- **Worker input** captures one exact Worker microphone as a bounded recording and
  transcribes the resulting WAV through the finite backend: either the model assigned
  to `SPEECH_TO_TEXT` or Local Whisper.

The finite backend also applies to phrase-based continuous voice input. It does not
select the model used by current-client PTT.

The current-client source defaults to the operating system's default microphone.
Desktop and browser clients can instead select an exact microphone in Voice settings;
Android and iOS currently use the system default input. The device-local selection is
shared by PTT, the Live tab, and continuous voice input. A missing selected microphone
remains selected and fails explicitly; Gromozeka does not silently fall back to another
input. Browser device identifiers are origin-scoped and may change when the browser's
site data is reset.

An offline Worker remains selected and is shown as unavailable. Gromozeka does not
choose another Worker, retry on another machine, or silently change either
transcription route.

## Interaction Behavior

Pointer, focused-keyboard, and global PTT controls share one gesture vocabulary:

- a short click stops speech playback;
- a double click interrupts the current conversation turn;
- a hold starts PTT, and physical release finalizes the phrase;
- cancelling an active hold discards capture instead of delivering a phrase.

Current-client raw press starts speculative local PCM capture before the hold threshold,
so the beginning of speech is retained. It also captures the destination tab and
suppresses Gromozeka TTS and configured system audio before recording begins. A click,
double click, or cancelled press discards that speculative capture without opening a
Server/provider session. A confirmed hold transfers the same capture, destination,
and suppression ownership into the recording lifecycle.

When microphone permission is missing, the grey on-screen microphone is a
permission-only control: pointer-down requests access, and that press cannot become a
hold even if access is granted before release. External PTT controls still classify
short and double clicks, because Stop-TTS and Interrupt do not require microphone
access.

The visible PTT state is one of `IDLE`, `PREPARING`, `RECORDING`, or `FINALIZING`.
Supported clients provide distinct haptic feedback when recording starts, release
begins finalization, or capture fails. The iOS Action Button reports an explicit hold
immediately because its system event already distinguishes press from release.

## Current-Client Streaming Route

Current-client PTT uses this path:

```text
raw press
  -> selected client microphone
  -> speculative PCM capture + bounded client spool
  -> confirmed hold
  -> authenticated WebSocket session
  -> bounded Server PCM spool
  -> REALTIME_TRANSCRIPTION provider session
  -> Server-assembled complete transcript
  -> client transcription queue
  -> captured tab / auto-send policy
```

The client sends ordered mono 16 kHz PCM16 chunks. One sender drains a duration-based
60-second spool, including audio captured before hold confirmation. The Server has its
own ordered 60-second backlog budget before the provider. These are transport-stall
budgets, not maximum phrase durations; each stage fails explicitly rather than losing
or silently skipping audio when its budget is exceeded.

The Server keeps provider partials and segment ordering internal for ordinary PTT.
Release stops local capture, drains all accepted PCM, sends graceful Stop, waits for
provider finals, and returns one complete transcript. The complete result then enters
`VoiceTranscriptionQueue`, which preserves delivery order and the destination captured
at raw press.

Cancellation is distinct from release. It sends realtime Cancel, discards retained PCM,
interrupts provider finalization, closes AI admission as cancelled, and does not build
or deliver a transcript. A lost connection fails the phrase explicitly; current-client
PTT does not replay audio or attempt seamless resume.

## Worker Finite Route

Worker PTT uses this path:

```text
confirmed hold
  -> Server-owned capture session
  -> exact Worker and exact audio input
  -> bounded PCM recording
  -> WAV returned through the authenticated protocol
  -> client transcription queue
  -> finite transcription backend
       |-- configured SPEECH_TO_TEXT model
       `-- Local Whisper on Server or exact execution Worker
  -> captured tab / auto-send policy
```

The Server binds each Worker capture session to the authenticated user and client
connection. Disconnecting that client cancels its sessions. The Worker owns the
operating-system microphone handle, captures mono 16 kHz signed PCM, and enforces a
maximum capture duration. It advertises the inputs it can currently discover. Failure
to inspect the host audio subsystem produces an empty input list instead of preventing
the Worker from starting.

## Ordering And Concurrency

By default, one client-wide transcription lane preserves delivery order across all
tabs. The device-local **Independent voice transcription across tabs** setting creates
one sequential lane per tab. Different tabs may then finish in either order, while
phrases addressed to the same tab remain ordered. A mode change takes effect after the
currently active lanes drain, so it cannot reorder in-flight work.

The queue accepts two explicit work types:

- a Worker `Recording`, for which the queue invokes finite transcription;
- a current-client `Streaming` result, for which realtime recognition is already in
  progress and the queue awaits the complete transcript before delivery.

A failed recognition or a destination tab that has closed does not block later work.
Local Whisper has a separate maximum-concurrent-transcriptions setting. That limit
controls actual finite Whisper execution when independent lanes or phrase-based voice
input submit work concurrently.

## Provider Behavior

Realtime PTT uses an enabled Server-targeted OpenAI or Soniox model with the
`REALTIME_TRANSCRIPTION` capability. OpenAI and Soniox use their realtime WebSocket
transcription contracts; ordinary PTT requests one complete result and does not expose
provider partials in the composer. Graceful Stop drains pending finals, while Cancel
terminates the provider session without a transcript. Soniox keeps one logical provider
stream across transient WebSocket loss by replaying only provider-unacknowledged PCM;
if that bounded reconnect fails, the phrase fails explicitly rather than returning a
truncated transcript.

Finite configured-model transcription is provider-specific. OpenAI uploads the complete
WAV through its transcription API. Soniox uploads the WAV through its Files API,
submits an asynchronous transcription job, polls it to a terminal state, retrieves the
final transcript, and immediately deletes both remote resources after that terminal
result. Cancellation or timeout cleanup is best-effort: an in-flight Soniox job and its
file may remain until Soniox's fixed 30-day retention removes them.

Ordinary PTT does not enable diarization or native translation. Language selections are
provider hints rather than a local language allowlist.

## Ownership Boundaries

- `UnifiedGestureDetector` owns click, double-click, hold, release, cancellation, and
  permission-only press classification.
- `RemotePttController` owns the visible lifecycle, captured destination, TTS/system
  audio suppression, and source-dependent handoff.
- `ClientStreamingDictationService` owns speculative current-client PCM, the client
  spool, realtime transport, complete-result finalization, and realtime cancellation.
- `LiveInterpreterApplicationService` owns Server PCM ordering, the Server spool,
  provider lifecycle, final transcript assembly, and AI admission outcome.
- `VoiceTranscriptionQueue` owns lane ordering and delivery; it invokes finite
  recognition only for recorded audio and awaits already-running recognition for
  streaming PTT.
- `SpeechCaptureApplicationService` owns authenticated Worker capture routing.
- `WorkerAudioCaptureService` owns Worker microphone sessions.
- `SpeechTranscriptionService` routes finite transcription to the configured model or
  Local Whisper execution target.
- Local Whisper services enforce configured execution concurrency.

Worker audio never bypasses the Server. Capture control, audio, transcription, and
results use authenticated protocols.

## Verification

Focused tests cover gesture classification with and without microphone permission,
speculative capture and output suppression, fixed destination ownership, delayed
realtime readiness, ordered PCM spools, graceful Stop versus Cancel, provider final
drain, Worker capture ownership, exact-device selection, global and per-tab queue
ordering, failed or closed-tab delivery, and Local Whisper concurrency. JVM regression
and Wasm compilation cover the shared client paths. Real microphone verification
remains a manual smoke test because permissions, devices, and host audio stacks are
platform-specific.
