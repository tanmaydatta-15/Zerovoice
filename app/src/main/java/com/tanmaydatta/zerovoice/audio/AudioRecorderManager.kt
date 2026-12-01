package com.tanmaydatta.zerovoice.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min
import kotlin.math.sqrt

class AudioRecorderManager(
    private val context: Context,
    private val scope: CoroutineScope,
) {

    private val _amplitude = MutableStateFlow(0f)
    val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    private val recordingFlag = AtomicBoolean(false)
    private var recordJob: Job? = null

    val isRecording: Boolean
        get() = recordingFlag.get()

    fun hasRecordPermission(): Boolean {
        return ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
    }

    @SuppressLint("MissingPermission")
    fun startRecording(
        autoStopOnSilence: Boolean,
        onChunkReady: (pcmData: FloatArray, isFinalChunk: Boolean) -> Unit,
        onError: (String) -> Unit,
    ): Boolean {
        if (!hasRecordPermission()) {
            onError("Microphone permission not granted")
            return false
        }
        if (!recordingFlag.compareAndSet(false, true)) {
            return false
        }

        _amplitude.value = 0f
        _elapsedMs.value = 0L

        recordJob = scope.launch(Dispatchers.IO) {
            var recorder: AudioRecord? = null
            try {
                val minBufBytes = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE_HZ,
                    CHANNEL_CONFIG,
                    AUDIO_ENCODING,
                )
                if (minBufBytes == AudioRecord.ERROR || minBufBytes == AudioRecord.ERROR_BAD_VALUE) {
                    throw IllegalStateException("AudioRecord does not support 16kHz mono PCM on this device")
                }

                // Allocate a comfortable ring buffer (~200 ms minimum) so no frames drop on chunk splits
                val bufferSizeBytes = maxOf(minBufBytes * 2, READ_FRAME_SAMPLES * 2 * 4)
                recorder = createAudioRecord(bufferSizeBytes)
                if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                    throw IllegalStateException("Failed to initialize AudioRecord")
                }

                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("AudioRecord could not enter recording state")
                }

                val readBuffer = ShortArray(READ_FRAME_SAMPLES)
                // Pre-allocated chunk buffer up to 29 seconds (Whistle max window is 30s)
                var pcmAccum = FloatArray(MAX_WINDOW_SAMPLES)
                var accumOffset = 0

                val sessionStartMs = System.currentTimeMillis()
                var speechDetected = false
                var lastSpeechMs = sessionStartMs
                var smoothedRms = 0f

                while (isActive && recordingFlag.get()) {
                    val readCount = recorder.read(readBuffer, 0, readBuffer.size)
                    if (readCount < 0) {
                        Log.w(TAG, "AudioRecord.read returned error code $readCount")
                        break
                    }
                    if (readCount == 0) {
                        continue
                    }

                    // Convert 16-bit PCM shorts to normalized [-1.0, 1.0] float32 & compute frame RMS
                    var sumSquares = 0.0
                    var srcIdx = 0
                    while (srcIdx < readCount) {
                        val remainingCapacity = MAX_WINDOW_SAMPLES - accumOffset
                        val copyCount = min(readCount - srcIdx, remainingCapacity)

                        for (i in 0 until copyCount) {
                            val normalized = (readBuffer[srcIdx + i] / 32768.0f).coerceIn(-1.0f, 1.0f)
                            pcmAccum[accumOffset + i] = normalized
                            sumSquares += normalized * normalized
                        }
                        accumOffset += copyCount
                        srcIdx += copyCount

                        // Reached Whistle's 29-second safety ceiling: emit chunk immediately without dropping audio
                        if (accumOffset >= MAX_WINDOW_SAMPLES) {
                            val completedChunk = pcmAccum.copyOf(accumOffset)
                            pcmAccum = FloatArray(MAX_WINDOW_SAMPLES)
                            accumOffset = 0
                            withContext(Dispatchers.Main.immediate) {
                                onChunkReady(completedChunk, false)
                            }
                        }
                    }

                    val frameRms = sqrt(sumSquares / readCount.toDouble()).toFloat()
                    // Boost speech-range RMS into [0..1] for responsive visual pulse feedback
                    val visualLevel = (frameRms * 5.2f).coerceIn(0f, 1f)
                    smoothedRms = smoothedRms * 0.65f + visualLevel * 0.35f
                    _amplitude.value = smoothedRms

                    val nowMs = System.currentTimeMillis()
                    _elapsedMs.value = nowMs - sessionStartMs

                    if (frameRms >= VOICE_ACTIVITY_RMS_THRESHOLD) {
                        speechDetected = true
                        lastSpeechMs = nowMs
                    }

                    if (autoStopOnSilence) {
                        val silenceElapsed = nowMs - lastSpeechMs
                        val totalElapsed = nowMs - sessionStartMs
                        val shouldStopAfterSpeech = speechDetected && silenceElapsed >= SILENCE_AUTO_STOP_MS
                        val shouldStopNoInitialSpeech = !speechDetected && totalElapsed >= INITIAL_NO_SPEECH_TIMEOUT_MS
                        if (shouldStopAfterSpeech || shouldStopNoInitialSpeech) {
                            recordingFlag.set(false)
                            break
                        }
                    }
                }

                // Emit remaining audio cleanly upon stop
                val finalChunk = if (accumOffset >= MIN_TRANSCRIBABLE_SAMPLES) {
                    pcmAccum.copyOf(accumOffset)
                } else {
                    FloatArray(0)
                }
                withContext(Dispatchers.Main.immediate) {
                    onChunkReady(finalChunk, true)
                }
            } catch (_: CancellationException) {
                // Recording cancelled cleanly (e.g., IME hidden or destroyed)
            } catch (e: Exception) {
                Log.e(TAG, "Audio recording error", e)
                withContext(Dispatchers.Main.immediate) {
                    onError(e.message ?: "Microphone capture error")
                }
            } finally {
                recordingFlag.set(false)
                _amplitude.value = 0f
                try {
                    recorder?.let { rec ->
                        if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                            rec.stop()
                        }
                        rec.release()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Error releasing AudioRecord", e)
                }
            }
        }
        return true
    }

    fun stopRecording() {
        recordingFlag.set(false)
    }

    fun cancelImmediately() {
        recordingFlag.set(false)
        recordJob?.cancel()
        recordJob = null
        _amplitude.value = 0f
        _elapsedMs.value = 0L
    }

    @SuppressLint("MissingPermission")
    private fun createAudioRecord(bufferSizeBytes: Int): AudioRecord {
        val primary = AudioRecord(
            MediaRecorder.AudioSource.VOICE_RECOGNITION,
            SAMPLE_RATE_HZ,
            CHANNEL_CONFIG,
            AUDIO_ENCODING,
            bufferSizeBytes,
        )
        if (primary.state == AudioRecord.STATE_INITIALIZED) {
            return primary
        }
        primary.release()
        Log.w(TAG, "VOICE_RECOGNITION source unavailable; falling back to MIC")
        return AudioRecord(
            MediaRecorder.AudioSource.MIC,
            SAMPLE_RATE_HZ,
            CHANNEL_CONFIG,
            AUDIO_ENCODING,
            bufferSizeBytes,
        )
    }

    companion object {
        private const val TAG = "AudioRecorderManager"
        const val SAMPLE_RATE_HZ = 16_000
        const val CHANNEL_CONFIG = AudioFormat.CHANNEL_IN_MONO
        const val AUDIO_ENCODING = AudioFormat.ENCODING_PCM_16BIT

        // 40 ms chunks at 16 kHz = 640 samples -> 25 FPS RMS updates
        private const val READ_FRAME_SAMPLES = 640

        // Whistle max window is 30 seconds; auto-split cleanly at 29 seconds without dropping words
        const val MAX_WINDOW_SECONDS = 29
        const val MAX_WINDOW_SAMPLES = SAMPLE_RATE_HZ * MAX_WINDOW_SECONDS

        // Ignore ultra-short accidental taps (< 180 ms)
        private const val MIN_TRANSCRIBABLE_SAMPLES = SAMPLE_RATE_HZ * 18 / 100

        // Auto-stop after 1.8 seconds of trailing silence in Tap-to-Speak mode
        const val SILENCE_AUTO_STOP_MS = 1_800L
        private const val INITIAL_NO_SPEECH_TIMEOUT_MS = 6_000L
        private const val VOICE_ACTIVITY_RMS_THRESHOLD = 0.018f
    }
}
