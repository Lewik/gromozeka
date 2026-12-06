package com.gromozeka.presentation.services

import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.shared.audio.SpeechPcmWav
import klog.KLoggers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.await
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.Json
import kotlin.JsFun
import kotlin.io.encoding.Base64
import kotlin.io.encoding.ExperimentalEncodingApi
import kotlin.js.Promise

class BrowserClientAudioRecorder : ClientAudioRecorder {
    private val log = KLoggers.logger(this)
    private val manager = createBrowserAudioRecorderManager()
    private val json = Json { ignoreUnknownKeys = true }
    private var permissionGrantedByRecorder = false

    init {
        prewarmBrowserAudioRecorder(manager)
    }

    override suspend fun isMicrophonePermissionGranted(): Boolean =
        when (queryBrowserMicrophonePermission().await().toString()) {
            "granted" -> true.also { permissionGrantedByRecorder = true }
            "prompt", "denied" -> false.also { permissionGrantedByRecorder = false }
            else -> permissionGrantedByRecorder
        }

    override suspend fun requestMicrophonePermission(): Boolean =
        (requestBrowserMicrophonePermission().await().toString() == "true")
            .also { permissionGrantedByRecorder = it }

    override suspend fun availableAudioInputs(): List<AudioInput> = buildList {
        add(AudioInput.SystemDefault)
        json.decodeFromString<List<BrowserAudioInput>>(enumerateBrowserAudioInputs().await().toString())
            .filter { it.id.isNotBlank() }
            .distinctBy { it.id }
            .forEach { input ->
                add(
                    AudioInput(
                        id = AudioInput.Id(input.id),
                        displayName = input.label.ifBlank { "Microphone" },
                    )
                )
            }
    }

    override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession {
        log.info { "Browser audio recorder session requested: ${browserAudioDebugInfo()}" }
        val session = BrowserClientAudioRecordingSession(manager, inputId = inputId)
        session.start()
        permissionGrantedByRecorder = true
        return session
    }

    override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession {
        val session = BrowserClientAudioRecordingSession(manager, retainRecording = false, inputId = inputId)
        session.start()
        permissionGrantedByRecorder = true
        return object : ClientAudioCaptureSession {
            override val audioChunks: Flow<ByteArray> = session.audioChunks
            override suspend fun stop() = session.stopCapture()
            override suspend fun cancel() = withContext(NonCancellable) { session.cancelCapture() }
        }
    }

    override val supportsStreamingAudioChunks: Boolean = true
}

@Serializable
private data class BrowserAudioInput(
    val id: String,
    val label: String,
)

@JsFun(
    """
    async () => {
        if (!navigator.mediaDevices?.enumerateDevices) return "[]";
        const devices = await navigator.mediaDevices.enumerateDevices();
        return JSON.stringify(
            devices
                .filter(device => device.kind === "audioinput" && device.deviceId !== "default")
                .map(device => ({ id: device.deviceId || "", label: device.label || "" }))
        );
    }
    """
)
private external fun enumerateBrowserAudioInputs(): Promise<JsAny?>

@JsFun(
    """
    async () => {
        try {
            if (!navigator.permissions?.query) return "unsupported";
            return (await navigator.permissions.query({ name: "microphone" })).state;
        } catch (_) {
            return "unsupported";
        }
    }
    """
)
private external fun queryBrowserMicrophonePermission(): Promise<JsAny?>

@JsFun(
    """
    async () => {
        try {
            if (!navigator.mediaDevices?.getUserMedia) return false;
            const stream = await navigator.mediaDevices.getUserMedia({ audio: true });
            stream.getTracks().forEach(track => track.stop());
            return true;
        } catch (_) {
            return false;
        }
    }
    """
)
private external fun requestBrowserMicrophonePermission(): Promise<JsAny?>

