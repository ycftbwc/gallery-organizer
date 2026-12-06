package com.galleryorg.app.storage

import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.IOException

data class GalleryPhoto(
    val uri: Uri,
    val displayName: String,
    val mimeType: String,
    val sizeBytes: Long
)

data class CopyResult(
    val targetUri: Uri,
    val finalFileName: String,
    val createdFolderUri: Uri?
)

class SafGalleryRepository(private val context: Context) {

    fun getDirectoryDisplayName(treeUri: Uri): String {
        val docName = DocumentFile.fromTreeUri(context, treeUri)?.name
        if (!docName.isNullOrBlank()) {
            return docName
        }
        val lastSegment = treeUri.lastPathSegment
        if (!lastSegment.isNullOrBlank()) {
            val decoded = Uri.decode(lastSegment)
            val afterColon = decoded.substringAfterLast(':', decoded)
            val afterSlash = afterColon.substringAfterLast('/', afterColon)
            if (afterSlash.isNotBlank()) {
                return afterSlash
            }
        }
        return "Selected Folder"
    }

    fun listImageFiles(inputTreeUri: Uri): List<GalleryPhoto> {
        val root = DocumentFile.fromTreeUri(context, inputTreeUri) ?: return emptyList()
        if (!root.exists() || !root.isDirectory) return emptyList()

        return root.listFiles()
            .asSequence()
            .filter { it.isFile && isImageFile(it) }
            .mapNotNull { file ->
                val name = file.name ?: return@mapNotNull null
                val mimeType = file.type?.takeIf { it.isNotBlank() } ?: inferMimeType(name)
                GalleryPhoto(
                    uri = file.uri,
                    displayName = name,
                    mimeType = mimeType,
                    sizeBytes = file.length()
                )
            }
            .sortedBy { it.displayName.lowercase() }
            .toList()
    }

    fun verifyOutputDirectoryWritable(outputTreeUri: Uri): Result<Unit> {
        val outputRoot = DocumentFile.fromTreeUri(context, outputTreeUri)
            ?: return Result.failure(IllegalStateException("Cannot open output directory"))
        if (!outputRoot.exists() || !outputRoot.isDirectory) {
            return Result.failure(IllegalStateException("Output directory does not exist or is not a folder"))
        }

        val probeName = "galleryorg_write_probe_${System.currentTimeMillis()}.jpg"
        val probeFile = createFileWithFallbacks(outputRoot, "image/jpeg", probeName).getOrElse { err ->
            val msg = err.message.orEmpty()
            val treeId = runCatching { DocumentsContract.getTreeDocumentId(outputTreeUri) }.getOrNull().orEmpty()
            val isExternalSd = treeId.isNotBlank() && !treeId.startsWith("primary:")
            val hint = if (msg.contains("Operation not permitted", ignoreCase = true) && isExternalSd) {
                "Android blocked creating files on this SD card (volume '$treeId' is not attached in MediaProvider: Operation not permitted). " +
                    "Choose an Output Directory on Internal Storage (e.g. Pictures or Documents), or unmount/remount the SD card in Android Settings."
            } else {
                "Output directory is not writable: $msg"
            }
            return Result.failure(IllegalStateException(hint))
        }

        runCatching { probeFile.delete() }
        return Result.success(Unit)
    }

