package com.galleryorg.app.engine

import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import com.galleryorg.app.data.CategorizationMode
import com.galleryorg.app.data.CategorySanitizer
import com.galleryorg.app.data.EncodedImage
import com.galleryorg.app.data.GeminiApiClient
import com.galleryorg.app.data.ImageProcessor
import com.galleryorg.app.data.OrganizedFileRecord
import com.galleryorg.app.data.OrganizerProgress
import com.galleryorg.app.data.RunSummary
import com.galleryorg.app.local.CategoryConcept
import com.galleryorg.app.local.LocalCategorizationPlanner
import com.galleryorg.app.local.LocalModelManager
import com.galleryorg.app.local.LocalVisionLanguageEngine
import com.galleryorg.app.storage.GalleryPhoto
import com.galleryorg.app.storage.SafGalleryRepository
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.withContext

class OrganizerEngine(
    private val repository: SafGalleryRepository,
    private val imageProcessor: ImageProcessor,
    private val geminiApiClient: GeminiApiClient = GeminiApiClient(),
    private val localModelManager: LocalModelManager? = null
) {

    fun organize(
        apiKey: String,
        preferredModel: String,
        inputTreeUri: Uri,
        outputTreeUri: Uri,
        mode: CategorizationMode,
        userCriteria: String,
        batchSize: Int = 10
    ): Flow<OrganizerProgress> = channelFlow {
        val runLogs = ArrayDeque<String>()
        fun appendLog(entry: String) {
            if (runLogs.size >= 120) {
                runLogs.removeFirst()
            }
            runLogs.addLast(entry)
        }

        try {
            send(OrganizerProgress.Scanning(0))

            repository.verifyOutputDirectoryWritable(outputTreeUri).onFailure { err ->
                val msg = err.message ?: "Output directory is not writable."
                appendLog("ERROR: $msg")
                send(OrganizerProgress.Error(msg, runLogs.toList()))
                return@channelFlow
            }

            val photos = repository.listImageFiles(inputTreeUri)
            if (photos.isEmpty()) {
                send(OrganizerProgress.Error("No images found in the selected input directory."))
                return@channelFlow
            }

            appendLog("Found ${photos.size} image(s) in input folder.")
            send(OrganizerProgress.Scanning(photos.size))

            val effectiveBatchSize = batchSize.coerceIn(1, 12)
            val batches = photos.chunked(effectiveBatchSize)
            val totalBatches = batches.size

            val discoveredCategories = linkedSetOf<String>()
            val categoryCounts = linkedMapOf<String, Int>()
            val records = mutableListOf<OrganizedFileRecord>()
            val createdFolderNames = linkedSetOf<String>()
            val failureSamples = mutableListOf<String>()
            val dirCache = mutableMapOf<String, Pair<DocumentFile, Boolean>>()

            var processedCount = 0
            var succeeded = 0
            var failed = 0
            var activeModel = preferredModel

            if (mode == CategorizationMode.AUTO) {
                data class ClassifiedPhoto(
                    val photo: GalleryPhoto,
                    val initialCategory: String,
                    val summary: String
                )

                val classifiedPhotos = mutableListOf<ClassifiedPhoto>()
                val categorySamples = linkedMapOf<String, MutableList<String>>()
                var analyzedCount = 0

                for ((batchIndex, batch) in batches.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val currentBatchNumber = batchIndex + 1

                    appendLog("Batch $currentBatchNumber/$totalBatches: encoding ${batch.size} image(s)...")
                    send(
                        OrganizerProgress.Processing(
                            processedCount = analyzedCount,
                            totalCount = photos.size,
                            currentBatch = currentBatchNumber,
                            totalBatches = totalBatches,
                            activeModel = activeModel,
                            statusMessage = "Encoding batch $currentBatchNumber of $totalBatches...",
                            categoryCounts = categoryCounts.toMap(),
                            logs = runLogs.toList(),
                            percentOverride = ((analyzedCount * 65) / photos.size).coerceIn(0, 65)
                        )
                    )

                    val encodedImages = mutableListOf<EncodedImage>()
                    val photoByIndex = mutableMapOf<Int, GalleryPhoto>()

                    for ((indexInBatch, photo) in batch.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        val encodeResult = imageProcessor.encodeImageForGemini(photo.uri)
                        val base64 = encodeResult.getOrNull()
                        if (base64 != null) {
                            encodedImages.add(
                                EncodedImage(
                                    index = indexInBatch,
                                    sourceUri = photo.uri.toString(),
                                    displayName = photo.displayName,
                                    base64Jpeg = base64
                                )
                            )
                            photoByIndex[indexInBatch] = photo
                        } else {
                            failed++
                            analyzedCount++
                            processedCount++
                            val err = encodeResult.exceptionOrNull()?.message ?: "Image decode failed"
                            appendLog("ERROR: ${photo.displayName}: $err")
                            if (failureSamples.size < 5) {
                                failureSamples.add("${photo.displayName}: $err")
                            }
                        }
                    }

                    if (encodedImages.isNotEmpty()) {
                        send(
                            OrganizerProgress.Processing(
                                processedCount = analyzedCount,
                                totalCount = photos.size,
                                currentBatch = currentBatchNumber,
                                totalBatches = totalBatches,
                                activeModel = activeModel,
                                statusMessage = "Analyzing batch $currentBatchNumber of $totalBatches with Gemini...",
                                categoryCounts = categoryCounts.toMap(),
                                logs = runLogs.toList(),
                                percentOverride = ((analyzedCount * 65) / photos.size).coerceIn(0, 65)
                            )
                        )

                        val classification = geminiApiClient.classifyBatch(
                            apiKey = apiKey,
                            preferredModel = activeModel,
                            mode = mode,
                            userCriteria = userCriteria,
                            existingCategories = discoveredCategories.toSet(),
                            images = encodedImages,
                            onStatusUpdate = { statusMsg ->
                                appendLog(statusMsg)
                                send(
                                    OrganizerProgress.Processing(
                                        processedCount = analyzedCount,
                                        totalCount = photos.size,
                                        currentBatch = currentBatchNumber,
                                        totalBatches = totalBatches,
                                        activeModel = activeModel,
                                        statusMessage = statusMsg,
                                        categoryCounts = categoryCounts.toMap(),
                                        logs = runLogs.toList(),
                                        percentOverride = ((analyzedCount * 65) / photos.size).coerceIn(0, 65)
                                    )
                                )
                            }
                        )

                        activeModel = classification.modelUsed

                        for (encoded in encodedImages) {
                            val photo = photoByIndex[encoded.index] ?: continue
                            val rawCategory = classification.categoriesByIndex[encoded.index]
                            val sanitizedCategory = CategorySanitizer.sanitizeFolderName(
                                raw = rawCategory.orEmpty(),
                                fallback = CategorySanitizer.UNCATEGORIZED_CATEGORY
                            )
                            val summary = classification.summariesByIndex[encoded.index].orEmpty()
                            discoveredCategories.add(sanitizedCategory)
                            categorySamples.getOrPut(sanitizedCategory) { mutableListOf() }.add(summary)
                            classifiedPhotos.add(ClassifiedPhoto(photo, sanitizedCategory, summary))
                            analyzedCount++
                        }
                        appendLog("Batch $currentBatchNumber/$totalBatches analyzed (${encodedImages.size} photos).")
                    }
                }

                val categoryMapping: Map<String, String> = if (totalBatches > 1 && categorySamples.size > 1) {
                    send(
                        OrganizerProgress.Processing(
                            processedCount = analyzedCount,
                            totalCount = photos.size,
                            currentBatch = totalBatches,
                            totalBatches = totalBatches,
                            activeModel = activeModel,
                            statusMessage = "Refining categories across your gallery...",
                            categoryCounts = emptyMap(),
                            logs = runLogs.toList(),
                            percentOverride = 70
                        )
                    )
                    runCatching {
                        geminiApiClient.consolidateAutoCategories(
                            apiKey = apiKey,
                            preferredModel = activeModel,
                            categorySamples = categorySamples,
                            onStatusUpdate = { msg -> appendLog(msg) }
                        )
                    }.getOrElse { err ->
                        appendLog("Category refinement skipped (${err.message ?: "error"}); using batch categories.")
                        categorySamples.keys.associateWith { it }
                    }
                } else {
                    categorySamples.keys.associateWith { it }
                }

                val mergedCount = categoryMapping.count { (k, v) -> k != v }
                if (mergedCount > 0) {
                    appendLog("Unified $mergedCount folder name(s) across gallery.")
                }

                var copiedDone = 0
                val totalToCopy = classifiedPhotos.size.coerceAtLeast(1)
                for (item in classifiedPhotos) {
                    currentCoroutineContext().ensureActive()
                    val finalCategory = CategorySanitizer.sanitizeFolderName(
                        raw = categoryMapping[item.initialCategory] ?: item.initialCategory,
                        fallback = CategorySanitizer.UNCATEGORIZED_CATEGORY
                    )

                    val copyOutcome = repository.copyPhotoToCategory(
                        outputTreeUri = outputTreeUri,
                        categoryName = finalCategory,
                        photo = item.photo,
                        dirCache = dirCache
                    )
                    val copyResult = copyOutcome.getOrNull()

                    val stepMessage: String
                    if (copyResult != null) {
                        records.add(
                            OrganizedFileRecord(
                                sourceUri = item.photo.uri.toString(),
                                targetUri = copyResult.targetUri.toString(),
                                fileName = copyResult.finalFileName,
                                category = finalCategory
                            )
                        )
                        copyResult.createdFolderUri?.let { createdFolderNames.add(finalCategory) }
                        succeeded++
                        categoryCounts[finalCategory] = (categoryCounts[finalCategory] ?: 0) + 1
                        stepMessage = "Organized ${item.photo.displayName} -> $finalCategory"
                    } else {
                        failed++
                        val err = copyOutcome.exceptionOrNull()?.message ?: "Copy failed"
                        appendLog("ERROR: ${item.photo.displayName} -> $finalCategory: $err")
                        if (failureSamples.size < 5) {
                            failureSamples.add("${item.photo.displayName}: $err")
                        }
                        stepMessage = "Failed ${item.photo.displayName}: $err"
                    }
                    copiedDone++
                    processedCount++

                    send(
                        OrganizerProgress.Processing(
                            processedCount = processedCount,
                            totalCount = photos.size,
                            currentBatch = totalBatches,
                            totalBatches = totalBatches,
                            activeModel = activeModel,
                            statusMessage = stepMessage,
                            categoryCounts = categoryCounts.toMap(),
                            logs = runLogs.toList(),
                            percentOverride = 70 + ((copiedDone * 30) / totalToCopy).coerceIn(0, 30)
                        )
                    )
                }
            } else {
                for ((batchIndex, batch) in batches.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val currentBatchNumber = batchIndex + 1

                    appendLog("Batch $currentBatchNumber/$totalBatches: encoding ${batch.size} image(s)...")
                    send(
                        OrganizerProgress.Processing(
                            processedCount = processedCount,
                            totalCount = photos.size,
                            currentBatch = currentBatchNumber,
                            totalBatches = totalBatches,
                            activeModel = activeModel,
                            statusMessage = "Encoding batch $currentBatchNumber of $totalBatches...",
                            categoryCounts = categoryCounts.toMap(),
                            logs = runLogs.toList()
                        )
                    )

                    val encodedImages = mutableListOf<EncodedImage>()
                    val photoByIndex = mutableMapOf<Int, GalleryPhoto>()

                    for ((indexInBatch, photo) in batch.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        val encodeResult = imageProcessor.encodeImageForGemini(photo.uri)
                        val base64 = encodeResult.getOrNull()
                        if (base64 != null) {
                            encodedImages.add(
                                EncodedImage(
                                    index = indexInBatch,
                                    sourceUri = photo.uri.toString(),
                                    displayName = photo.displayName,
                                    base64Jpeg = base64
                                )
                            )
                            photoByIndex[indexInBatch] = photo
                        } else {
                            failed++
                            processedCount++
                            val err = encodeResult.exceptionOrNull()?.message ?: "Image decode failed"
                            appendLog("ERROR: ${photo.displayName}: $err")
                            if (failureSamples.size < 5) {
                                failureSamples.add("${photo.displayName}: $err")
                            }
                        }
                    }

                    if (encodedImages.isNotEmpty()) {
                        send(
                            OrganizerProgress.Processing(
                                processedCount = processedCount,
                                totalCount = photos.size,
                                currentBatch = currentBatchNumber,
                                totalBatches = totalBatches,
                                activeModel = activeModel,
                                statusMessage = "Classifying batch $currentBatchNumber of $totalBatches with Gemini...",
                                categoryCounts = categoryCounts.toMap(),
                                logs = runLogs.toList()
                            )
                        )

                        val classification = geminiApiClient.classifyBatch(
                            apiKey = apiKey,
                            preferredModel = activeModel,
                            mode = mode,
                            userCriteria = userCriteria,
                            existingCategories = discoveredCategories.toSet(),
                            images = encodedImages,
                            onStatusUpdate = { statusMsg ->
                                appendLog(statusMsg)
                                send(
                                    OrganizerProgress.Processing(
                                        processedCount = processedCount,
                                        totalCount = photos.size,
                                        currentBatch = currentBatchNumber,
                                        totalBatches = totalBatches,
                                        activeModel = activeModel,
                                        statusMessage = statusMsg,
                                        categoryCounts = categoryCounts.toMap(),
                                        logs = runLogs.toList()
                                    )
                                )
                            }
                        )

                        activeModel = classification.modelUsed
                        var batchCopied = 0
                        var batchFailed = 0

                        for (encoded in encodedImages) {
                            currentCoroutineContext().ensureActive()
                            val photo = photoByIndex[encoded.index] ?: continue
                            val rawCategory = classification.categoriesByIndex[encoded.index]
                            val sanitizedCategory = CategorySanitizer.sanitizeFolderName(
                                raw = rawCategory.orEmpty(),
                                fallback = CategorySanitizer.OTHER_CATEGORY
                            )

                            discoveredCategories.add(sanitizedCategory)

                            val copyOutcome = repository.copyPhotoToCategory(
                                outputTreeUri = outputTreeUri,
                                categoryName = sanitizedCategory,
                                photo = photo,
                                dirCache = dirCache
                            )
                            val copyResult = copyOutcome.getOrNull()

                            val stepMessage: String
                            if (copyResult != null) {
                                records.add(
                                    OrganizedFileRecord(
                                        sourceUri = photo.uri.toString(),
                                        targetUri = copyResult.targetUri.toString(),
                                        fileName = copyResult.finalFileName,
                                        category = sanitizedCategory
                                    )
                                )
                                copyResult.createdFolderUri?.let { createdFolderNames.add(sanitizedCategory) }
                                succeeded++
                                batchCopied++
                                categoryCounts[sanitizedCategory] =
                                    (categoryCounts[sanitizedCategory] ?: 0) + 1
                                stepMessage = "Organized ${photo.displayName} -> $sanitizedCategory"
                            } else {
                                failed++
                                batchFailed++
                                val err = copyOutcome.exceptionOrNull()?.message ?: "Copy failed"
                                appendLog("ERROR: ${photo.displayName} -> $sanitizedCategory: $err")
                                if (failureSamples.size < 5) {
                                    failureSamples.add("${photo.displayName}: $err")
                                }
                                stepMessage = "Failed ${photo.displayName}: $err"
                            }
                            processedCount++

                            send(
                                OrganizerProgress.Processing(
                                    processedCount = processedCount,
                                    totalCount = photos.size,
                                    currentBatch = currentBatchNumber,
                                    totalBatches = totalBatches,
                                    activeModel = activeModel,
                                    statusMessage = stepMessage,
                                    categoryCounts = categoryCounts.toMap(),
                                    logs = runLogs.toList()
                                )
                            )
                        }
                        appendLog("Batch $currentBatchNumber/$totalBatches complete: $batchCopied copied, $batchFailed failed.")
                    }
                }
            }

            send(
                OrganizerProgress.ReadyForReview(
                    RunSummary(
                        totalProcessed = processedCount,
                        succeeded = succeeded,
                        failed = failed,
                        categoryCounts = categoryCounts.toMap(),
                        records = records.toList(),
                        outputTreeUri = outputTreeUri.toString(),
                        createdFolderNames = createdFolderNames.toList(),
                        activeModelUsed = activeModel,
                        failureSamples = failureSamples.toList(),
                        logs = runLogs.toList()
                    )
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected error"
            appendLog("ERROR: $msg")
            send(OrganizerProgress.Error(msg, runLogs.toList()))
        }
    }.flowOn(Dispatchers.IO)

    fun organizeLocalFast(
        inputTreeUri: Uri,
        outputTreeUri: Uri,
        mode: CategorizationMode,
        userCriteria: String
    ): Flow<OrganizerProgress> = channelFlow {
        val modelMgr = localModelManager
            ?: throw IllegalStateException("LocalModelManager is required for Fast Local Mode")
        val runLogs = ArrayDeque<String>()
        fun appendLog(entry: String) {
            if (runLogs.size >= 120) {
                runLogs.removeFirst()
            }
            runLogs.addLast(entry)
        }

        try {
            send(OrganizerProgress.Scanning(0))

            repository.verifyOutputDirectoryWritable(outputTreeUri).onFailure { err ->
                val msg = err.message ?: "Output directory is not writable."
                appendLog("ERROR: $msg")
                send(OrganizerProgress.Error(msg, runLogs.toList()))
                return@channelFlow
            }

            val customConcepts: List<CategoryConcept> = if (mode == CategorizationMode.CUSTOM) {
                val parsed = LocalCategorizationPlanner.parseCustomCriteria(userCriteria)
                if (parsed.isEmpty()) {
                    send(OrganizerProgress.Error("Could not extract any categories from your custom rules."))
                    return@channelFlow
                }
                parsed
            } else {
                emptyList()
            }

            val photos = repository.listImageFiles(inputTreeUri)
            if (photos.isEmpty()) {
                send(OrganizerProgress.Error("No images found in the selected input directory."))
                return@channelFlow
            }

            appendLog("Found ${photos.size} image(s). Preparing local MobileCLIP2-S0...")
            send(OrganizerProgress.Scanning(photos.size))

            val modelFiles = modelMgr.ensureModelsDownloaded { dl ->
                val pct = if (dl.totalBytes > 0L) ((dl.downloadedBytes * 100L) / dl.totalBytes).toInt().coerceIn(0, 100) else 0
                val mbDone = dl.downloadedBytes / (1024.0 * 1024.0)
                val mbTotal = dl.totalBytes / (1024.0 * 1024.0)
                send(
                    OrganizerProgress.Processing(
                        processedCount = 0,
                        totalCount = photos.size,
                        currentBatch = dl.fileIndex + 1,
                        totalBatches = dl.totalFiles,
                        activeModel = LOCAL_MODEL_LABEL,
                        statusMessage = "Downloading ${dl.fileName}: %.1f / %.1f MB ($pct%%)".format(mbDone, mbTotal),
                        categoryCounts = emptyMap(),
                        logs = runLogs.toList(),
                        percentOverride = pct
                    )
                )
            }.getOrElse { err ->
                val msg = "Model download failed: ${err.message ?: "Network error"}"
                appendLog("ERROR: $msg")
                send(OrganizerProgress.Error(msg, runLogs.toList()))
                return@channelFlow
            }

            appendLog("MobileCLIP2-S0 ready. Encoding category prompts...")
            send(
                OrganizerProgress.Processing(
                    processedCount = 0,
                    totalCount = photos.size,
                    currentBatch = 1,
                    totalBatches = 1,
                    activeModel = LOCAL_MODEL_LABEL,
                    statusMessage = "Loading MobileCLIP2-S0 ONNX sessions...",
                    categoryCounts = emptyMap(),
                    logs = runLogs.toList(),
                    percentOverride = 0
                )
            )

            val categoryCounts = linkedMapOf<String, Int>()
            val records = mutableListOf<OrganizedFileRecord>()
            val createdFolderNames = linkedSetOf<String>()
            val failureSamples = mutableListOf<String>()
            val dirCache = mutableMapOf<String, Pair<DocumentFile, Boolean>>()
            var processedCount = 0
            var succeeded = 0
            var failed = 0

            LocalVisionLanguageEngine(modelFiles).use { vlm ->
                val concepts = if (mode == CategorizationMode.CUSTOM) {
                    customConcepts
                } else {
                    LocalCategorizationPlanner.DEFAULT_GALLERY_CONCEPTS
                }

                // Single/chunked batched text encoding with 3-prompt ensembling
                val promptsPerConcept = concepts.map { LocalCategorizationPlanner.buildEnsemblePrompts(it) }
                val flatConceptPrompts = promptsPerConcept.flatten()
                val flatConceptEmbeddings = ArrayList<FloatArray>(flatConceptPrompts.size)
                for (promptChunk in flatConceptPrompts.chunked(64)) {
                    flatConceptEmbeddings.addAll(vlm.encodeTextsBatch(promptChunk))
                }

                val conceptEmbeddings = ArrayList<Pair<String, FloatArray>>(concepts.size)
                var offset = 0
                for (i in concepts.indices) {
                    val count = promptsPerConcept[i].size
                    val avg = LocalCategorizationPlanner.averageAndNormalize(
                        flatConceptEmbeddings.subList(offset, offset + count)
                    )
                    conceptEmbeddings.add(concepts[i].folderName to avg)
                    offset += count
                }

                val negativeEmbeddings = if (mode == CategorizationMode.CUSTOM) {
                    vlm.encodeTextsBatch(LocalCategorizationPlanner.NEGATIVE_ANCHOR_PROMPTS)
                } else {
                    emptyList()
                }

                val batchSize = LOCAL_VISION_BATCH_SIZE
                val batches = photos.chunked(batchSize)
                val totalBatches = batches.size
                appendLog("Encoded ${concepts.size} category prompt ensembles. Running pipelined inference over $totalBatches batch(es)...")

                val startNs = System.nanoTime()

                coroutineScope {
                    fun preprocessBatchAsync(batch: List<GalleryPhoto>): Deferred<List<Pair<GalleryPhoto, FloatArray?>>> =
                        async(Dispatchers.IO) {
                            batch.map { photo ->
                                async(Dispatchers.IO) {
                                    photo to vlm.preprocessImageToPixels(photo.uri, repository::openInputStream)
                                }
                            }.awaitAll()
                        }

                    var currentPreprocessDeferred: Deferred<List<Pair<GalleryPhoto, FloatArray?>>>? =
                        if (batches.isNotEmpty()) preprocessBatchAsync(batches[0]) else null

                    for (batchIndex in batches.indices) {
                        currentCoroutineContext().ensureActive()
                        val currentBatchNumber = batchIndex + 1

                        val preprocessedBatch = currentPreprocessDeferred!!.await()
                        currentPreprocessDeferred = if (batchIndex + 1 < batches.size) {
                            preprocessBatchAsync(batches[batchIndex + 1])
                        } else {
                            null
                        }

                        val validPhotos = mutableListOf<GalleryPhoto>()
                        val validPixels = mutableListOf<FloatArray>()

                        for ((photo, pixels) in preprocessedBatch) {
                            if (pixels != null) {
                                validPhotos.add(photo)
                                validPixels.add(pixels)
                            } else {
                                failed++
                                processedCount++
                                appendLog("ERROR: ${photo.displayName}: Unable to decode image")
                                if (failureSamples.size < 5) {
                                    failureSamples.add("${photo.displayName}: Unable to decode image")
                                }
                            }
                        }

                        if (validPixels.isNotEmpty()) {
                            val embeddings = vlm.encodePreprocessedBatch(validPixels)
                            val assignedCategories = if (mode == CategorizationMode.CUSTOM) {
                                embeddings.map { emb ->
                                    LocalCategorizationPlanner.assignCustomCategory(
                                        imageEmbedding = emb,
                                        conceptEmbeddings = conceptEmbeddings,
                                        negativeEmbeddings = negativeEmbeddings
                                    )
                                }
                            } else {
                                LocalCategorizationPlanner.assignAutoCategories(
                                    imageEmbeddings = embeddings,
                                    conceptEmbeddings = conceptEmbeddings
                                )
                            }

                            for (i in validPhotos.indices) {
                                currentCoroutineContext().ensureActive()
                                val photo = validPhotos[i]
                                val category = assignedCategories[i]

                                val copyOutcome = repository.copyPhotoToCategory(
                                    outputTreeUri = outputTreeUri,
                                    categoryName = category,
                                    photo = photo,
                                    dirCache = dirCache
                                )
                                val copyResult = copyOutcome.getOrNull()

                                val stepMessage: String
                                if (copyResult != null) {
                                    records.add(
                                        OrganizedFileRecord(
                                            sourceUri = photo.uri.toString(),
                                            targetUri = copyResult.targetUri.toString(),
                                            fileName = copyResult.finalFileName,
                                            category = category
                                        )
                                    )
                                    copyResult.createdFolderUri?.let { createdFolderNames.add(category) }
                                    succeeded++
                                    categoryCounts[category] = (categoryCounts[category] ?: 0) + 1
                                    stepMessage = "Organized ${photo.displayName} -> $category"
                                } else {
                                    failed++
                                    val err = copyOutcome.exceptionOrNull()?.message ?: "Copy failed"
                                    appendLog("ERROR: ${photo.displayName} -> $category: $err")
                                    if (failureSamples.size < 5) {
                                        failureSamples.add("${photo.displayName}: $err")
                                    }
                                    stepMessage = "Failed ${photo.displayName}: $err"
                                }
                                processedCount++

                                send(
                                    OrganizerProgress.Processing(
                                        processedCount = processedCount,
                                        totalCount = photos.size,
                                        currentBatch = currentBatchNumber,
                                        totalBatches = totalBatches,
                                        activeModel = LOCAL_MODEL_LABEL,
                                        statusMessage = stepMessage,
                                        categoryCounts = categoryCounts.toMap(),
                                        logs = runLogs.toList()
                                    )
                                )
                            }
                        }
                    }
                }

                val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
                appendLog("Completed ${photos.size} photos locally in %.2fs.".format(elapsedSec))
            }

            send(
                OrganizerProgress.ReadyForReview(
                    RunSummary(
                        totalProcessed = processedCount,
                        succeeded = succeeded,
                        failed = failed,
                        categoryCounts = categoryCounts.toMap(),
                        records = records.toList(),
                        outputTreeUri = outputTreeUri.toString(),
                        createdFolderNames = createdFolderNames.toList(),
                        activeModelUsed = LOCAL_MODEL_LABEL,
                        failureSamples = failureSamples.toList(),
                        logs = runLogs.toList()
                    )
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected error"
            appendLog("ERROR: $msg")
            send(OrganizerProgress.Error(msg, runLogs.toList()))
        }
    }.flowOn(Dispatchers.IO)

    suspend fun acceptAndDeleteOriginals(summary: RunSummary): Int = withContext(Dispatchers.IO) {
        var deletedCount = 0
        for (record in summary.records) {
            val targetUri = Uri.parse(record.targetUri)
            if (repository.fileExists(targetUri)) {
                val sourceUri = Uri.parse(record.sourceUri)
                if (repository.deleteFile(sourceUri)) {
                    deletedCount++
                }
            }
        }
        deletedCount
    }

    suspend fun rejectAndCleanupOrganized(summary: RunSummary): Int = withContext(Dispatchers.IO) {
        var deletedCount = 0
        for (record in summary.records) {
            val targetUri = Uri.parse(record.targetUri)
            if (repository.deleteFile(targetUri)) {
                deletedCount++
            }
        }
        val outputTree = Uri.parse(summary.outputTreeUri)
        for (folderName in summary.createdFolderNames) {
            repository.deleteEmptyDirectoryIfPossible(outputTree, folderName)
        }
        deletedCount
    }

    private companion object {
        const val LOCAL_MODEL_LABEL = "MobileCLIP2-S0 (Local)"
        const val LOCAL_VISION_BATCH_SIZE = 6
    }
}
