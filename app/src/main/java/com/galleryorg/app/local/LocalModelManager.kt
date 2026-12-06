package com.galleryorg.app.local

import android.content.Context
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

data class LocalModelFiles(
    val visionModelFile: File,
    val textModelFile: File,
    val tokenizerFile: File
)

data class ModelDownloadProgress(
    val fileName: String,
    val fileIndex: Int,
    val totalFiles: Int,
    val downloadedBytes: Long,
    val totalBytes: Long
)

class LocalModelManager(private val context: Context) {

    private data class ModelArtifact(
        val fileName: String,
        val expectedSize: Long,
        val expectedSha256: String?,
        val requireExactSize: Boolean
    )

    private val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .writeTimeout(30, TimeUnit.SECONDS)
        .build()

    private val modelDir: File
        get() = File(context.filesDir, "models/mobileclip2-s0")

    fun isModelReady(): Boolean {
        return ARTIFACTS.all { artifact ->
            isArtifactValid(File(modelDir, artifact.fileName), artifact)
        }
    }

    fun getModelFilesIfReady(): LocalModelFiles? {
        if (!isModelReady()) return null
        return LocalModelFiles(
            visionModelFile = File(modelDir, VISION_MODEL_FILE),
            textModelFile = File(modelDir, TEXT_MODEL_FILE),
            tokenizerFile = File(modelDir, TOKENIZER_FILE)
        )
    }

    fun getCachedSizeMb(): Long {
        if (!modelDir.exists()) return 0L
        val totalBytes = ARTIFACTS.sumOf { artifact ->
            val file = File(modelDir, artifact.fileName)
            if (file.exists() && file.isFile) file.length() else 0L
        }
        return totalBytes / (1024L * 1024L)
    }

    fun clearModels(): Boolean {
        if (!modelDir.exists()) return true
        return modelDir.deleteRecursively()
    }

