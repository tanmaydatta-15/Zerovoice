package com.tanmaydatta.zerovoice.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

sealed class TranscriptionResult {
    data class Success(val text: String, val elapsedMs: Long) : TranscriptionResult()
    data object Empty : TranscriptionResult()
    data object ModelMissing : TranscriptionResult()
    data object EngineNotLinked : TranscriptionResult()
    data class Error(val message: String) : TranscriptionResult()
}

class WhistleEngine private constructor() {

    private val lifecycleMutex = Mutex()

    @Volatile
    private var nativeHandle: Long = 0L

    @Volatile
    private var loadedModelPath: String? = null

    external fun initModel(modelPath: String): Long
    external fun transcribePcm(handle: Long, pcmData: FloatArray, language: String): String
    external fun releaseModel(handle: Long)
    external fun isNativeEngineLinked(): Boolean

    fun isLibraryLoaded(): Boolean = nativeLibraryLoaded

    fun isNeedleCompiledIn(): Boolean {
        if (!nativeLibraryLoaded) return false
        return try {
            isNativeEngineLinked()
        } catch (e: UnsatisfiedLinkError) {
            Log.e(TAG, "Native engine symbol query failed", e)
            false
        }
    }

    suspend fun ensureInitialized(context: Context): ModelStatus = lifecycleMutex.withLock {
        val status = ModelStorageManager.ensureModelPrepared(context)
        if (status !is ModelStatus.Ready) {
            return@withLock status
        }

        val targetPath = status.modelFile.absolutePath
        if (nativeHandle != 0L && loadedModelPath == targetPath) {
            return@withLock status
        }

        if (!nativeLibraryLoaded) {
            return@withLock ModelStatus.Error("Native JNI library libzerovoice_needle.so not loaded")
        }

        return@withLock withContext(Dispatchers.IO) {
            if (nativeHandle != 0L) {
                releaseModel(nativeHandle)
                nativeHandle = 0L
                loadedModelPath = null
            }

            val handle = initModel(targetPath)
            if (handle == 0L) {
                Log.e(TAG, "initModel returned 0 for $targetPath")
                ModelStatus.Error("Failed to map whistle.cact into native memory")
            } else {
                nativeHandle = handle
                loadedModelPath = targetPath
                Log.i(TAG, "Whistle model initialized (handle=$handle, size=${status.formattedSize})")
                status
            }
        }
    }

    suspend fun transcribe(
        context: Context,
        pcmData: FloatArray,
        language: WhistleLanguage,
    ): TranscriptionResult {
        if (pcmData.isEmpty()) {
            return TranscriptionResult.Empty
        }

        val status = ensureInitialized(context)
        if (status is ModelStatus.MissingAsset) {
            return TranscriptionResult.ModelMissing
        }
        if (status is ModelStatus.Error) {
            return TranscriptionResult.Error(status.reason)
        }
        if (!isNeedleCompiledIn()) {
            return TranscriptionResult.EngineNotLinked
        }

        return lifecycleMutex.withLock {
            val handle = nativeHandle
            if (handle == 0L) {
                return@withLock TranscriptionResult.Error("Whistle engine not initialized")
            }
            withContext(Dispatchers.IO) {
                val startNs = System.nanoTime()
                try {
                    val raw = transcribePcm(handle, pcmData, language.code).trim()
                    val elapsedMs = (System.nanoTime() - startNs) / 1_000_000L
                    if (raw.isEmpty()) {
                        TranscriptionResult.Empty
                    } else {
                        TranscriptionResult.Success(text = raw, elapsedMs = elapsedMs)
                    }
                } catch (t: Throwable) {
                    Log.e(TAG, "transcribePcm threw exception", t)
                    TranscriptionResult.Error(t.message ?: "Native transcription failure")
                }
            }
        }
    }

    suspend fun release() = lifecycleMutex.withLock {
        val handle = nativeHandle
        nativeHandle = 0L
        loadedModelPath = null
        if (handle != 0L && nativeLibraryLoaded) {
            withContext(Dispatchers.IO) {
                releaseModel(handle)
            }
        }
    }

    companion object {
        private const val TAG = "WhistleEngine"
        private const val LIB_NAME = "zerovoice_needle"

        @Volatile
        private var nativeLibraryLoaded: Boolean = false

        init {
            nativeLibraryLoaded = try {
                System.loadLibrary(LIB_NAME)
                true
            } catch (e: UnsatisfiedLinkError) {
                Log.e(TAG, "Unable to load native library $LIB_NAME", e)
                false
            }
        }

        val shared: WhistleEngine by lazy { WhistleEngine() }
    }
}
