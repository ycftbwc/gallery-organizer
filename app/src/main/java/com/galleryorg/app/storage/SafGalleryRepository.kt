package com.galleryorg.app.storage

import android.content.Context
import android.net.Uri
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

    fun copyPhotoToCategory(
        outputTreeUri: Uri,
        categoryName: String,
        photo: GalleryPhoto
    ): CopyResult? {
        val outputRoot = DocumentFile.fromTreeUri(context, outputTreeUri) ?: return null
        if (!outputRoot.exists() || !outputRoot.isDirectory) return null

        val existingDir = outputRoot.findFile(categoryName)?.takeIf { it.isDirectory }
        val (targetDir, createdFolderUri) = if (existingDir != null) {
            existingDir to null
        } else {
            val created = outputRoot.createDirectory(categoryName) ?: return null
            created to created.uri
        }

        val finalFileName = resolveUniqueFileName(targetDir, photo.displayName)
        val mimeType = photo.mimeType.ifBlank { inferMimeType(finalFileName) }
        val targetFile = targetDir.createFile(mimeType, finalFileName) ?: return null

        return try {
            val resolver = context.contentResolver
            val copied = resolver.openInputStream(photo.uri)?.use { input ->
                resolver.openOutputStream(targetFile.uri)?.use { output ->
                    val buffer = ByteArray(COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read == -1) break
                        output.write(buffer, 0, read)
                    }
                    output.flush()
                    true
                } ?: false
            } ?: false

            if (!copied) {
                runCatching { targetFile.delete() }
                return null
            }

            CopyResult(
                targetUri = targetFile.uri,
                finalFileName = targetFile.name ?: finalFileName,
                createdFolderUri = createdFolderUri
            )
        } catch (_: IOException) {
            runCatching { targetFile.delete() }
            null
        } catch (_: SecurityException) {
            runCatching { targetFile.delete() }
            null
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
        val mime = MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)
        return mime ?: "image/jpeg"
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
        const val COPY_BUFFER_SIZE = 64 * 1024
        val SUPPORTED_IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif"
        )
    }
}