@OptIn(ExperimentalEncodingApi::class)
private class BrowserClientAudioRecordingSession(
    private val manager: JsAny,
    private val retainRecording: Boolean = true,
    private val inputId: AudioInput.Id = AudioInput.SystemDefault.id,
) : ClientAudioRecordingSession {
    private val log = KLoggers.logger(this)
    private val started = CompletableDeferred<Unit>()
    private val stopped = CompletableDeferred<ClientRecordedAudio?>()
    private val audioChunkChannel = Channel<ByteArray>(if (retainRecording) Channel.UNLIMITED else 32)
    private var recordingHandle: JsAny? = null
    override val audioChunks: Flow<ByteArray> = audioChunkChannel.receiveAsFlow()

    suspend fun start() {
        log.info { "Browser PCM audio recorder start requested: ${browserAudioDebugInfo()}" }
        var handle: JsAny? = null
        try {
            handle = startBrowserAudioRecording(
                manager = manager,
                retainRecording = retainRecording,
                inputId = if (inputId == AudioInput.SystemDefault.id) "" else inputId.value,
                onStarted = { firstSampleLatencyMillis: Double ->
                    log.info {
                        "Browser PCM audio recorder started: " +
                            "firstSampleLatencyMs=${firstSampleLatencyMillis.toInt()}"
                    }
                    started.complete(Unit)
                },
                onChunk = { dataUrl: String, pcmByteSize: Int ->
                    val base64 = dataUrl.substringAfter("base64,", "")
                    val pcm = Base64.Default.decode(base64)
                    check(pcm.size == pcmByteSize) {
                        "Browser PCM chunk byte count mismatch: reported=$pcmByteSize decoded=${pcm.size}"
                    }
                    val result = audioChunkChannel.trySend(pcm)
                    check(retainRecording || result.isSuccess) { "Live microphone audio buffer overflow" }
                },
                onStopped = { dataUrl: String, pcmByteSize: Int ->
                    if (retainRecording) {
                        val base64 = dataUrl.substringAfter("base64,", "")
                        val pcm = Base64.Default.decode(base64)
                        check(pcm.size == pcmByteSize) {
                            "Browser PCM byte count mismatch: reported=$pcmByteSize decoded=${pcm.size}"
                        }
                        val wav = SpeechPcmWav.encode(pcm)
                        log.info { "Browser PCM audio recorder stopped: pcmBytes=${pcm.size} wavBytes=${wav.size}" }
                        stopped.complete(ClientRecordedAudio(wav, SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ))
                    } else {
                        stopped.complete(null)
                    }
                    audioChunkChannel.close()
                },
                onError = { messageKey: String, message: String ->
                    log.warn { "Browser PCM audio recorder error: $message; ${browserAudioDebugInfo()}" }
                    val error = when (messageKey) {
                        "cancelled" -> CancellationException(message)
                        "" -> LocalizedTextException(localizedText("voice.microphoneFailed", "error" to message))
                        else -> LocalizedTextException(localizedText(messageKey))
                    }
                    started.completeExceptionally(error)
                    stopped.completeExceptionally(error)
                    audioChunkChannel.close(error)
                }
            )
            recordingHandle = handle
            started.await()
        } catch (error: Throwable) {
            withContext(NonCancellable) {
                runCatching { cancelBrowserAudioRecording(handle).await() }
            }
            started.completeExceptionally(error)
            stopped.completeExceptionally(error)
            audioChunkChannel.close(error)
            throw error
        }
    }

    suspend fun stopCapture() {
        started.await()
        stopBrowserAudioRecording(recordingHandle)
        stopped.await()
    }

    override suspend fun stop(): ClientRecordedAudio {
        check(retainRecording) { "Streaming audio capture has no retained recording" }
        log.info { "Browser PCM audio recorder stop requested" }
        stopCapture()
        return checkNotNull(stopped.await()) { "Browser recording is missing retained audio" }
    }

    suspend fun cancelCapture() {
        log.info { "Browser PCM audio capture cancel requested" }
        cancelBrowserAudioRecording(recordingHandle).await()
    }

    override fun cancel() {
        log.info { "Browser PCM audio recorder cancel requested" }
        runCatching { cancelBrowserAudioRecording(recordingHandle) }
        val error = IllegalStateException("Browser audio recording cancelled")
        started.completeExceptionally(error)
        stopped.completeExceptionally(error)
        audioChunkChannel.close(error)
    }
}