    suspend fun ensureModelsDownloaded(
        onProgress: suspend (ModelDownloadProgress) -> Unit
    ): Result<LocalModelFiles> = withContext(Dispatchers.IO) {
        try {
            if (!modelDir.exists() && !modelDir.mkdirs()) {
                throw IOException("Failed to create model directory: ${modelDir.absolutePath}")
            }

            val totalFiles = ARTIFACTS.size
            ARTIFACTS.forEachIndexed { index, artifact ->
                currentCoroutineContext().ensureActive()
                val targetFile = File(modelDir, artifact.fileName)
                if (isArtifactValid(targetFile, artifact)) {
                    val fileSize = targetFile.length()
                    onProgress(
                        ModelDownloadProgress(
                            fileName = artifact.fileName,
                            fileIndex = index,
                            totalFiles = totalFiles,
                            downloadedBytes = fileSize,
                            totalBytes = fileSize
                        )
                    )
                } else {
                    downloadArtifact(
                        artifact = artifact,
                        fileIndex = index,
                        totalFiles = totalFiles,
                        targetFile = targetFile,
                        onProgress = onProgress
                    )
                }
            }

            Result.success(
                LocalModelFiles(
                    visionModelFile = File(modelDir, VISION_MODEL_FILE),
                    textModelFile = File(modelDir, TEXT_MODEL_FILE),
                    tokenizerFile = File(modelDir, TOKENIZER_FILE)
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private fun isArtifactValid(file: File, artifact: ModelArtifact): Boolean {
        if (!file.exists() || !file.isFile) return false
        val length = file.length()
        if (length <= 0L) return false
        return if (artifact.requireExactSize) {
            length == artifact.expectedSize
        } else {
            length > MIN_TOKENIZER_SIZE_BYTES
        }
    }

    private suspend fun downloadArtifact(
        artifact: ModelArtifact,
        fileIndex: Int,
        totalFiles: Int,
        targetFile: File,
        onProgress: suspend (ModelDownloadProgress) -> Unit
    ) {
        val tmpFile = File(modelDir, "${artifact.fileName}.tmp")
        if (tmpFile.exists()) {
            tmpFile.delete()
        }

        val request = Request.Builder()
            .url("$BASE_URL${artifact.fileName}")
            .get()
            .build()

        try {
            client.newCall(request).execute().use { response ->
                if (!response.isSuccessful) {
                    throw IOException("Failed to download ${artifact.fileName}: HTTP ${response.code}")
                }
                val body = response.body ?: throw IOException("Empty response body for ${artifact.fileName}")
                val contentLength = body.contentLength().takeIf { it > 0L } ?: artifact.expectedSize
                val digest = artifact.expectedSha256?.let { MessageDigest.getInstance("SHA-256") }

                var downloadedBytes = 0L
                var lastProgressTimeMs = 0L
                var lastProgressBytes = 0L
                val buffer = ByteArray(DEFAULT_BUFFER_SIZE)

                body.byteStream().use { input ->
                    FileOutputStream(tmpFile).use { output ->
                        while (true) {
                            currentCoroutineContext().ensureActive()
                            val bytesRead = input.read(buffer)
                            if (bytesRead == -1) break

                            output.write(buffer, 0, bytesRead)
                            digest?.update(buffer, 0, bytesRead)
                            downloadedBytes += bytesRead

                            val nowMs = System.currentTimeMillis()
                            if (
                                nowMs - lastProgressTimeMs >= PROGRESS_INTERVAL_MS ||
                                downloadedBytes - lastProgressBytes >= PROGRESS_INTERVAL_BYTES
                            ) {
                                lastProgressTimeMs = nowMs
                                lastProgressBytes = downloadedBytes
                                onProgress(
                                    ModelDownloadProgress(
                                        fileName = artifact.fileName,
                                        fileIndex = fileIndex,
                                        totalFiles = totalFiles,
                                        downloadedBytes = downloadedBytes,
                                        totalBytes = contentLength
                                    )
                                )
                            }
                        }
                        output.flush()
                    }
                }

                onProgress(
                    ModelDownloadProgress(
                        fileName = artifact.fileName,
                        fileIndex = fileIndex,
                        totalFiles = totalFiles,
                        downloadedBytes = downloadedBytes,
                        totalBytes = contentLength
                    )
                )

                if (artifact.expectedSha256 != null && digest != null) {
                    val actualSha256 = digest.digest().joinToString("") { "%02x".format(it) }
                    if (!actualSha256.equals(artifact.expectedSha256, ignoreCase = true)) {
                        throw IOException(
                            "SHA-256 mismatch for ${artifact.fileName}: expected ${artifact.expectedSha256}, got $actualSha256"
                        )
                    }
                }

                if (!isArtifactValid(tmpFile, artifact)) {
                    throw IOException("Downloaded file ${artifact.fileName} failed size validation")
                }

                if (targetFile.exists() && !targetFile.delete()) {
                    throw IOException("Failed to replace existing file ${targetFile.name}")
                }
                if (!tmpFile.renameTo(targetFile)) {
                    throw IOException("Failed to rename ${tmpFile.name} to ${targetFile.name}")
                }
            }
        } catch (t: Throwable) {
            tmpFile.delete()
            throw t
        }
    }

    companion object {
        private const val BASE_URL = "https://huggingface.co/felixhrdyn/mobileclip2-s0-onnx/resolve/main/"
        private const val VISION_MODEL_FILE = "vision_model.onnx"
        private const val TEXT_MODEL_FILE = "text_model_quantized.onnx"
        private const val TOKENIZER_FILE = "tokenizer.json"

        private const val MIN_TOKENIZER_SIZE_BYTES = 100_000L
        private const val PROGRESS_INTERVAL_MS = 150L
        private const val PROGRESS_INTERVAL_BYTES = 256L * 1024L

        private val ARTIFACTS = listOf(
            ModelArtifact(
                fileName = VISION_MODEL_FILE,
                expectedSize = 45555784L,
                expectedSha256 = "13d20ebfa8a8f63890eb2727fe4dc63009ff970f43e0f7d9d2ed999659f70c8a",
                requireExactSize = true
            ),
            ModelArtifact(
                fileName = TEXT_MODEL_FILE,
                expectedSize = 64326073L,
                expectedSha256 = "4eac03c0dde9e1ed782b91ce9e50f2819e1f062eed0f19b9d4ca72154026cfee",
                requireExactSize = true
            ),
            ModelArtifact(
                fileName = TOKENIZER_FILE,
                expectedSize = 2224041L,
                expectedSha256 = null,
                requireExactSize = false
            )
        )
    }
}