    fun copyPhotoToCategory(
        outputTreeUri: Uri,
        categoryName: String,
        photo: GalleryPhoto,
        dirCache: MutableMap<String, Pair<DocumentFile, Boolean>>? = null
    ): Result<CopyResult> {
        val outputRoot = DocumentFile.fromTreeUri(context, outputTreeUri)
            ?: return Result.failure(IllegalStateException("Cannot open output directory"))
        if (!outputRoot.exists() || !outputRoot.isDirectory) {
            return Result.failure(IllegalStateException("Output directory does not exist or is not a folder"))
        }

        val cached = dirCache?.get(categoryName)
        val (targetDir, createdFolderUri) = if (cached != null) {
            cached.first to (if (cached.second) cached.first.uri else null)
        } else {
            val existingDir = outputRoot.findFile(categoryName)?.takeIf { it.isDirectory }
            if (existingDir != null) {
                dirCache?.put(categoryName, existingDir to false)
                existingDir to null
            } else {
                val createdResult = createDirectoryWithDiagnostics(outputRoot, categoryName)
                val created = createdResult.getOrElse { return Result.failure(it) }
                dirCache?.put(categoryName, created to true)
                created to created.uri
            }
        }

        val finalFileName = resolveUniqueFileName(targetDir, photo.displayName)
        val normalizedMime = photo.mimeType
            .takeIf { it.isNotBlank() && !it.equals("image/*", ignoreCase = true) && !it.equals("image/jpg", ignoreCase = true) }
            ?: inferMimeType(finalFileName)
        val targetFile = createFileWithFallbacks(targetDir, normalizedMime, finalFileName)
            .getOrElse { return Result.failure(it) }

        return try {
            val resolver = context.contentResolver
            val input = resolver.openInputStream(photo.uri)
                ?: run {
                    runCatching { targetFile.delete() }
                    return Result.failure(IllegalStateException("Cannot read source photo '${photo.displayName}'"))
                }

            input.use { inStream ->
                val output = resolver.openOutputStream(targetFile.uri)
                    ?: run {
                        runCatching { targetFile.delete() }
                        return Result.failure(IllegalStateException("Cannot write destination photo '$finalFileName'"))
                    }
                output.use { outStream ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = inStream.read(buffer)
                        if (read == -1) break
                        outStream.write(buffer, 0, read)
                    }
                    outStream.flush()
                }
            }

            Result.success(
                CopyResult(
                    targetUri = targetFile.uri,
                    finalFileName = targetFile.name ?: finalFileName,
                    createdFolderUri = createdFolderUri
                )
            )
        } catch (e: IOException) {
            runCatching { targetFile.delete() }
            Result.failure(e)
        } catch (e: SecurityException) {
            runCatching { targetFile.delete() }
            Result.failure(e)
        }
    }

    fun fileExists(uri: Uri): Boolean {
        return try {
            DocumentFile.fromSingleUri(context, uri)?.exists() == true
        } catch (_: Exception) {
            false
        }
    }

    fun deleteFile(uri: Uri): Boolean {
        return try {
            DocumentFile.fromSingleUri(context, uri)?.delete() == true
        } catch (_: Exception) {
            false
        }
    }

    fun deleteEmptyDirectoryIfPossible(outputTreeUri: Uri, categoryName: String): Boolean {
        return try {
            val outputRoot = DocumentFile.fromTreeUri(context, outputTreeUri) ?: return false
            val dir = outputRoot.findFile(categoryName) ?: return false
            if (dir.exists() && dir.isDirectory && dir.listFiles().isEmpty()) {
                dir.delete()
            } else {
                false
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun createDirectoryWithDiagnostics(
        outputRoot: DocumentFile,
        categoryName: String
    ): Result<DocumentFile> {
        val resolver = context.contentResolver
        return try {
            val createdUri = DocumentsContract.createDocument(
                resolver,
                outputRoot.uri,
                DocumentsContract.Document.MIME_TYPE_DIR,
                categoryName
            )
            if (createdUri != null) {
                val treeDoc = outputRoot.findFile(categoryName)?.takeIf { it.isDirectory }
                    ?: DocumentFile.fromSingleUri(context, createdUri)
                if (treeDoc != null) {
                    Result.success(treeDoc)
                } else {
                    Result.failure(IllegalStateException("Created folder '$categoryName' but DocumentFile wrapper was null"))
                }
            } else {
                val fallback = outputRoot.createDirectory(categoryName)
                if (fallback != null) {
                    Result.success(fallback)
                } else {
                    Result.failure(IllegalStateException("createDocument returned null for folder '$categoryName' (${outputRoot.uri.authority})"))
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "createDirectory failed for '$categoryName'", e)
            Result.failure(IllegalStateException("Failed to create folder '$categoryName': ${e.javaClass.simpleName}: ${e.message}"))
        }
    }

    private fun createFileWithFallbacks(
        targetDir: DocumentFile,
        mimeType: String,
        finalFileName: String
    ): Result<DocumentFile> {
        val resolver = context.contentResolver
        val attempts = mutableListOf<Pair<String, String>>()
        attempts.add(mimeType to finalFileName)
        if (!mimeType.equals("application/octet-stream", ignoreCase = true)) {
            attempts.add("application/octet-stream" to finalFileName)
        }
        val dotIndex = finalFileName.lastIndexOf('.')
        if (dotIndex > 0) {
            attempts.add(mimeType to finalFileName.substring(0, dotIndex))
        }
        attempts.add("*/*" to finalFileName)

        val errors = mutableListOf<String>()
        for ((attemptMime, attemptName) in attempts) {
            try {
                val createdUri = DocumentsContract.createDocument(
                    resolver,
                    targetDir.uri,
                    attemptMime,
                    attemptName
                )
                if (createdUri != null) {
                    val doc = DocumentFile.fromSingleUri(context, createdUri)
                    if (doc != null) {
                        return Result.success(doc)
                    }
                    errors.add("$attemptMime/$attemptName -> null DocumentFile")
                } else {
                    errors.add("$attemptMime/$attemptName -> null URI")
                }
            } catch (e: Exception) {
                Log.w(TAG, "createDocument($attemptMime, $attemptName) failed", e)
                errors.add("$attemptMime/$attemptName -> ${e.javaClass.simpleName}: ${e.message}")
            }
        }

        val fallbackDoc = targetDir.createFile(mimeType, finalFileName)
        if (fallbackDoc != null) {
            return Result.success(fallbackDoc)
        }

        val detail = errors.firstOrNull() ?: "DocumentsContract returned null"
        return Result.failure(
            IllegalStateException(
                "Failed to create '$finalFileName' (${targetDir.uri.authority}): $detail"
            )
        )
    }

    private fun isImageFile(file: DocumentFile): Boolean {
        val type = file.type
        if (type != null && type.startsWith("image/", ignoreCase = true)) {
            return true
        }
        val extension = file.name
            ?.substringAfterLast('.', "")
            ?.lowercase()
            .orEmpty()
        return extension in SUPPORTED_IMAGE_EXTENSIONS
    }

    private fun inferMimeType(fileName: String): String {
        val ext = fileName.substringAfterLast('.', "").lowercase()
        val explicit = when (ext) {
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            "heic" -> "image/heic"
            "heif" -> "image/heif"
            "gif" -> "image/gif"
            "bmp" -> "image/bmp"
            else -> null
        }
        if (explicit != null) return explicit
        return MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "application/octet-stream"
    }

    private fun resolveUniqueFileName(targetDir: DocumentFile, originalName: String): String {
        val existingNames = targetDir.listFiles()
            .mapNotNull { it.name }
            .toHashSet()

        if (originalName !in existingNames) {
            return originalName
        }

        val dotIndex = originalName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val extension = if (dotIndex > 0) originalName.substring(dotIndex) else ""

        var counter = 1
        while (true) {
            val candidate = "$baseName ($counter)$extension"
            if (candidate !in existingNames) {
                return candidate
            }
            counter++
        }
    }

    private companion object {
        const val TAG = "SafGalleryRepository"
        const val COPY_BUFFER_SIZE = 64 * 1024
        val SUPPORTED_IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif"
        )
    }
}