@JsFun(
    """
    () => {
        const hasNavigator = typeof navigator !== "undefined";
        const mediaDevices = hasNavigator ? navigator.mediaDevices : undefined;
        const secureContext = typeof window !== "undefined" ? window.isSecureContext : false;
        const protocol = typeof location !== "undefined" ? location.protocol : "";
        const host = typeof location !== "undefined" ? location.host : "";
        return "secureContext=" + secureContext +
            " hasMediaDevices=" + !!mediaDevices +
            " hasGetUserMedia=" + !!(mediaDevices && mediaDevices.getUserMedia) +
            " hasAudioContext=" + (typeof AudioContext !== "undefined") +
            " hasAudioWorkletNode=" + (typeof AudioWorkletNode !== "undefined") +
            " hasOfflineAudioContext=" + (typeof OfflineAudioContext !== "undefined") +
            " protocol=" + protocol +
            " host=" + host;
    }
    """
)
private external fun browserAudioDebugInfo(): String

@JsFun(
    """
    () => {
        const managerKey = Symbol.for("com.gromozeka.presentation.BrowserClientAudioRecorder");
        const existingManager = globalThis[managerKey];
        if (existingManager) return existingManager;

        const AudioContextConstructor = globalThis.AudioContext || globalThis.webkitAudioContext;
        const processorName = "gromozeka-pcm-recorder";
        const workletSource = `
            class GromozekaPcmRecorderProcessor extends AudioWorkletProcessor {
                constructor() {
                    super();
                    this.started = false;
                    this.stopped = false;
                    this.pendingChunks = [];
                    this.pendingSamples = 0;
                    this.port.onmessage = event => {
                        if (event.data === "stop") {
                            this.stopped = true;
                            this.flush();
                            this.port.postMessage({ type: "stopped" });
                        }
                    };
                }

                flush() {
                    if (this.pendingSamples === 0) return;
                    const samples = new Float32Array(this.pendingSamples);
                    let offset = 0;
                    for (const chunk of this.pendingChunks) {
                        samples.set(chunk, offset);
                        offset += chunk.length;
                    }
                    this.pendingChunks = [];
                    this.pendingSamples = 0;
                    this.port.postMessage({ type: "samples", samples }, [samples.buffer]);
                }

                process(inputs) {
                    if (this.stopped) return false;
                    const channels = inputs[0];
                    if (!channels || channels.length === 0 || channels[0].length === 0) return true;
                    if (!this.started) {
                        this.started = true;
                        this.port.postMessage({ type: "started" });
                    }

                    const samples = new Float32Array(channels[0].length);
                    if (channels.length === 1) {
                        samples.set(channels[0]);
                    } else {
                        for (const channel of channels) {
                            for (let index = 0; index < samples.length; index++) {
                                samples[index] += channel[index] / channels.length;
                            }
                        }
                    }
                    this.pendingChunks.push(samples);
                    this.pendingSamples += samples.length;
                    if (this.pendingSamples >= 4096) this.flush();
                    return true;
                }
            }
            registerProcessor("gromozeka-pcm-recorder", GromozekaPcmRecorderProcessor);
        `;

        let context = null;
        let contextReady = null;
        let generation = 0;
        const activeRecordings = new Set();

        const createContext = () => {
            if (!AudioContextConstructor) {
                throw Object.assign(new Error("Browser Web Audio API is not available"), { messageKey: "voice.unavailable" });
            }
            const created = new AudioContextConstructor();
            if (!created.audioWorklet) {
                created.close();
                throw Object.assign(new Error("Browser AudioWorklet API is not available"), { messageKey: "voice.unavailable" });
            }
            const moduleUrl = URL.createObjectURL(new Blob([workletSource], { type: "text/javascript" }));
            context = created;
            contextReady = created.audioWorklet.addModule(moduleUrl)
                .finally(() => URL.revokeObjectURL(moduleUrl))
                .then(() => created)
                .catch(async error => {
                    if (context === created) {
                        context = null;
                        contextReady = null;
                    }
                    try { await created.close(); } catch (_) {}
                    throw error;
                });
        };

        const ensureContext = async () => {
            if (!context || context.state === "closed") {
                createContext();
            }
            const selectedContext = context;
            const ready = contextReady;
            const resume = selectedContext.state === "running"
                ? Promise.resolve()
                : selectedContext.resume();
            await Promise.all([ready, resume]);
            return selectedContext;
        };

        const createStreamingResampler = (sourceSampleRate, targetSampleRate) => {
            if (!(sourceSampleRate > 0) || !(targetSampleRate > 0)) {
                throw new Error("Audio sample rates must be positive");
            }
            const sourceSamplesPerOutput = sourceSampleRate / targetSampleRate;
            let inputOffset = 0;
            let nextSourcePosition = 0;
            let previousSample = 0;
            let hasPreviousSample = false;
            return {
                push(samples) {
                    if (!samples || typeof samples.length !== "number" || typeof samples.slice !== "function") {
                        throw new Error("Streaming resampler expects typed-array input");
                    }
                    if (samples.length === 0) return new Float32Array(0);
                    if (sourceSampleRate === targetSampleRate) {
                        inputOffset += samples.length;
                        previousSample = samples[samples.length - 1];
                        hasPreviousSample = true;
                        nextSourcePosition = inputOffset;
                        return samples;
                    }
                    const chunkStart = inputOffset;
                    const chunkEnd = chunkStart + samples.length;
                    const output = [];
                    while (true) {
                        const leftIndex = Math.floor(nextSourcePosition);
                        const fraction = nextSourcePosition - leftIndex;
                        let left;
                        let right;
                        if (leftIndex < chunkStart) {
                            if (!hasPreviousSample || leftIndex !== chunkStart - 1) break;
                            left = previousSample;
                            right = samples[0];
                        } else {
                            if (leftIndex >= chunkEnd) break;
                            left = samples[leftIndex - chunkStart];
                            if (fraction === 0) {
                                right = left;
                            } else {
                                if (leftIndex + 1 >= chunkEnd) break;
                                right = samples[leftIndex + 1 - chunkStart];
                            }
                        }
                        output.push(left + (right - left) * fraction);
                        nextSourcePosition += sourceSamplesPerOutput;
                    }
                    inputOffset = chunkEnd;
                    previousSample = samples[samples.length - 1];
                    hasPreviousSample = true;
                    return Float32Array.from(output);
                }
            };
        };

        const manager = {
            processorName,
            createStreamingResampler,
            begin() {
                generation += 1;
                activeRecordings.add(generation);
                return generation;
            },
            async prepare() {
                if (!context || context.state === "closed") {
                    createContext();
                }
                await contextReady;
                return context;
            },
            ensureContext,
            async release(recordingGeneration) {
                if (!activeRecordings.delete(recordingGeneration) || activeRecordings.size !== 0) return;
                const selectedContext = context;
                if (!selectedContext || selectedContext.state !== "running") return;
                try {
                    await selectedContext.suspend();
                } catch (_) {
                    return;
                }
                if (activeRecordings.size !== 0 && context === selectedContext) {
                    try { await selectedContext.resume(); } catch (_) {}
                }
            }
        };
        globalThis[managerKey] = manager;
        return manager;
    }
    """
)
private external fun createBrowserAudioRecorderManager(): JsAny

