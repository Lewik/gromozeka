@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package com.gromozeka.presentation.services

import com.gromozeka.domain.model.AudioInput
import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.presentation.services.translation.LocalizedTextException
import com.gromozeka.presentation.services.translation.localizedText
import com.gromozeka.shared.audio.SpeechPcmWav
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.get
import kotlinx.coroutines.CancellableContinuation
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.consumeAsFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt
import platform.AVFAudio.AVAudioEngine
import platform.AVFAudio.AVAudioFormat
import platform.AVFAudio.AVAudioInputNode
import platform.AVFAudio.AVAudioPCMBuffer
import platform.AVFAudio.AVAudioPCMFormatFloat32
import platform.AVFAudio.AVAudioPCMFormatInt16
import platform.AVFAudio.AVAudioSession
import platform.AVFAudio.AVAudioSessionCategoryRecord
import platform.AVFAudio.AVAudioSessionRecordPermissionGranted
import platform.AVFAudio.AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation
import platform.AVFAudio.setActive
import platform.Foundation.NSLock

@OptIn(ExperimentalForeignApi::class)
class IosClientAudioRecorder : ClientAudioRecorder {
    private val startMutex = Mutex()
    private val activeSessionLock = NSLock()
    private var activeSession: IosClientAudioRecordingSession? = null

    override val supportsStreamingAudioChunks: Boolean = true

    override suspend fun isMicrophonePermissionGranted(): Boolean =
        AVAudioSession.sharedInstance().recordPermission == AVAudioSessionRecordPermissionGranted

    override suspend fun requestMicrophonePermission(): Boolean {
        if (isMicrophonePermissionGranted()) return true
        return requestSystemMicrophonePermission() && isMicrophonePermissionGranted()
    }

