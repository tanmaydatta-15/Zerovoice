package com.tanmaydatta.zerovoice.engine

import android.content.Context
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

sealed class ModelStatus {
    data class Ready(
        val modelFile: File,
        val sizeBytes: Long,
        val formattedSize: String,
    ) : ModelStatus()

    data class MissingAsset(val expectedAssetName: String) : ModelStatus()
    data class Error(val reason: String) : ModelStatus()
}

object ModelStorageManager {

    private const val TAG = "ModelStorageManager"
    const val MODEL_FILENAME = "whistle.cact"
    private const val COPY_BUFFER_BYTES = 256 * 1024

    suspend fun ensureModelPrepared(context: Context): ModelStatus = withContext(Dispatchers.IO) {
        val appContext = context.applicationContext
        val targetFile = File(appContext.filesDir, MODEL_FILENAME)

        val assetSize = queryBundledAssetSize(appContext)
        if (targetFile.exists() && targetFile.length() > 0L) {
            if (assetSize <= 0L || targetFile.length() == assetSize) {
                return@withContext ModelStatus.Ready(
                    modelFile = targetFile,
                    sizeBytes = targetFile.length(),
                    formattedSize = formatMegabytes(targetFile.length()),
                )
            }
            Log.i(TAG, "Updating cached $MODEL_FILENAME (${targetFile.length()} -> $assetSize bytes)")
        }

        if (assetSize <= 0L) {
            // Asset not yet bundled in APK (e.g., local build before CI downloads whistle.cact)
            if (targetFile.exists() && targetFile.length() > 0L) {
                return@withContext ModelStatus.Ready(
                    modelFile = targetFile,
                    sizeBytes = targetFile.length(),
                    formattedSize = formatMegabytes(targetFile.length()),
                )
            }
            return@withContext ModelStatus.MissingAsset(MODEL_FILENAME)
        }

        val tempFile = File(appContext.filesDir, "$MODEL_FILENAME.tmp")
        try {
            if (tempFile.exists()) {
                tempFile.delete()
            }
            appContext.assets.open(MODEL_FILENAME).use { input ->
                FileOutputStream(tempFile).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var read: Int
                    while (input.read(buffer).also { read = it } != -1) {
                        output.write(buffer, 0, read)
                    }
                    output.fd.sync()
                }
            }

            if (targetFile.exists()) {
                targetFile.delete()
            }
            if (!tempFile.renameTo(targetFile)) {
                throw IOException("Atomic rename failed for $MODEL_FILENAME")
            }

            val finalSize = targetFile.length()
            Log.i(TAG, "Prepared $MODEL_FILENAME in filesDir (${formatMegabytes(finalSize)})")
            ModelStatus.Ready(
                modelFile = targetFile,
                sizeBytes = finalSize,
                formattedSize = formatMegabytes(finalSize),
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to extract $MODEL_FILENAME from assets", e)
            tempFile.delete()
            ModelStatus.Error(e.message ?: "Unknown storage error")
        }
    }

    private fun queryBundledAssetSize(context: Context): Long {
        return try {
            // Because androidResources.noCompress += "cact", openFd succeeds without decompression
            context.assets.openFd(MODEL_FILENAME).use { afd ->
                afd.length
            }
        } catch (_: IOException) {
            // Fallback check in case asset is compressed or missing
            try {
                context.assets.open(MODEL_FILENAME).use { stream ->
                    stream.available().toLong().coerceAtLeast(1L)
                }
            } catch (_: IOException) {
                -1L
            }
        }
    }

    fun formatMegabytes(bytes: Long): String {
        val mb = bytes.toDouble() / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }
}