@JsFun("(manager) => { manager.prepare().catch(() => {}); }")
private external fun prewarmBrowserAudioRecorder(manager: JsAny)

@JsFun(
    """
    (manager, retainRecording, inputId, onStarted, onChunk, onStopped, onError) => {
        const targetSampleRate = 16000;
        const processorName = manager.processorName;
        const requestedAt = performance.now();
        const recordingGeneration = manager.begin();
        let stream = null;
        let audioContext = null;
        let sourceNode = null;
        let workletNode = null;
        let silentGain = null;
        let streamingResampler = null;
        let startedSignalled = false;
        const chunks = [];
        let chunkPipeline = Promise.resolve();
        let queuedChunks = 0;
        let startupSettledSignalled = false;
        let resolveStartupSettled;
        const startupSettled = new Promise(resolve => { resolveStartupSettled = resolve; });
        const markStartupSettled = () => {
            if (startupSettledSignalled) return;
            startupSettledSignalled = true;
            resolveStartupSettled();
        };
        const handle = {
            state: "starting",
            cancelRequested: false,
            stopRequested: false,
            finalized: false,
            finalizationPromise: null,
            stop: () => {
                if (handle.cancelRequested || handle.finalized || handle.state === "stopping") return;
                handle.stopRequested = true;
                if (handle.state !== "recording" || !workletNode) return;
                handle.state = "stopping";
                workletNode.port.postMessage("stop");
            },
            cancel: () => {
                if (handle.finalizationPromise) return handle.finalizationPromise;
                handle.cancelRequested = true;
                handle.state = "cancelled";
                return fail(Object.assign(new Error("Browser audio recording cancelled"), { messageKey: "cancelled" }));
            }
        };

        const cleanup = async () => {
            try { sourceNode?.disconnect(); } catch (_) {}
            try { workletNode?.disconnect(); } catch (_) {}
            try { silentGain?.disconnect(); } catch (_) {}
            stream?.getTracks().forEach(track => track.stop());
            sourceNode = null;
            workletNode = null;
            silentGain = null;
            stream = null;
            await manager.release(recordingGeneration);
        };

        const fail = error => {
            if (handle.finalizationPromise) return handle.finalizationPromise;
            handle.finalizationPromise = Promise.resolve().then(async () => {
                if (!handle.finalized) {
                    handle.finalized = true;
                    onError(error?.messageKey || (error?.name === "NotAllowedError" ? "client.voice.microphoneDenied" : ""), error?.message || String(error));
                }
                await startupSettled;
                await cleanup();
            });
            return handle.finalizationPromise;
        };

        const concatenate = parts => {
            const size = parts.reduce((total, part) => total + part.length, 0);
            const samples = new Float32Array(size);
            let offset = 0;
            for (const part of parts) {
                samples.set(part, offset);
                offset += part.length;
            }
            return samples;
        };

        const resample = async (samples, sourceSampleRate) => {
            if (samples.length === 0 || sourceSampleRate === targetSampleRate) {
                return samples;
            }
            const outputLength = Math.max(1, Math.round(samples.length * targetSampleRate / sourceSampleRate));
            const context = new OfflineAudioContext(1, outputLength, targetSampleRate);
            const inputBuffer = context.createBuffer(1, samples.length, sourceSampleRate);
            inputBuffer.copyToChannel(samples, 0);
            const input = context.createBufferSource();
            input.buffer = inputBuffer;
            input.connect(context.destination);
            input.start();
            const rendered = await context.startRendering();
            return new Float32Array(rendered.getChannelData(0));
        };

        const toPcm16LittleEndian = samples => {
            const output = new ArrayBuffer(samples.length * 2);
            const view = new DataView(output);
            for (let index = 0; index < samples.length; index++) {
                const sample = Math.max(-1, Math.min(1, samples[index]));
                const value = sample < 0 ? Math.round(sample * 32768) : Math.round(sample * 32767);
                view.setInt16(index * 2, value, true);
            }
            return output;
        };

        const toPcm16BigEndian = samples => {
            const output = new ArrayBuffer(samples.length * 2);
            const view = new DataView(output);
            for (let index = 0; index < samples.length; index++) {
                const sample = Math.max(-1, Math.min(1, samples[index]));
                const value = sample < 0 ? Math.round(sample * 32768) : Math.round(sample * 32767);
                view.setInt16(index * 2, value, false);
            }
            return output;
        };

        const toDataUrl = buffer => new Promise((resolve, reject) => {
            const reader = new FileReader();
            reader.onloadend = () => resolve(String(reader.result || ""));
            reader.onerror = () => reject(Object.assign(reader.error || new Error("Failed to read browser PCM audio"), { messageKey: "client.voice.audioReadFailedGeneric" }));
            reader.readAsDataURL(new Blob([buffer], { type: "application/octet-stream" }));
        });

        const finish = () => {
            if (handle.finalizationPromise) return handle.finalizationPromise;
            if (handle.finalized || handle.cancelRequested) return Promise.resolve();
            handle.finalizationPromise = Promise.resolve().then(async () => {
                handle.finalized = true;
                try {
                    await startupSettled;
                    const sourceSampleRate = audioContext.sampleRate;
                    await cleanup();
                    await chunkPipeline;
                    if (!retainRecording) {
                        onStopped("", 0);
                        return;
                    }
                    const samples = concatenate(chunks);
                    const resampled = await resample(samples, sourceSampleRate);
                    const pcm = toPcm16LittleEndian(resampled);
                    const dataUrl = await toDataUrl(pcm);
                    onStopped(dataUrl, pcm.byteLength);
                } catch (error) {
                    onError(error?.messageKey || (error?.name === "NotAllowedError" ? "client.voice.microphoneDenied" : ""), error?.message || String(error));
                }
            });
            return handle.finalizationPromise;
        };

        (async () => {
            let startupError = null;
            try {
                if (!navigator.mediaDevices?.getUserMedia) {
                    throw Object.assign(new Error("Browser microphone API is not available"), { messageKey: "voice.unavailable" });
                }
                if (typeof AudioWorkletNode === "undefined") {
                    throw Object.assign(new Error("Browser AudioWorklet API is not available"), { messageKey: "voice.unavailable" });
                }
                if (typeof OfflineAudioContext === "undefined") {
                    throw Object.assign(new Error("Browser offline audio rendering API is not available"), { messageKey: "voice.unavailable" });
                }
                if (handle.cancelRequested) return;

                const contextReady = manager.ensureContext().then(preparedContext => {
                    audioContext = preparedContext;
                });
                const streamReady = navigator.mediaDevices.getUserMedia({
                    audio: {
                        ...(inputId ? { deviceId: { exact: inputId } } : {}),
                        channelCount: 1,
                        echoCancellation: true,
                        noiseSuppression: true,
                        autoGainControl: true
                    }
                }).then(capturedStream => {
                    stream = capturedStream;
                    if (handle.finalized || handle.cancelRequested) {
                        stream.getTracks().forEach(track => track.stop());
                        stream = null;
                    }
                });
                const acquisitionResults = await Promise.allSettled([streamReady, contextReady]);
                const acquisitionFailure = acquisitionResults.find(result => result.status === "rejected");
                if (acquisitionFailure) throw acquisitionFailure.reason;
                if (handle.cancelRequested) return;

                sourceNode = audioContext.createMediaStreamSource(stream);
                workletNode = new AudioWorkletNode(audioContext, processorName);
                streamingResampler = manager.createStreamingResampler(audioContext.sampleRate, targetSampleRate);
                silentGain = audioContext.createGain();
                silentGain.gain.value = 0;

                workletNode.port.onmessage = event => {
                    if (event.data?.type === "started") {
                        if (!handle.finalized && !handle.cancelRequested && !startedSignalled) {
                            startedSignalled = true;
                            onStarted(performance.now() - requestedAt);
                        }
                    } else if (event.data?.type === "samples") {
                        if (handle.finalized || handle.cancelRequested) return;
                        if (!retainRecording && queuedChunks >= 32) {
                            fail(Object.assign(new Error("Live audio processing buffer overflow"), { messageKey: "interpreter.audioBacklog" }));
                            return;
                        }
                        if (retainRecording) chunks.push(event.data.samples);
                        queuedChunks += 1;
                        const samples = event.data.samples;
                        chunkPipeline = chunkPipeline
                            .then(async () => {
                                const resampled = streamingResampler.push(samples);
                                if (resampled.length === 0) return;
                                const pcm = toPcm16BigEndian(resampled);
                                const dataUrl = await toDataUrl(pcm);
                                onChunk(dataUrl, pcm.byteLength);
                            })
                            .finally(() => { queuedChunks -= 1; })
                            .catch(error => {
                                fail(error);
                                throw error;
                            });
                    } else if (event.data?.type === "stopped") {
                        if (!handle.cancelRequested) finish();
                    }
                };
                workletNode.onprocessorerror = () => fail(Object.assign(new Error("Browser PCM audio processor failed"), { messageKey: "client.voice.audioProcessorFailed" }));

                sourceNode.connect(workletNode);
                workletNode.connect(silentGain);
                silentGain.connect(audioContext.destination);
                if (handle.cancelRequested) return;

                handle.state = "recording";
                if (handle.stopRequested) {
                    handle.stop();
                }
            } catch (error) {
                startupError = error;
            } finally {
                markStartupSettled();
            }
            if (startupError != null) await fail(startupError);
        })();
        return handle;
    }
    """
)
private external fun startBrowserAudioRecording(
    manager: JsAny,
    retainRecording: Boolean,
    inputId: String,
    onStarted: (Double) -> Unit,
    onChunk: (String, Int) -> Unit,
    onStopped: (String, Int) -> Unit,
    onError: (String, String) -> Unit,
): JsAny?

@JsFun("(handle) => handle?.stop()")
private external fun stopBrowserAudioRecording(handle: JsAny?)

@JsFun("(handle) => handle?.cancel() || Promise.resolve()")
private external fun cancelBrowserAudioRecording(handle: JsAny?): Promise<JsAny?>
