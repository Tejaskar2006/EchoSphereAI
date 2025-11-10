package com.example.aivoiceassistant

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.MediaRecorder
import android.util.Log
import androidx.core.content.ContextCompat
import ai.picovoice.porcupine.Porcupine
import ai.picovoice.porcupine.PorcupineException
import androidx.annotation.RequiresPermission
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Robust WakeWordManager
 *
 * Improvements vs. original:
 * - Permission check uses ContextCompat and early return with log
 * - Porcupine init errors are logged; start/stop are idempotent
 * - Worker thread is interruptible; stop() interrupts + joins with timeout
 * - Uses AudioRecord state checks and safe release
 * - Defensive null checks and additional logging for debugging mic init issues
 */
class WakeWordManager(
    private val context: Context,
    accessKey: String,
    private val onWakeWordDetected: () -> Unit,
    private val builtInKeyword: Porcupine.BuiltInKeyword,
    private var sensitivity: Float = 0.5f
) {
    companion object {
        private const val TAG = "WakeWordManager"
    }

    @Volatile
    private var porcupine: Porcupine? = null

    @Volatile
    private var audioRecord: AudioRecord? = null

    private var processingThread: Thread? = null
    private val isListening = AtomicBoolean(false)

    init {
        try {
            porcupine = Porcupine.Builder()
                .setAccessKey(accessKey)
                .setKeyword(builtInKeyword)
                .setSensitivity(sensitivity)
                .build(context)
            Log.i(TAG, "Porcupine initialized (sampleRate=${porcupine?.sampleRate}, frameLength=${porcupine?.frameLength})")
        } catch (e: PorcupineException) {
            porcupine = null
            Log.e(TAG, "Porcupine init error: ${e.message}", e)
        } catch (e: Exception) {
            porcupine = null
            Log.e(TAG, "Unexpected error during Porcupine init: ${e.message}", e)
        }
    }

    /**
     * Start listening for the wake word.
     * Safe to call repeatedly (idempotent).
     */
    fun start() {
        if (porcupine == null) {
            Log.e(TAG, "start(): Porcupine not initialized; cannot start")
            return
        }

        // Check RECORD_AUDIO permission
        val hasPermission = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (!hasPermission) {
            Log.e(TAG, "start(): Record audio permission not granted")
            return
        }

        if (processingThread != null && processingThread!!.isAlive) {
            Log.i(TAG, "start(): processingThread already running")
            return
        }

        isListening.set(true)

        processingThread = Thread {
            android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
            try {
                readAudio()
            } catch (t: Throwable) {
                Log.e(TAG, "Exception in audio processing thread: ${t.message}", t)
            } finally {
                // ensure cleanup
                stopInternal()
                Log.i(TAG, "Audio processing thread exiting")
            }
        }.apply {
            name = "WakeWord-Processing"
            start()
        }

        Log.i(TAG, "WakeWordManager.start() requested - processing thread started")
    }

    /**
     * Stop listening. This will interrupt the thread and release audio resources.
     */
    fun stop() {
        if (!isListening.get()) {
            Log.i(TAG, "stop(): not currently listening")
        }
        isListening.set(false)

        // Interrupt & join the processing thread to stop promptly
        try {
            processingThread?.interrupt()
        } catch (e: Exception) {
            Log.w(TAG, "stop(): failed to interrupt processing thread: ${e.message}", e)
        }

        try {
            processingThread?.join(500)
        } catch (ie: InterruptedException) {
            Thread.currentThread().interrupt()
            Log.w(TAG, "stop(): interrupted while waiting for thread join")
        } finally {
            processingThread = null
        }

        // Release audio and porcupine resources
        stopInternal()
        Log.i(TAG, "WakeWordManager stopped")
    }

    /**
     * Delete resources permanently (used in service teardown).
     */
    fun delete() {
        stop()
        try {
            porcupine?.delete()
        } catch (e: Exception) {
            Log.w(TAG, "delete(): error deleting Porcupine: ${e.message}", e)
        } finally {
            porcupine = null
        }
    }

    /**
     * Internal cleanup for audio and porcupine resources.
     */
    private fun stopInternal() {
        try {
            audioRecord?.let { ar ->
                try {
                    if (ar.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                        ar.stop()
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "stopInternal: failed to stop AudioRecord: ${e.message}", e)
                }

                try {
                    ar.release()
                } catch (e: Exception) {
                    Log.w(TAG, "stopInternal: failed to release AudioRecord: ${e.message}", e)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "stopInternal: unexpected error during audio cleanup: ${e.message}", e)
        } finally {
            audioRecord = null
        }
    }

    @RequiresPermission(Manifest.permission.RECORD_AUDIO)
    private fun readAudio() {
        val localPorcupine = porcupine ?: run {
            Log.e(TAG, "readAudio(): porcupine is null")
            return
        }

        val sampleRate = try {
            localPorcupine.sampleRate
        } catch (e: Exception) {
            Log.e(TAG, "readAudio(): failed to get sampleRate: ${e.message}", e)
            return
        }

        val frameLength = try {
            localPorcupine.frameLength
        } catch (e: Exception) {
            Log.e(TAG, "readAudio(): failed to get frameLength: ${e.message}", e)
            return
        }

        val minBuffer = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val bufferSize = maxOf(minBuffer, frameLength * 2)

        try {
            audioRecord = AudioRecord(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                sampleRate,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                bufferSize
            )
        } catch (e: Exception) {
            Log.e(TAG, "readAudio(): AudioRecord construction failed: ${e.message}", e)
            stopInternal()
            return
        }

        if (audioRecord?.state != AudioRecord.STATE_INITIALIZED) {
            Log.e(TAG, "readAudio(): AudioRecord not initialized (state=${audioRecord?.state})")
            stopInternal()
            return
        }

        try {
            audioRecord?.startRecording()
            Log.i(TAG, "readAudio(): AudioRecord started (bufferSize=$bufferSize)")
        } catch (se: SecurityException) {
            Log.e(TAG, "readAudio(): AudioRecord.startRecording() security exception: ${se.message}", se)
            stopInternal()
            return
        } catch (e: Exception) {
            Log.e(TAG, "readAudio(): AudioRecord.startRecording() unexpected exception: ${e.message}", e)
            stopInternal()
            return
        }

        val pcm = ShortArray(frameLength)

        try {
            while (isListening.get() && !Thread.currentThread().isInterrupted && porcupine != null) {
                val read = try {
                    audioRecord?.read(pcm, 0, pcm.size) ?: -1
                } catch (e: Exception) {
                    Log.e(TAG, "readAudio(): AudioRecord.read() failed: ${e.message}", e)
                    break
                }

                if (read < 0) {
                    Log.w(TAG, "readAudio(): AudioRecord.read returned $read")
                    break
                }

                try {
                    val keywordIndex = porcupine!!.process(pcm)
                    if (keywordIndex >= 0) {
                        Log.i(TAG, "readAudio(): wake word detected (index=$keywordIndex)")
                        try {
                            // Pause listening briefly to avoid repeated triggers
                            isListening.set(false)
                            onWakeWordDetected()
                        } catch (cb: Exception) {
                            Log.w(TAG, "readAudio(): exception in onWakeWordDetected callback: ${cb.message}", cb)
                        } finally {
                            // If caller expects continuous listening after overlay, they should call start() again
                        }
                    }
                } catch (pe: PorcupineException) {
                    Log.e(TAG, "readAudio(): Porcupine.process() threw: ${pe.message}", pe)
                    break
                } catch (e: Exception) {
                    Log.e(TAG, "readAudio(): unexpected processing error: ${e.message}", e)
                }
            }
        } finally {
            Log.i(TAG, "readAudio(): exiting loop, cleaning resources")
            stopInternal()
        }
    }
}
