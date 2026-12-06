package com.galleryorg.app.storage

import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.storage.StorageManager
import android.provider.DocumentsContract
import android.util.Log
import android.webkit.MimeTypeMap
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.ConcurrentHashMap

data class StorageVolumeRoot(
    val label: String,
    val path: String
)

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

    private val categoryLocks = ConcurrentHashMap<String, Any>()
    private val copyBufferThreadLocal = ThreadLocal.withInitial { ByteArray(COPY_BUFFER_SIZE) }

    private fun lockForCategory(categoryName: String): Any = categoryLocks.getOrPut(categoryName) { Any() }

    fun getDirectoryDisplayName(treeUri: Uri): String {
        if (treeUri.scheme == "file") {
            val path = treeUri.path.orEmpty()
            val primaryPath = Environment.getExternalStorageDirectory().absolutePath
            if (path == primaryPath) return "Internal Storage"
            if (path.startsWith("$primaryPath/")) {
                return path.removePrefix("$primaryPath/")
            }
            return File(path).name.ifBlank { path.ifBlank { "Selected Folder" } }
        }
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

    fun getStorageRoots(): List<StorageVolumeRoot> {
        val roots = mutableListOf<StorageVolumeRoot>()
        val seenPaths = hashSetOf<String>()

        val primary = Environment.getExternalStorageDirectory()
        if (primary.exists() && primary.isDirectory) {
            roots.add(StorageVolumeRoot(label = "Internal Storage", path = primary.absolutePath))
            seenPaths.add(primary.absolutePath)
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
            sm?.storageVolumes?.forEach { vol ->
                val dir = vol.directory
                if (dir != null && dir.exists() && dir.isDirectory && seenPaths.add(dir.absolutePath)) {
                    val volLabel = vol.getDescription(context)?.takeIf { it.isNotBlank() }
                        ?: "SD Card (${vol.uuid ?: dir.name})"
                    roots.add(StorageVolumeRoot(label = volLabel, path = dir.absolutePath))
                }
            }
        }

        File("/storage").listFiles()?.forEach { dir ->
            if (dir.isDirectory &&
                dir.name != "emulated" &&
                dir.name != "self" &&
                dir.canRead() &&
                seenPaths.add(dir.absolutePath)
            ) {
                roots.add(StorageVolumeRoot(label = "External (${dir.name})", path = dir.absolutePath))
            }
        }

        return roots
    }

    fun listSubdirectories(dirPath: String): List<File> {
        val dir = File(dirPath)
        if (!dir.exists() || !dir.isDirectory) return emptyList()
        return dir.listFiles()
            ?.filter { it.isDirectory && !it.name.startsWith(".") }
            ?.sortedBy { it.name.lowercase() }
            .orEmpty()
    }

    fun countImagesInDir(dirPath: String): Int {
        val dir = File(dirPath)
        if (!dir.exists() || !dir.isDirectory) return 0
        return dir.listFiles()?.count { it.isFile && isImageExtension(it.name) } ?: 0
    }

    fun createSubdirectory(parentPath: String, name: String): Result<File> {
        val cleaned = name.trim().replace("/", "").replace("\\", "")
        if (cleaned.isBlank() || cleaned == "." || cleaned == "..") {
            return Result.failure(IllegalArgumentException("Invalid folder name"))
        }
        val target = File(parentPath, cleaned)
        if (target.exists()) {
            return if (target.isDirectory) Result.success(target)
            else Result.failure(IllegalStateException("A file with that name already exists"))
        }
        return if (target.mkdirs() || target.isDirectory) {
            Result.success(target)
        } else {
            Result.failure(IllegalStateException("Could not create folder '$cleaned'"))
        }
    }

    fun listImageFiles(inputTreeUri: Uri): List<GalleryPhoto> {
        if (inputTreeUri.scheme == "file") {
            val rootDir = inputTreeUri.path?.let { File(it) } ?: return emptyList()
            if (!rootDir.exists() || !rootDir.isDirectory) return emptyList()
            return rootDir.listFiles()
                ?.asSequence()
                ?.filter { it.isFile && isImageExtension(it.name) }
                ?.map { file ->
                    GalleryPhoto(
                        uri = Uri.fromFile(file),
                        displayName = file.name,
                        mimeType = inferMimeType(file.name),
                        sizeBytes = file.length()
                    )
                }
                ?.sortedBy { it.displayName.lowercase() }
                ?.toList()
                .orEmpty()
        }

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

    fun hasAllFilesAccess(): Boolean {
        return Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && Environment.isExternalStorageManager()
    }

    fun resolveDirectoryFile(treeUri: Uri): File? {
        if (treeUri.authority != "com.android.externalstorage.documents") return null
        val treeId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull() ?: return null
        val colonIdx = treeId.indexOf(':')
        if (colonIdx <= 0) return null
        val volumeId = treeId.substring(0, colonIdx)
        val relPath = treeId.substring(colonIdx + 1).trimStart('/')

        val volumeRoot: File? = if (volumeId.equals("primary", ignoreCase = true)) {
            Environment.getExternalStorageDirectory()
        } else {
            val storageRoot = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val sm = context.getSystemService(Context.STORAGE_SERVICE) as? StorageManager
                sm?.storageVolumes?.firstOrNull { vol ->
                    vol.uuid.equals(volumeId, ignoreCase = true) ||
                        vol.directory?.name.equals(volumeId, ignoreCase = true)
                }?.directory
            } else {
                null
            }
            storageRoot ?: File("/storage/$volumeId").takeIf { it.exists() }
        }

        return volumeRoot?.let { root ->
            if (relPath.isEmpty()) root else File(root, relPath)
        }
    }

    fun verifyOutputDirectoryWritable(outputTreeUri: Uri): Result<Unit> {
        val probeName = "galleryorg_write_probe_${System.currentTimeMillis()}.jpg"

        if (outputTreeUri.scheme == "file") {
            val directDir = outputTreeUri.path?.let { File(it) }
                ?: return Result.failure(IllegalStateException("Invalid output folder path"))
            if (!directDir.exists() || !directDir.isDirectory) {
                return Result.failure(IllegalStateException("Output directory does not exist or is not a folder"))
            }
            val probe = File(directDir, probeName)
            return try {
                if (probe.createNewFile()) {
                    probe.delete()
                    Result.success(Unit)
                } else {
                    Result.failure(IllegalStateException("Cannot create test file in ${directDir.absolutePath}"))
                }
            } catch (e: Exception) {
                val msg = e.message.orEmpty()
                val primaryRoot = Environment.getExternalStorageDirectory().absolutePath
                val isExternalSd = !directDir.absolutePath.startsWith(primaryRoot)
                val hint = if (msg.contains("Operation not permitted", ignoreCase = true) && isExternalSd) {
                    "Android blocked creating files on this SD card (${directDir.absolutePath}: Operation not permitted). " +
                        "Choose an Output Directory on Internal Storage (e.g. Pictures or Documents), or remount the SD card."
                } else {
                    "Output directory is not writable (${directDir.absolutePath}): $msg"
                }
                Result.failure(IllegalStateException(hint))
            }
        }

        if (hasAllFilesAccess()) {
            val directDir = resolveDirectoryFile(outputTreeUri)
            if (directDir != null && directDir.exists() && directDir.isDirectory) {
                val probe = File(directDir, probeName)
                val directOk = runCatching {
                    probe.createNewFile().also { created ->
                        if (created) probe.delete()
                    }
                }.getOrDefault(false)
                if (directOk) {
                    return Result.success(Unit)
                }
            }
        }

        val outputRoot = DocumentFile.fromTreeUri(context, outputTreeUri)
            ?: return Result.failure(IllegalStateException("Cannot open output directory"))
        if (!outputRoot.exists() || !outputRoot.isDirectory) {
            return Result.failure(IllegalStateException("Output directory does not exist or is not a folder"))
        }

        val probeFile = createFileWithFallbacks(outputRoot, "image/jpeg", probeName).getOrElse { err ->
            val msg = err.message.orEmpty()
            val treeId = runCatching { DocumentsContract.getTreeDocumentId(outputTreeUri) }.getOrNull().orEmpty()
            val isExternalSd = treeId.isNotBlank() && !treeId.startsWith("primary:")
            val hint = if (msg.contains("Operation not permitted", ignoreCase = true) && isExternalSd) {
                "Android blocked creating files on this SD card (volume '$treeId': Operation not permitted). " +
                    "Try granting 'All Files Access' on the home screen, choosing an Output Directory on Internal Storage (e.g. Pictures or Documents), or remounting the SD card."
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
        dirCache: MutableMap<String, Pair<DocumentFile, Boolean>>? = null,
        filenameCache: MutableMap<String, MutableSet<String>>? = null,
        deferMediaScan: Boolean = false
    ): Result<CopyResult> {
        if (outputTreeUri.scheme == "file") {
            val directRoot = outputTreeUri.path?.let { File(it) }
                ?: return Result.failure(IllegalStateException("Invalid output folder path"))
            if (!directRoot.exists() || !directRoot.isDirectory) {
                return Result.failure(IllegalStateException("Output directory does not exist or is not a folder"))
            }
            return copyPhotoDirectFile(directRoot, categoryName, photo, filenameCache, deferMediaScan)
        }

        if (hasAllFilesAccess()) {
            val directRoot = resolveDirectoryFile(outputTreeUri)
            if (directRoot != null && directRoot.exists() && directRoot.isDirectory) {
                val directResult = copyPhotoDirectFile(directRoot, categoryName, photo, filenameCache, deferMediaScan)
                if (directResult.isSuccess) {
                    return directResult
                }
            }
        }

        val outputRoot = DocumentFile.fromTreeUri(context, outputTreeUri)
            ?: return Result.failure(IllegalStateException("Cannot open output directory"))
        if (!outputRoot.exists() || !outputRoot.isDirectory) {
            return Result.failure(IllegalStateException("Output directory does not exist or is not a folder"))
        }

        val (targetDir, createdFolderUri, finalFileName) = synchronized(lockForCategory(categoryName)) {
            val cached = dirCache?.get(categoryName)
            val (dir, createdUri) = if (cached != null) {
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
            val resolvedName = resolveUniqueFileName(dir, categoryName, photo.displayName, filenameCache)
            Triple(dir, createdUri, resolvedName)
        }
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
                    val buffer = copyBufferThreadLocal.get()!!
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

    fun scanNewFiles(paths: List<String>) {
        if (paths.isEmpty()) return
        runCatching {
            MediaScannerConnection.scanFile(context, paths.toTypedArray(), null, null)
        }
    }

    fun openInputStream(uri: Uri): InputStream? {
        return try {
            if (uri.scheme == "file") {
                uri.path?.let { FileInputStream(File(it)) }
            } else {
                context.contentResolver.openInputStream(uri)
            }
        } catch (_: Exception) {
            null
        }
    }

    fun fileExists(uri: Uri): Boolean {
        return try {
            if (uri.scheme == "file") {
                val path = uri.path ?: return false
                File(path).exists()
            } else {
                DocumentFile.fromSingleUri(context, uri)?.exists() == true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun deleteFile(uri: Uri): Boolean {
        return try {
            if (uri.scheme == "file") {
                val path = uri.path ?: return false
                File(path).delete()
            } else {
                DocumentFile.fromSingleUri(context, uri)?.delete() == true
            }
        } catch (_: Exception) {
            false
        }
    }

    fun deleteEmptyDirectoryIfPossible(outputTreeUri: Uri, categoryName: String): Boolean {
        return try {
            if (outputTreeUri.scheme == "file") {
                val rootPath = outputTreeUri.path ?: return false
                val directDir = File(File(rootPath), categoryName)
                return directDir.exists() &&
                    directDir.isDirectory &&
                    directDir.list()?.isEmpty() == true &&
                    directDir.delete()
            }
            if (hasAllFilesAccess()) {
                val directDir = resolveDirectoryFile(outputTreeUri)?.let { File(it, categoryName) }
                if (directDir != null && directDir.exists() && directDir.isDirectory && directDir.list()?.isEmpty() == true) {
                    if (directDir.delete()) return true
                }
            }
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

    private fun copyPhotoDirectFile(
        outputRootDir: File,
        categoryName: String,
        photo: GalleryPhoto,
        filenameCache: MutableMap<String, MutableSet<String>>? = null,
        deferMediaScan: Boolean = false
    ): Result<CopyResult> {
        return try {
            val targetDir = File(outputRootDir, categoryName)
            val (createdFolder, targetFile) = synchronized(lockForCategory(categoryName)) {
                val created = !targetDir.exists()
                if (created && !targetDir.mkdirs() && !targetDir.isDirectory) {
                    return Result.failure(IllegalStateException("mkdirs failed for ${targetDir.absolutePath}"))
                }
                val finalFileName = resolveUniqueDirectFileName(targetDir, categoryName, photo.displayName, filenameCache)
                val file = File(targetDir, finalFileName)
                if (filenameCache == null) {
                    runCatching { file.createNewFile() }
                }
                created to file
            }

            if (photo.uri.scheme == "file") {
                val srcPath = photo.uri.path
                    ?: return Result.failure(IllegalStateException("Invalid source file path"))
                val srcFile = File(srcPath)
                var transferred = false
                try {
                    FileInputStream(srcFile).channel.use { inChannel ->
                        FileOutputStream(targetFile).channel.use { outChannel ->
                            val count = inChannel.size()
                            var pos = 0L
                            while (pos < count) {
                                val written = inChannel.transferTo(pos, count - pos, outChannel)
                                if (written <= 0L) break
                                pos += written
                            }
                        }
                    }
                    transferred = true
                } catch (_: Exception) {
                    // Fall back to buffered stream copy if transferTo throws
                }
                if (!transferred) {
                    FileInputStream(srcFile).use { inStream ->
                        FileOutputStream(targetFile).use { outStream ->
                            val buffer = copyBufferThreadLocal.get()!!
                            while (true) {
                                val read = inStream.read(buffer)
                                if (read == -1) break
                                outStream.write(buffer, 0, read)
                            }
                            outStream.flush()
                        }
                    }
                }
            } else {
                val input = context.contentResolver.openInputStream(photo.uri)
                    ?: return Result.failure(IllegalStateException("Cannot read source photo '${photo.displayName}'"))
                input.use { inStream ->
                    FileOutputStream(targetFile).use { outStream ->
                        val buffer = copyBufferThreadLocal.get()!!
                        while (true) {
                            val read = inStream.read(buffer)
                            if (read == -1) break
                            outStream.write(buffer, 0, read)
                        }
                        outStream.flush()
                    }
                }
            }

            if (!deferMediaScan) {
                runCatching {
                    MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), null, null)
                }
            }

            Result.success(
                CopyResult(
                    targetUri = Uri.fromFile(targetFile),
                    finalFileName = targetFile.name,
                    createdFolderUri = if (createdFolder) Uri.fromFile(targetDir) else null
                )
            )
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun resolveUniqueDirectFileName(
        targetDir: File,
        categoryName: String,
        originalName: String,
        filenameCache: MutableMap<String, MutableSet<String>>?
    ): String {
        val cachedSet = filenameCache?.getOrPut(categoryName) {
            ConcurrentHashMap.newKeySet()
        }
        fun isAvailable(candidate: String): Boolean {
            if (cachedSet != null && candidate in cachedSet) return false
            return !File(targetDir, candidate).exists()
        }

        if (isAvailable(originalName)) {
            cachedSet?.add(originalName)
            return originalName
        }

        val dotIndex = originalName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val extension = if (dotIndex > 0) originalName.substring(dotIndex) else ""

        var counter = 1
        while (true) {
            val candidate = "$baseName ($counter)$extension"
            if (isAvailable(candidate)) {
                cachedSet?.add(candidate)
                return candidate
            }
            counter++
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
        return file.name?.let { isImageExtension(it) } ?: false
    }

    private fun isImageExtension(fileName: String): Boolean {
        val extension = fileName.substringAfterLast('.', "").lowercase()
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

    private fun resolveUniqueFileName(
        targetDir: DocumentFile,
        categoryName: String,
        originalName: String,
        filenameCache: MutableMap<String, MutableSet<String>>?
    ): String {
        val existingNames = if (filenameCache != null) {
            filenameCache.getOrPut(categoryName) {
                targetDir.listFiles().mapNotNullTo(ConcurrentHashMap.newKeySet()) { it.name }
            }
        } else {
            targetDir.listFiles()
                .mapNotNullTo(HashSet()) { it.name }
        }

        if (originalName !in existingNames) {
            existingNames.add(originalName)
            return originalName
        }

        val dotIndex = originalName.lastIndexOf('.')
        val baseName = if (dotIndex > 0) originalName.substring(0, dotIndex) else originalName
        val extension = if (dotIndex > 0) originalName.substring(dotIndex) else ""

        var counter = 1
        while (true) {
            val candidate = "$baseName ($counter)$extension"
            if (candidate !in existingNames) {
                existingNames.add(candidate)
                return candidate
            }
            counter++
        }
    }

    private companion object {
        const val TAG = "SafGalleryRepository"
        const val COPY_BUFFER_SIZE = 256 * 1024
        val SUPPORTED_IMAGE_EXTENSIONS = setOf(
            "jpg", "jpeg", "png", "webp", "heic", "heif", "bmp", "gif"
        )
    }
}
