package com.galleryorg.app.local

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import java.io.Closeable
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import kotlin.math.min
import kotlin.math.sqrt

class LocalVisionLanguageEngine(
    modelFiles: LocalModelFiles
) : Closeable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val tokenizer: ClipBpeTokenizer

    private val visionSessionOptions: OrtSession.SessionOptions
    private val textSessionOptions: OrtSession.SessionOptions

    private val visionSession: OrtSession
    private val textSession: OrtSession

    init {
        val threads = Runtime.getRuntime().availableProcessors().coerceIn(2, 6)

        visionSessionOptions = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setMemoryPatternOptimization(true)
            setCPUArenaAllocator(true)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
            runCatching {
                addXnnpack(mapOf("intra_op_num_threads" to threads.toString()))
            }
        }

        textSessionOptions = OrtSession.SessionOptions().apply {
            setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
            setIntraOpNumThreads(threads)
            setInterOpNumThreads(1)
            setMemoryPatternOptimization(true)
            setCPUArenaAllocator(true)
            setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
        }

        val executor = Executors.newFixedThreadPool(3)
        try {
            val tokenizerFuture = executor.submit(Callable {
                ClipBpeTokenizer.fromFile(modelFiles.tokenizerFile)
            })
            val visionFuture = executor.submit(Callable {
                env.createSession(modelFiles.visionModelFile.absolutePath, visionSessionOptions)
            })
            val textFuture = executor.submit(Callable {
                env.createSession(modelFiles.textModelFile.absolutePath, textSessionOptions)
            })

            tokenizer = tokenizerFuture.get()
            visionSession = visionFuture.get()
            textSession = textFuture.get()
        } finally {
            executor.shutdown()
        }
    }

    private val visionInputName: String = visionSession.inputNames.first()
    private val textInputName: String = textSession.inputNames.first()

    private val visionMaxBatchSize: Int = run {
        val tensorInfo = visionSession.inputInfo[visionInputName]?.info as? TensorInfo
        val dim0 = tensorInfo?.shape?.firstOrNull() ?: -1L
        if (dim0 > 0L) dim0.toInt() else Int.MAX_VALUE
    }

    private val textMaxBatchSize: Int = run {
        val tensorInfo = textSession.inputInfo[textInputName]?.info as? TensorInfo
        val dim0 = tensorInfo?.shape?.firstOrNull() ?: -1L
        if (dim0 > 0L) dim0.toInt() else Int.MAX_VALUE
    }

    private val tempStorageThreadLocal: ThreadLocal<ByteArray> =
        ThreadLocal.withInitial { ByteArray(64 * 1024) }

    private val targetBitmapThreadLocal: ThreadLocal<Bitmap> =
        ThreadLocal.withInitial { Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888) }

    private val filterPaintThreadLocal: ThreadLocal<Paint> =
        ThreadLocal.withInitial { Paint(Paint.FILTER_BITMAP_FLAG) }

    private val pixelBufferThreadLocal: ThreadLocal<IntArray> =
        ThreadLocal.withInitial { IntArray(IMAGE_PIXEL_COUNT) }

    private val visionFloatBufferThreadLocal: ThreadLocal<FloatBuffer?> = ThreadLocal()
    private val textLongBufferThreadLocal: ThreadLocal<LongBuffer?> = ThreadLocal()

    fun getOptimalBatchSize(): Int = min(visionMaxBatchSize, DEFAULT_VISION_BATCH_SIZE)

    fun preprocessImageToPixels(
        uri: Uri,
        openStream: (Uri) -> InputStream?
    ): FloatArray? {
        val tempStorage = tempStorageThreadLocal.get()
        val filePath = if (uri.scheme == "file") uri.path else null

        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
            inTempStorage = tempStorage
        }
        val boundsDecoded = if (filePath != null) {
            BitmapFactory.decodeFile(filePath, bounds)
            true
        } else {
            openStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, bounds)
                true
            } ?: false
        }

        if (!boundsDecoded || bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            return null
        }

        val sampleSize = calculateInSampleSize(
            width = bounds.outWidth,
            height = bounds.outHeight,
            targetShortEdge = INPUT_SIZE
        )

        val decodeOptions = BitmapFactory.Options().apply {
            inSampleSize = sampleSize
            inPreferredConfig = Bitmap.Config.RGB_565
            inScaled = false
            inTempStorage = tempStorage
        }

        var decodedBitmap = decodeBitmap(filePath, uri, openStream, decodeOptions)
        if (decodedBitmap == null) {
            decodeOptions.inPreferredConfig = Bitmap.Config.ARGB_8888
            decodedBitmap = decodeBitmap(filePath, uri, openStream, decodeOptions) ?: return null
        }

        return try {
            val srcW = decodedBitmap.width
            val srcH = decodedBitmap.height
            if (srcW <= 0 || srcH <= 0) return null

            val srcCropSize = min(srcW, srcH)
            val srcCropX = (srcW - srcCropSize) / 2
            val srcCropY = (srcH - srcCropSize) / 2

            val targetBitmap = targetBitmapThreadLocal.get()
                ?: Bitmap.createBitmap(INPUT_SIZE, INPUT_SIZE, Bitmap.Config.ARGB_8888)
            val paint = filterPaintThreadLocal.get() ?: Paint(Paint.FILTER_BITMAP_FLAG)

            val srcRect = Rect(srcCropX, srcCropY, srcCropX + srcCropSize, srcCropY + srcCropSize)
            val dstRect = Rect(0, 0, INPUT_SIZE, INPUT_SIZE)
            Canvas(targetBitmap).drawBitmap(decodedBitmap, srcRect, dstRect, paint)

            val pixels = pixelBufferThreadLocal.get() ?: IntArray(IMAGE_PIXEL_COUNT)
            targetBitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

            val nchw = FloatArray(3 * IMAGE_PIXEL_COUNT)
            val gOffset = IMAGE_PIXEL_COUNT
            val bOffset = 2 * IMAGE_PIXEL_COUNT
            val inv255 = 1f / 255f

            for (i in 0 until IMAGE_PIXEL_COUNT) {
                val argb = pixels[i]
                nchw[i] = ((argb shr 16) and 0xFF) * inv255
                nchw[gOffset + i] = ((argb shr 8) and 0xFF) * inv255
                nchw[bOffset + i] = (argb and 0xFF) * inv255
            }

            nchw
        } finally {
            decodedBitmap.recycle()
        }
    }

    private fun decodeBitmap(
        filePath: String?,
        uri: Uri,
        openStream: (Uri) -> InputStream?,
        options: BitmapFactory.Options
    ): Bitmap? {
        return if (filePath != null) {
            BitmapFactory.decodeFile(filePath, options)
        } else {
            openStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, options)
            }
        }
    }

    fun encodePreprocessedBatch(batchPixels: List<FloatArray>): List<FloatArray> {
        if (batchPixels.isEmpty()) return emptyList()
        if (batchPixels.size > visionMaxBatchSize) {
            val all = ArrayList<FloatArray>(batchPixels.size)
            for (chunk in batchPixels.chunked(visionMaxBatchSize)) {
                all.addAll(encodePreprocessedBatchInternal(chunk))
            }
            return all
        }
        return encodePreprocessedBatchInternal(batchPixels)
    }

    @Synchronized
    private fun encodePreprocessedBatchInternal(batchPixels: List<FloatArray>): List<FloatArray> {
        val batchSize = batchPixels.size
        val floatCount = batchSize * 3 * IMAGE_PIXEL_COUNT
        var floatBuffer = visionFloatBufferThreadLocal.get()
        if (floatBuffer == null || floatBuffer.capacity() < floatCount) {
            floatBuffer = ByteBuffer
                .allocateDirect(floatCount * Float.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asFloatBuffer()
            visionFloatBufferThreadLocal.set(floatBuffer)
        }

        floatBuffer.clear()
        for (pixels in batchPixels) {
            floatBuffer.put(pixels)
        }
        floatBuffer.flip()

        val shape = longArrayOf(batchSize.toLong(), 3L, INPUT_SIZE.toLong(), INPUT_SIZE.toLong())
        return OnnxTensor.createTensor(env, floatBuffer, shape).use { inputTensor ->
            visionSession.run(mapOf(visionInputName to inputTensor)).use { result ->
                extractAndNormalizeEmbeddings(result, batchSize)
            }
        }
    }

    fun encodeTextsBatch(texts: List<String>): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        if (texts.size > textMaxBatchSize) {
            val all = ArrayList<FloatArray>(texts.size)
            for (chunk in texts.chunked(textMaxBatchSize)) {
                all.addAll(encodeTextsBatchInternal(chunk))
            }
            return all
        }
        return encodeTextsBatchInternal(texts)
    }

    @Synchronized
    private fun encodeTextsBatchInternal(texts: List<String>): List<FloatArray> {
        val batchSize = texts.size
        val tokenBatches = tokenizer.encodeBatch(texts, TEXT_CONTEXT_LENGTH)
        val longCount = batchSize * TEXT_CONTEXT_LENGTH
        var longBuffer = textLongBufferThreadLocal.get()
        if (longBuffer == null || longBuffer.capacity() < longCount) {
            longBuffer = ByteBuffer
                .allocateDirect(longCount * Long.SIZE_BYTES)
                .order(ByteOrder.nativeOrder())
                .asLongBuffer()
            textLongBufferThreadLocal.set(longBuffer)
        }

        longBuffer.clear()
        longBuffer.put(tokenBatches)
        longBuffer.flip()

        val shape = longArrayOf(batchSize.toLong(), TEXT_CONTEXT_LENGTH.toLong())
        return OnnxTensor.createTensor(env, longBuffer, shape).use { inputTensor ->
            textSession.run(mapOf(textInputName to inputTensor)).use { result ->
                extractAndNormalizeEmbeddings(result, batchSize)
            }
        }
    }

    override fun close() {
        runCatching { visionSession.close() }
        runCatching { textSession.close() }
        runCatching { visionSessionOptions.close() }
        runCatching { textSessionOptions.close() }
    }

    private fun extractAndNormalizeEmbeddings(
        result: OrtSession.Result,
        expectedBatchSize: Int
    ): List<FloatArray> {
        val outputTensor = result[0] as? OnnxTensor
            ?: throw IllegalStateException("Expected OnnxTensor output from ONNX Runtime")

        val shape = outputTensor.info.shape
        val embeddingDim = if (shape.size >= 2) shape[1].toInt() else {
            val total = outputTensor.floatBuffer.remaining()
            total / expectedBatchSize
        }

        val buffer = outputTensor.floatBuffer
        buffer.rewind()

        val embeddings = ArrayList<FloatArray>(expectedBatchSize)
        for (b in 0 until expectedBatchSize) {
            val vec = FloatArray(embeddingDim)
            buffer.get(vec)
            l2NormalizeInPlace(vec)
            embeddings.add(vec)
        }
        return embeddings
    }

    private fun l2NormalizeInPlace(vec: FloatArray) {
        val len = vec.size
        var sum0 = 0f
        var sum1 = 0f
        var sum2 = 0f
        var sum3 = 0f
        var i = 0
        val limit = len - 3
        while (i < limit) {
            val v0 = vec[i]
            val v1 = vec[i + 1]
            val v2 = vec[i + 2]
            val v3 = vec[i + 3]
            sum0 += v0 * v0
            sum1 += v1 * v1
            sum2 += v2 * v2
            sum3 += v3 * v3
            i += 4
        }
        var sumSq = sum0 + sum1 + sum2 + sum3
        while (i < len) {
            val v = vec[i]
            sumSq += v * v
            i++
        }

        val norm = sqrt(sumSq)
        if (norm > 1e-12f) {
            val invNorm = 1f / norm
            var j = 0
            while (j < limit) {
                vec[j] *= invNorm
                vec[j + 1] *= invNorm
                vec[j + 2] *= invNorm
                vec[j + 3] *= invNorm
                j += 4
            }
            while (j < len) {
                vec[j] *= invNorm
                j++
            }
        }
    }

    private fun calculateInSampleSize(
        width: Int,
        height: Int,
        targetShortEdge: Int
    ): Int {
        var inSampleSize = 1
        val shortEdge = min(width, height)
        if (shortEdge > targetShortEdge) {
            val halfShort = shortEdge / 2
            while ((halfShort / inSampleSize) >= targetShortEdge) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    companion object {
        const val INPUT_SIZE = 256
        const val IMAGE_PIXEL_COUNT = INPUT_SIZE * INPUT_SIZE
        const val TEXT_CONTEXT_LENGTH = 77
        const val DEFAULT_VISION_BATCH_SIZE = 8
    }
}
