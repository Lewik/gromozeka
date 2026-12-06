package com.gromozeka.worker

import com.gromozeka.domain.model.SpeechAudioFormat
import com.gromozeka.domain.model.AudioInput
import com.gromozeka.shared.audio.JvmAudioInputHardware
import com.gromozeka.shared.audio.SpeechPcmWav
import java.io.ByteArrayOutputStream
import java.util.concurrent.atomic.AtomicBoolean
import javax.sound.sampled.AudioFormat
import javax.sound.sampled.TargetDataLine
import klog.KLoggers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

internal object JvmWorkerAudioHardware {
    private val log = KLoggers.logger(this)
    private val format = AudioFormat(16_000f, 16, 1, true, false)

    fun inputs(): List<AudioInput> = runCatching { discoverInputs() }
        .onFailure { error ->
            log.warn(error) { "Worker audio input discovery failed: ${error.message}" }
        }
        .getOrDefault(emptyList())

    private fun discoverInputs(): List<AudioInput> = buildList {
        if (JvmAudioInputHardware.supportsDefault(format)) add(AudioInput.SystemDefault)
        JvmAudioInputHardware.inputs(format).forEach { input ->
            add(AudioInput(AudioInput.Id(input.id), input.displayName))
        }
    }

    suspend fun start(
        scope: CoroutineScope,
        inputId: AudioInput.Id,
    ): WorkerAudioCaptureSession = withContext(Dispatchers.IO) {
        val line = JvmAudioInputHardware.open(
            format,
            if (inputId == AudioInput.SystemDefault.id) null else inputId.value,
        )
        try {
            line.open(format)
            line.start()
            WorkerAudioCaptureSession(scope, line).also(WorkerAudioCaptureSession::start)
        } catch (error: Throwable) {
            runCatching { line.close() }
            throw error
        }
    }
}

internal class WorkerAudioCaptureSession(
    private val scope: CoroutineScope,
    private val line: TargetDataLine,
) {
    private val stopping = AtomicBoolean(false)
    private val rawAudio = ByteArrayOutputStream()
    private lateinit var recordingJob: Deferred<Unit>

    fun start() {
        recordingJob = scope.async(Dispatchers.IO) {
            val chunk = ByteArray(2_048)
            while (isActive && !stopping.get()) {
                val count = try {
                    line.read(chunk, 0, chunk.size)
                } catch (error: Throwable) {
                    if (stopping.get()) break
                    throw error
                }
                if (count > 0) rawAudio.write(chunk, 0, count)
            }
        }
    }

    suspend fun stop(): CapturedWorkerAudio {
        closeLine()
        recordingJob.await()
        val wav = SpeechPcmWav.encode(rawAudio.toByteArray())
        return CapturedWorkerAudio(wav, SpeechAudioFormat.WAV_PCM_S16LE_MONO_16_KHZ)
    }

    suspend fun cancel() {
        closeLine()
        recordingJob.join()
    }

    private fun closeLine() {
        if (!stopping.compareAndSet(false, true)) return
        runCatching { line.stop() }
        runCatching { line.close() }
    }
}

internal data class CapturedWorkerAudio(
    val bytes: ByteArray,
    val format: SpeechAudioFormat,
)
