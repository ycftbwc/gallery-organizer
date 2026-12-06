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
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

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
        val logger = ThreadSafeRunLogger()

        try {
            send(OrganizerProgress.Scanning(0))

            repository.verifyOutputDirectoryWritable(outputTreeUri).onFailure { err ->
                val msg = err.message ?: "Output directory is not writable."
                logger.append("ERROR: $msg")
                send(OrganizerProgress.Error(msg, logger.snapshot()))
                return@channelFlow
            }

            val photos = repository.listImageFiles(inputTreeUri)
            if (photos.isEmpty()) {
                send(OrganizerProgress.Error("No images found in the selected input directory."))
                return@channelFlow
            }

            logger.append("Found ${photos.size} image(s) in input folder.")
            send(OrganizerProgress.Scanning(photos.size))

            val effectiveBatchSize = batchSize.coerceIn(1, 20)
            val batches = photos.chunked(effectiveBatchSize)
            val totalBatches = batches.size

            val discoveredCategories = ConcurrentHashMap.newKeySet<String>()
            val categoryCounts = ConcurrentHashMap<String, Int>()
            val records = ConcurrentLinkedQueue<OrganizedFileRecord>()
            val createdFolderNames = ConcurrentHashMap.newKeySet<String>()
            val failureSamples = ConcurrentLinkedQueue<String>()
            val dirCache = ConcurrentHashMap<String, Pair<DocumentFile, Boolean>>()
            val filenameCache = ConcurrentHashMap<String, MutableSet<String>>()
            val copiedFilePaths = ConcurrentLinkedQueue<String>()

            val processedCount = AtomicInteger(0)
            val succeeded = AtomicInteger(0)
            val failed = AtomicInteger(0)
            val lastProgressSentMs = AtomicLong(0L)
            var activeModel = preferredModel

            suspend fun maybeSendProgress(
                currentBatch: Int,
                statusMessage: String,
                percentOverride: Int? = null,
                force: Boolean = false
            ) {
                val done = processedCount.get()
                val now = System.currentTimeMillis()
                val prev = lastProgressSentMs.get()
                if (force || done == photos.size || (now - prev >= 80L && lastProgressSentMs.compareAndSet(prev, now))) {
                    if (done == photos.size || force) {
                        lastProgressSentMs.set(now)
                    }
                    send(
                        OrganizerProgress.Processing(
                            processedCount = done,
                            totalCount = photos.size,
                            currentBatch = currentBatch,
                            totalBatches = totalBatches,
                            activeModel = activeModel,
                            statusMessage = statusMessage,
                            categoryCounts = categoryCounts.toMap(),
                            logs = logger.snapshot(),
                            percentOverride = percentOverride
                        )
                    )
                }
            }

            coroutineScope {
                fun encodeBatchAsync(batch: List<GalleryPhoto>): Deferred<List<Triple<Int, GalleryPhoto, Result<String>>>> =
                    async(Dispatchers.IO) {
                        batch.mapIndexed { idx, photo ->
                            async(Dispatchers.IO) {
                                Triple(idx, photo, imageProcessor.encodeImageForGemini(photo.uri))
                            }
                        }.awaitAll()
                    }

                var nextEncodedDeferred: Deferred<List<Triple<Int, GalleryPhoto, Result<String>>>>? =
                    if (batches.isNotEmpty()) encodeBatchAsync(batches[0]) else null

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

                        logger.append("Batch $currentBatchNumber/$totalBatches: encoding ${batch.size} image(s)...")
                        send(
                            OrganizerProgress.Processing(
                                processedCount = analyzedCount,
                                totalCount = photos.size,
                                currentBatch = currentBatchNumber,
                                totalBatches = totalBatches,
                                activeModel = activeModel,
                                statusMessage = "Encoding batch $currentBatchNumber of $totalBatches...",
                                categoryCounts = categoryCounts.toMap(),
                                logs = logger.snapshot(),
                                percentOverride = ((analyzedCount * 65) / photos.size).coerceIn(0, 65)
                            )
                        )

                        val encodedResults = nextEncodedDeferred!!.await()
                        nextEncodedDeferred = if (batchIndex + 1 < batches.size) {
                            encodeBatchAsync(batches[batchIndex + 1])
                        } else {
                            null
                        }

                        val encodedImages = mutableListOf<EncodedImage>()
                        val photoByIndex = mutableMapOf<Int, GalleryPhoto>()

                        for ((indexInBatch, photo, encodeResult) in encodedResults) {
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
                                failed.incrementAndGet()
                                analyzedCount++
                                processedCount.incrementAndGet()
                                val err = encodeResult.exceptionOrNull()?.message ?: "Image decode failed"
                                logger.append("ERROR: ${photo.displayName}: $err")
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
                                    logs = logger.snapshot(),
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
                                    logger.append(statusMsg)
                                    send(
                                        OrganizerProgress.Processing(
                                            processedCount = analyzedCount,
                                            totalCount = photos.size,
                                            currentBatch = currentBatchNumber,
                                            totalBatches = totalBatches,
                                            activeModel = activeModel,
                                            statusMessage = statusMsg,
                                            categoryCounts = categoryCounts.toMap(),
                                            logs = logger.snapshot(),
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
                            logger.append("Batch $currentBatchNumber/$totalBatches analyzed (${encodedImages.size} photos).")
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
                                logs = logger.snapshot(),
                                percentOverride = 70
                            )
                        )
                        runCatching {
                            geminiApiClient.consolidateAutoCategories(
                                apiKey = apiKey,
                                preferredModel = activeModel,
                                categorySamples = categorySamples,
                                onStatusUpdate = { msg -> logger.append(msg) }
                            )
                        }.getOrElse { err ->
                            logger.append("Category refinement skipped (${err.message ?: "error"}); using batch categories.")
                            categorySamples.keys.associateWith { it }
                        }
                    } else {
                        categorySamples.keys.associateWith { it }
                    }

                    val mergedCount = categoryMapping.count { (k, v) -> k != v }
                    if (mergedCount > 0) {
                        logger.append("Unified $mergedCount folder name(s) across gallery.")
                    }

                    val copiedDone = AtomicInteger(0)
                    val totalToCopy = classifiedPhotos.size.coerceAtLeast(1)
                    val copySemaphore = Semaphore(4)

                    classifiedPhotos.map { item ->
                        async(Dispatchers.IO) {
                            copySemaphore.withPermit {
                                currentCoroutineContext().ensureActive()
                                val finalCategory = CategorySanitizer.sanitizeFolderName(
                                    raw = categoryMapping[item.initialCategory] ?: item.initialCategory,
                                    fallback = CategorySanitizer.UNCATEGORIZED_CATEGORY
                                )

                                val copyOutcome = repository.copyPhotoToCategory(
                                    outputTreeUri = outputTreeUri,
                                    categoryName = finalCategory,
                                    photo = item.photo,
                                    dirCache = dirCache,
                                    filenameCache = filenameCache,
                                    deferMediaScan = true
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
                                    if (copyResult.targetUri.scheme == "file") {
                                        copyResult.targetUri.path?.let { copiedFilePaths.add(it) }
                                    }
                                    copyResult.createdFolderUri?.let { createdFolderNames.add(finalCategory) }
                                    succeeded.incrementAndGet()
                                    categoryCounts.merge(finalCategory, 1, Int::plus)
                                    stepMessage = "Organized ${item.photo.displayName} -> $finalCategory"
                                } else {
                                    failed.incrementAndGet()
                                    val err = copyOutcome.exceptionOrNull()?.message ?: "Copy failed"
                                    logger.append("ERROR: ${item.photo.displayName} -> $finalCategory: $err")
                                    if (failureSamples.size < 5) {
                                        failureSamples.add("${item.photo.displayName}: $err")
                                    }
                                    stepMessage = "Failed ${item.photo.displayName}: $err"
                                }
                                val doneCopy = copiedDone.incrementAndGet()
                                processedCount.incrementAndGet()
                                maybeSendProgress(
                                    currentBatch = totalBatches,
                                    statusMessage = stepMessage,
                                    percentOverride = 70 + ((doneCopy * 30) / totalToCopy).coerceIn(0, 30)
                                )
                            }
                        }
                    }.awaitAll()
                } else {
                    val copySemaphore = Semaphore(4)
                    var pendingCopyJob: Deferred<Unit>? = null

                    for ((batchIndex, batch) in batches.withIndex()) {
                        currentCoroutineContext().ensureActive()
                        val currentBatchNumber = batchIndex + 1

                        logger.append("Batch $currentBatchNumber/$totalBatches: encoding ${batch.size} image(s)...")
                        maybeSendProgress(
                            currentBatch = currentBatchNumber,
                            statusMessage = "Encoding batch $currentBatchNumber of $totalBatches...",
                            force = true
                        )

                        val encodedResults = nextEncodedDeferred!!.await()
                        nextEncodedDeferred = if (batchIndex + 1 < batches.size) {
                            encodeBatchAsync(batches[batchIndex + 1])
                        } else {
                            null
                        }

                        val encodedImages = mutableListOf<EncodedImage>()
                        val photoByIndex = mutableMapOf<Int, GalleryPhoto>()

                        for ((indexInBatch, photo, encodeResult) in encodedResults) {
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
                                failed.incrementAndGet()
                                processedCount.incrementAndGet()
                                val err = encodeResult.exceptionOrNull()?.message ?: "Image decode failed"
                                logger.append("ERROR: ${photo.displayName}: $err")
                                if (failureSamples.size < 5) {
                                    failureSamples.add("${photo.displayName}: $err")
                                }
                            }
                        }

                        if (encodedImages.isNotEmpty()) {
                            maybeSendProgress(
                                currentBatch = currentBatchNumber,
                                statusMessage = "Classifying batch $currentBatchNumber of $totalBatches with Gemini...",
                                force = true
                            )

                            val classification = geminiApiClient.classifyBatch(
                                apiKey = apiKey,
                                preferredModel = activeModel,
                                mode = mode,
                                userCriteria = userCriteria,
                                existingCategories = discoveredCategories.toSet(),
                                images = encodedImages,
                                onStatusUpdate = { statusMsg ->
                                    logger.append(statusMsg)
                                    maybeSendProgress(
                                        currentBatch = currentBatchNumber,
                                        statusMessage = statusMsg,
                                        force = true
                                    )
                                }
                            )

                            activeModel = classification.modelUsed

                            val toCopy = encodedImages.mapNotNull { encoded ->
                                val photo = photoByIndex[encoded.index] ?: return@mapNotNull null
                                val rawCategory = classification.categoriesByIndex[encoded.index]
                                val sanitizedCategory = CategorySanitizer.sanitizeFolderName(
                                    raw = rawCategory.orEmpty(),
                                    fallback = CategorySanitizer.OTHER_CATEGORY
                                )
                                discoveredCategories.add(sanitizedCategory)
                                photo to sanitizedCategory
                            }

                            pendingCopyJob?.await()
                            pendingCopyJob = async(Dispatchers.IO) {
                                val batchCopied = AtomicInteger(0)
                                val batchFailed = AtomicInteger(0)

                                toCopy.map { (photo, sanitizedCategory) ->
                                    async(Dispatchers.IO) {
                                        copySemaphore.withPermit {
                                            currentCoroutineContext().ensureActive()
                                            val copyOutcome = repository.copyPhotoToCategory(
                                                outputTreeUri = outputTreeUri,
                                                categoryName = sanitizedCategory,
                                                photo = photo,
                                                dirCache = dirCache,
                                                filenameCache = filenameCache,
                                                deferMediaScan = true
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
                                                if (copyResult.targetUri.scheme == "file") {
                                                    copyResult.targetUri.path?.let { copiedFilePaths.add(it) }
                                                }
                                                copyResult.createdFolderUri?.let { createdFolderNames.add(sanitizedCategory) }
                                                succeeded.incrementAndGet()
                                                batchCopied.incrementAndGet()
                                                categoryCounts.merge(sanitizedCategory, 1, Int::plus)
                                                stepMessage = "Organized ${photo.displayName} -> $sanitizedCategory"
                                            } else {
                                                failed.incrementAndGet()
                                                batchFailed.incrementAndGet()
                                                val err = copyOutcome.exceptionOrNull()?.message ?: "Copy failed"
                                                logger.append("ERROR: ${photo.displayName} -> $sanitizedCategory: $err")
                                                if (failureSamples.size < 5) {
                                                    failureSamples.add("${photo.displayName}: $err")
                                                }
                                                stepMessage = "Failed ${photo.displayName}: $err"
                                            }
                                            processedCount.incrementAndGet()
                                            maybeSendProgress(
                                                currentBatch = currentBatchNumber,
                                                statusMessage = stepMessage
                                            )
                                        }
                                    }
                                }.awaitAll()
                                logger.append("Batch $currentBatchNumber/$totalBatches complete: ${batchCopied.get()} copied, ${batchFailed.get()} failed.")
                            }
                        }
                    }
                    pendingCopyJob?.await()
                }
            }

            repository.scanNewFiles(copiedFilePaths.toList())

            send(
                OrganizerProgress.ReadyForReview(
                    RunSummary(
                        totalProcessed = processedCount.get(),
                        succeeded = succeeded.get(),
                        failed = failed.get(),
                        categoryCounts = categoryCounts.toMap(),
                        records = records.toList(),
                        outputTreeUri = outputTreeUri.toString(),
                        createdFolderNames = createdFolderNames.toList(),
                        activeModelUsed = activeModel,
                        failureSamples = failureSamples.toList(),
                        logs = logger.snapshot()
                    )
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected error"
            logger.append("ERROR: $msg")
            send(OrganizerProgress.Error(msg, logger.snapshot()))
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
        val logger = ThreadSafeRunLogger()

        try {
            send(OrganizerProgress.Scanning(0))

            repository.verifyOutputDirectoryWritable(outputTreeUri).onFailure { err ->
                val msg = err.message ?: "Output directory is not writable."
                logger.append("ERROR: $msg")
                send(OrganizerProgress.Error(msg, logger.snapshot()))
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

            logger.append("Found ${photos.size} image(s). Preparing local MobileCLIP2-S0...")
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
                        logs = logger.snapshot(),
                        percentOverride = pct
                    )
                )
            }.getOrElse { err ->
                val msg = "Model download failed: ${err.message ?: "Network error"}"
                logger.append("ERROR: $msg")
                send(OrganizerProgress.Error(msg, logger.snapshot()))
                return@channelFlow
            }

            logger.append("MobileCLIP2-S0 ready. Starting 3-stage concurrent pipeline...")
            send(
                OrganizerProgress.Processing(
                    processedCount = 0,
                    totalCount = photos.size,
                    currentBatch = 1,
                    totalBatches = 1,
                    activeModel = LOCAL_MODEL_LABEL,
                    statusMessage = "Loading MobileCLIP2-S0 ONNX sessions...",
                    categoryCounts = emptyMap(),
                    logs = logger.snapshot(),
                    percentOverride = 0
                )
            )

            val categoryCounts = ConcurrentHashMap<String, Int>()
            val records = ConcurrentLinkedQueue<OrganizedFileRecord>()
            val createdFolderNames = ConcurrentHashMap.newKeySet<String>()
            val failureSamples = ConcurrentLinkedQueue<String>()
            val dirCache = ConcurrentHashMap<String, Pair<DocumentFile, Boolean>>()
            val filenameCache = ConcurrentHashMap<String, MutableSet<String>>()
            val copiedFilePaths = ConcurrentLinkedQueue<String>()

            val processedCount = AtomicInteger(0)
            val succeeded = AtomicInteger(0)
            val failed = AtomicInteger(0)
            val lastProgressSentMs = AtomicLong(0L)

            suspend fun maybeSendProgress(statusMessage: String, force: Boolean = false) {
                val done = processedCount.get()
                val now = System.currentTimeMillis()
                val prev = lastProgressSentMs.get()
                if (force || done == photos.size || (now - prev >= 80L && lastProgressSentMs.compareAndSet(prev, now))) {
                    if (done == photos.size || force) {
                        lastProgressSentMs.set(now)
                    }
                    send(
                        OrganizerProgress.Processing(
                            processedCount = done,
                            totalCount = photos.size,
                            currentBatch = 1,
                            totalBatches = 1,
                            activeModel = LOCAL_MODEL_LABEL,
                            statusMessage = statusMessage,
                            categoryCounts = categoryCounts.toMap(),
                            logs = logger.snapshot()
                        )
                    )
                }
            }

            LocalVisionLanguageEngine(modelFiles).use { vlm ->
                val startNs = System.nanoTime()

                coroutineScope {
                    // Overlap text prompt encoding with Stage 1 image decoding
                    val promptsDeferred = async(Dispatchers.IO) {
                        val concepts = if (mode == CategorizationMode.CUSTOM) {
                            customConcepts
                        } else {
                            LocalCategorizationPlanner.DEFAULT_GALLERY_CONCEPTS
                        }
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
                        Triple(concepts.size, conceptEmbeddings, negativeEmbeddings)
                    }

                    // Stage 1: Parallel Decode Pool (4 workers)
                    val photoQueue = ConcurrentLinkedQueue(photos)
                    val decodedChannel = Channel<Pair<GalleryPhoto, FloatArray?>>(capacity = 16)
                    val decodeWorkersRemaining = AtomicInteger(4)

                    repeat(4) {
                        launch(Dispatchers.IO) {
                            try {
                                while (true) {
                                    currentCoroutineContext().ensureActive()
                                    val photo = photoQueue.poll() ?: break
                                    val pixels = vlm.preprocessImageToPixels(photo.uri, repository::openInputStream)
                                    decodedChannel.send(photo to pixels)
                                }
                            } finally {
                                if (decodeWorkersRemaining.decrementAndGet() == 0) {
                                    decodedChannel.close()
                                }
                            }
                        }
                    }

                    // Stage 2: Batched ORT Vision Inference
                    val copyChannel = Channel<Pair<GalleryPhoto, String>>(capacity = 32)
                    launch(Dispatchers.Default) {
                        try {
                            val (conceptCount, conceptEmbeddings, negativeEmbeddings) = promptsDeferred.await()
                            logger.append("Encoded $conceptCount category prompt ensembles. Running 3-stage pipeline...")
                            val optimalBatchSize = vlm.getOptimalBatchSize().coerceAtLeast(1)

                            while (true) {
                                currentCoroutineContext().ensureActive()
                                val first = decodedChannel.receiveCatching().getOrNull() ?: break
                                val batch = ArrayList<Pair<GalleryPhoto, FloatArray?>>(optimalBatchSize)
                                batch.add(first)
                                while (batch.size < optimalBatchSize) {
                                    val next = decodedChannel.tryReceive().getOrNull() ?: break
                                    batch.add(next)
                                }

                                val validPhotos = ArrayList<GalleryPhoto>(batch.size)
                                val validPixels = ArrayList<FloatArray>(batch.size)

                                for ((photo, pixels) in batch) {
                                    if (pixels != null) {
                                        validPhotos.add(photo)
                                        validPixels.add(pixels)
                                    } else {
                                        failed.incrementAndGet()
                                        processedCount.incrementAndGet()
                                        logger.append("ERROR: ${photo.displayName}: Unable to decode image")
                                        if (failureSamples.size < 5) {
                                            failureSamples.add("${photo.displayName}: Unable to decode image")
                                        }
                                        maybeSendProgress("Failed ${photo.displayName}: Unable to decode image")
                                    }
                                }

                                if (validPixels.isNotEmpty()) {
                                    val embeddings = vlm.encodePreprocessedBatch(validPixels)
                                    val assignedCategories = if (mode == CategorizationMode.CUSTOM) {
                                        embeddings.map { emb ->
                                            LocalCategorizationPlanner.assignCustomCategoryFast(
                                                imageEmbedding = emb,
                                                conceptEmbeddings = conceptEmbeddings,
                                                negativeEmbeddings = negativeEmbeddings
                                            )
                                        }
                                    } else {
                                        LocalCategorizationPlanner.assignAutoCategoriesFast(
                                            imageEmbeddings = embeddings,
                                            conceptEmbeddings = conceptEmbeddings
                                        )
                                    }

                                    for (i in validPhotos.indices) {
                                        copyChannel.send(validPhotos[i] to assignedCategories[i])
                                    }
                                }
                            }
                        } finally {
                            copyChannel.close()
                        }
                    }

                    // Stage 3: Parallel Copy Pool (4 workers)
                    repeat(4) {
                        launch(Dispatchers.IO) {
                            for ((photo, category) in copyChannel) {
                                currentCoroutineContext().ensureActive()
                                val copyOutcome = repository.copyPhotoToCategory(
                                    outputTreeUri = outputTreeUri,
                                    categoryName = category,
                                    photo = photo,
                                    dirCache = dirCache,
                                    filenameCache = filenameCache,
                                    deferMediaScan = true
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
                                    if (copyResult.targetUri.scheme == "file") {
                                        copyResult.targetUri.path?.let { copiedFilePaths.add(it) }
                                    }
                                    copyResult.createdFolderUri?.let { createdFolderNames.add(category) }
                                    succeeded.incrementAndGet()
                                    categoryCounts.merge(category, 1, Int::plus)
                                    stepMessage = "Organized ${photo.displayName} -> $category"
                                } else {
                                    failed.incrementAndGet()
                                    val err = copyOutcome.exceptionOrNull()?.message ?: "Copy failed"
                                    logger.append("ERROR: ${photo.displayName} -> $category: $err")
                                    if (failureSamples.size < 5) {
                                        failureSamples.add("${photo.displayName}: $err")
                                    }
                                    stepMessage = "Failed ${photo.displayName}: $err"
                                }
                                processedCount.incrementAndGet()
                                maybeSendProgress(stepMessage)
                            }
                        }
                    }
                }

                val elapsedSec = (System.nanoTime() - startNs) / 1_000_000_000.0
                logger.append("Completed ${photos.size} photos locally in %.2fs.".format(elapsedSec))
            }

            repository.scanNewFiles(copiedFilePaths.toList())

            send(
                OrganizerProgress.ReadyForReview(
                    RunSummary(
                        totalProcessed = processedCount.get(),
                        succeeded = succeeded.get(),
                        failed = failed.get(),
                        categoryCounts = categoryCounts.toMap(),
                        records = records.toList(),
                        outputTreeUri = outputTreeUri.toString(),
                        createdFolderNames = createdFolderNames.toList(),
                        activeModelUsed = LOCAL_MODEL_LABEL,
                        failureSamples = failureSamples.toList(),
                        logs = logger.snapshot()
                    )
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            val msg = e.message ?: "Unexpected error"
            logger.append("ERROR: $msg")
            send(OrganizerProgress.Error(msg, logger.snapshot()))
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

    private class ThreadSafeRunLogger {
        private val runLogs = ArrayDeque<String>()

        @Volatile
        private var cachedSnapshot: List<String> = emptyList()

        @Synchronized
        fun append(entry: String) {
            if (runLogs.size >= 120) {
                runLogs.removeFirst()
            }
            runLogs.addLast(entry)
            cachedSnapshot = runLogs.toList()
        }

        fun snapshot(): List<String> = cachedSnapshot
    }

    private companion object {
        const val LOCAL_MODEL_LABEL = "MobileCLIP2-S0 (Local)"
    }
}