    override suspend fun start(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioRecordingSession {
        require(inputId == AudioInput.SystemDefault.id) { "iOS microphone selection is not supported" }
        return startSession(scope, retainRecording = true)
    }

    override suspend fun startStreaming(scope: CoroutineScope, inputId: AudioInput.Id): ClientAudioCaptureSession {
        require(inputId == AudioInput.SystemDefault.id) { "iOS microphone selection is not supported" }
        val session = startSession(scope, retainRecording = false)
        return object : ClientAudioCaptureSession {
            override val audioChunks: Flow<ByteArray> = session.audioChunks
            override suspend fun stop() = session.stopCapture()
            override suspend fun cancel() = withContext(NonCancellable) { session.stopCapture() }
        }
    }

    private suspend fun startSession(
        scope: CoroutineScope,
        retainRecording: Boolean,
    ): IosClientAudioRecordingSession = startMutex.withLock {
        check(scope.isActive) { "iOS audio recording scope is not active" }
        activeSessionLock.withLock {
            check(activeSession == null) { "iOS audio recording is already active" }
        }
        ensureMicrophonePermission()
        check(scope.isActive) { "iOS audio recording scope is not active" }
        configureAudioSession()

        var createdSession: IosClientAudioRecordingSession? = null
        try {
            val engine = AVAudioEngine()
            val inputNode = engine.inputNode
            val inputFormat = inputNode.outputFormatForBus(INPUT_BUS)
            validateInputFormat(inputFormat)
            lateinit var session: IosClientAudioRecordingSession
            session = IosClientAudioRecordingSession(
                engine = engine,
                inputNode = inputNode,
                inputFormat = inputFormat,
                scope = scope,
                retainRecording = retainRecording,
                onFinished = {
                    activeSessionLock.withLock {
                        if (activeSession === session) activeSession = null
                    }
                },
            )
            createdSession = session
            check(scope.isActive) { "iOS audio recording scope is not active" }
            activeSessionLock.withLock {
                check(activeSession == null) { "iOS audio recording is already active" }
                activeSession = session
            }
            session.start()
            session
        } catch (error: Throwable) {
            createdSession?.abortStart(error) ?: deactivateAudioSession()
            throw error
        }
    }

    private suspend fun ensureMicrophonePermission() {
        if (!requestMicrophonePermission()) {
            throw LocalizedTextException(localizedText("client.voice.microphoneDenied"))
        }
    }

    private suspend fun requestSystemMicrophonePermission(): Boolean =
        suspendCancellableCoroutine { continuation: CancellableContinuation<Boolean> ->
            AVAudioSession.sharedInstance().requestRecordPermission { granted ->
                if (continuation.isActive) continuation.resume(granted) { _, _, _ -> }
            }
        }

    private fun configureAudioSession() {
        val session = AVAudioSession.sharedInstance()
        session.setCategory(AVAudioSessionCategoryRecord, null)
        if (!session.setActive(active = true, error = null)) {
            throw LocalizedTextException(localizedText("client.voice.microphoneInitializationFailed"))
        }
    }

    private fun validateInputFormat(format: AVAudioFormat) {
        if (format.sampleRate <= 0.0 || format.channelCount == 0u) {
            throw LocalizedTextException(localizedText("client.voice.microphoneFormatUnsupported"))
        }
        if (format.commonFormat != AVAudioPCMFormatFloat32 && format.commonFormat != AVAudioPCMFormatInt16) {
            throw LocalizedTextException(localizedText("client.voice.microphoneFormatUnsupported"))
        }
    }

    private companion object {
        const val INPUT_BUS = 0uL
    }
}

@OptIn(ExperimentalForeignApi::class)
private class IosClientAudioRecordingSession(
    private val engine: AVAudioEngine,
    private val inputNode: AVAudioInputNode,
    private val inputFormat: AVAudioFormat,
    private val scope: CoroutineScope,
    private val retainRecording: Boolean,
    private val onFinished: () -> Unit,
) : ClientAudioRecordingSession {
    private val stateLock = NSLock()
    private val audioChannel = Channel<ByteArray>(if (retainRecording) Channel.UNLIMITED else STREAMING_BUFFER_CHUNKS)
    private val cleanupCompleted = CompletableDeferred<Unit>()
    private val resampler = StreamingLinearPcm16Resampler(inputFormat.sampleRate)
    private val retainedPcm = mutableListOf<ByteArray>()
    private var terminationRequested = false
    private var terminalFailure: Throwable? = null
    private var tapInstalled = false

    override val audioChunks: Flow<ByteArray> = audioChannel.consumeAsFlow()

    fun start() {
        inputNode.installTapOnBus(
            bus = INPUT_BUS,
            bufferSize = (inputFormat.sampleRate * TAP_BUFFER_DURATION_SECONDS).roundToInt().toUInt(),
            format = inputFormat,
        ) { buffer, _ -> buffer?.let(::accept) }
        tapInstalled = true
        engine.prepare()
        if (!engine.startAndReturnError(null)) {
            throw LocalizedTextException(localizedText("client.voice.microphoneInitializationFailed"))
        }
    }

    fun abortStart(error: Throwable) {
        if (requestTermination(error)) cleanup()
    }

    suspend fun stopCapture() {
        if (requestTermination(error = null)) cleanup()
        cleanupCompleted.await()
        currentFailure()?.let { throw it }
    }

    override suspend fun stop(): ClientRecordedAudio {
        check(retainRecording) { "Streaming audio capture has no retained recording" }
        stopCapture()
        val pcmLittleEndian = stateLock.withLock { retainedPcm.concatenate() }
        return ClientRecordedAudio(
            data = SpeechPcmWav.encode(pcmLittleEndian),
            format = SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ,
        )
    }

    override fun cancel() {
        if (requestTermination(error = null)) scheduleCleanup()
    }

    private fun accept(buffer: AVAudioPCMBuffer) {
        var shouldCleanup = false
        stateLock.lock()
        try {
            if (terminationRequested) return
            val samples = buffer.readMonoSamples()
            val pcm = resampler.resample(samples)
            if (pcm.isEmpty()) return
            if (retainRecording) retainedPcm += pcm.toPcm16LittleEndian()
            check(audioChannel.trySend(pcm.toPcm16BigEndian()).isSuccess) {
                "iOS microphone audio buffer overflow"
            }
        } catch (error: Throwable) {
            if (!terminationRequested) {
                terminationRequested = true
                terminalFailure = error
                shouldCleanup = true
            }
        } finally {
            stateLock.unlock()
        }
        if (shouldCleanup) scheduleCleanup()
    }

    private fun requestTermination(error: Throwable?): Boolean = stateLock.withLock {
        if (terminationRequested) {
            if (terminalFailure == null && error != null) terminalFailure = error
            false
        } else {
            terminationRequested = true
            terminalFailure = error
            true
        }
    }

    private fun scheduleCleanup() {
        scope.launch(Dispatchers.Main.immediate + NonCancellable) { cleanup() }
    }

    private fun cleanup() {
        try {
            if (tapInstalled) {
                inputNode.removeTapOnBus(INPUT_BUS)
                tapInstalled = false
            }
            engine.stop()
            engine.reset()
            deactivateAudioSession()
        } catch (error: Throwable) {
            stateLock.withLock {
                if (terminalFailure == null) terminalFailure = error
            }
        } finally {
            val failure = currentFailure()
            failure?.let(audioChannel::close) ?: audioChannel.close()
            try {
                onFinished()
            } finally {
                cleanupCompleted.complete(Unit)
            }
        }
    }

    private fun currentFailure(): Throwable? = stateLock.withLock { terminalFailure }

    private fun AVAudioPCMBuffer.readMonoSamples(): FloatArray {
        check(format.sampleRate == inputFormat.sampleRate) {
            "iOS microphone sample rate changed during capture: ${format.sampleRate}"
        }
        val frameCount = frameLength.toInt()
        if (frameCount == 0) return FloatArray(0)
        val channelCount = format.channelCount.toInt()
        check(channelCount > 0) { "iOS microphone returned an empty channel layout" }
        val sampleStride = stride.toInt()
        check(sampleStride > 0) { "iOS microphone returned an invalid sample stride" }

        return when (format.commonFormat) {
            AVAudioPCMFormatFloat32 -> {
                val channels = checkNotNull(floatChannelData) { "iOS microphone float samples are unavailable" }
                FloatArray(frameCount) { frame ->
                    var sum = 0.0f
                    repeat(channelCount) { channel ->
                        sum += checkNotNull(channels[channel])[frame * sampleStride]
                    }
                    sum / channelCount
                }
            }

            AVAudioPCMFormatInt16 -> {
                val channels = checkNotNull(int16ChannelData) { "iOS microphone PCM16 samples are unavailable" }
                FloatArray(frameCount) { frame ->
                    var sum = 0.0f
                    repeat(channelCount) { channel ->
                        sum += checkNotNull(channels[channel])[frame * sampleStride] / 32_768.0f
                    }
                    sum / channelCount
                }
            }

            else -> error("Unsupported iOS microphone common format: ${format.commonFormat}")
        }
    }

    private fun List<ByteArray>.concatenate(): ByteArray {
        val result = ByteArray(sumOf { it.size })
        var offset = 0
        forEach { chunk ->
            chunk.copyInto(result, destinationOffset = offset)
            offset += chunk.size
        }
        return result
    }

    private companion object {
        const val INPUT_BUS = 0uL
        const val TAP_BUFFER_DURATION_SECONDS = 0.1
        const val STREAMING_BUFFER_CHUNKS = 64
    }
}

private fun deactivateAudioSession() {
    AVAudioSession.sharedInstance().setActive(
        active = false,
        withOptions = AVAudioSessionSetActiveOptionNotifyOthersOnDeactivation,
        error = null,
    )
}

private inline fun <T> NSLock.withLock(block: () -> T): T {
    lock()
    return try {
        block()
    } finally {
        unlock()
    }
}
