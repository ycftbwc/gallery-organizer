package com.galleryorg.app.local

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import ai.onnxruntime.TensorInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.Closeable
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

class LocalVisionLanguageEngine(
    modelFiles: LocalModelFiles
) : Closeable {

    private val env: OrtEnvironment = OrtEnvironment.getEnvironment()
    private val tokenizer: ClipBpeTokenizer = ClipBpeTokenizer.fromFile(modelFiles.tokenizerFile)

    private val sessionOptions: OrtSession.SessionOptions = OrtSession.SessionOptions().apply {
        setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
        setIntraOpNumThreads(Runtime.getRuntime().availableProcessors().coerceIn(2, 6))
        setInterOpNumThreads(1)
        setMemoryPatternOptimization(true)
    }

    private val visionSession: OrtSession = env.createSession(
        modelFiles.visionModelFile.absolutePath,
        sessionOptions
    )

    private val textSession: OrtSession = env.createSession(
        modelFiles.textModelFile.absolutePath,
        sessionOptions
    )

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

    private val pixelBufferThreadLocal: ThreadLocal<IntArray> =
        ThreadLocal.withInitial { IntArray(IMAGE_PIXEL_COUNT) }

    fun preprocessImageToPixels(
        uri: Uri,
        openStream: (Uri) -> InputStream?
    ): FloatArray? {
        val bounds = BitmapFactory.Options().apply {
            inJustDecodeBounds = true
        }
        val boundsDecoded = openStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, bounds)
            true
        } ?: false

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
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }

        val decodedBitmap = openStream(uri)?.use { stream ->
            BitmapFactory.decodeStream(stream, null, decodeOptions)
        } ?: return null

        var scaledBitmap: Bitmap? = null
        var croppedBitmap: Bitmap? = null

        return try {
            val srcW = decodedBitmap.width
            val srcH = decodedBitmap.height
            if (srcW <= 0 || srcH <= 0) return null

            val shortEdge = min(srcW, srcH)
            val scale = INPUT_SIZE.toFloat() / shortEdge.toFloat()
            val targetW = max(INPUT_SIZE, (srcW * scale).roundToInt())
            val targetH = max(INPUT_SIZE, (srcH * scale).roundToInt())

            scaledBitmap = if (targetW == srcW && targetH == srcH) {
                decodedBitmap
            } else {
                Bitmap.createScaledBitmap(decodedBitmap, targetW, targetH, true)
            }

            val cropX = ((scaledBitmap.width - INPUT_SIZE) / 2).coerceAtLeast(0)
            val cropY = ((scaledBitmap.height - INPUT_SIZE) / 2).coerceAtLeast(0)

            croppedBitmap = if (
                cropX == 0 &&
                cropY == 0 &&
                scaledBitmap.width == INPUT_SIZE &&
                scaledBitmap.height == INPUT_SIZE
            ) {
                scaledBitmap
            } else {
                Bitmap.createBitmap(scaledBitmap, cropX, cropY, INPUT_SIZE, INPUT_SIZE)
            }

            val pixels = pixelBufferThreadLocal.get() ?: IntArray(IMAGE_PIXEL_COUNT)
            croppedBitmap.getPixels(pixels, 0, INPUT_SIZE, 0, 0, INPUT_SIZE, INPUT_SIZE)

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
            if (croppedBitmap != null && croppedBitmap !== scaledBitmap && croppedBitmap !== decodedBitmap) {
                croppedBitmap.recycle()
            }
            if (scaledBitmap != null && scaledBitmap !== decodedBitmap) {
                scaledBitmap.recycle()
            }
            decodedBitmap.recycle()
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

    private fun encodePreprocessedBatchInternal(batchPixels: List<FloatArray>): List<FloatArray> {
        val batchSize = batchPixels.size
        val floatCount = batchSize * 3 * IMAGE_PIXEL_COUNT
        val floatBuffer: FloatBuffer = ByteBuffer
            .allocateDirect(floatCount * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asFloatBuffer()

        for (pixels in batchPixels) {
            floatBuffer.put(pixels)
        }
        floatBuffer.rewind()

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

    private fun encodeTextsBatchInternal(texts: List<String>): List<FloatArray> {
        val batchSize = texts.size
        val tokenBatches = tokenizer.encodeBatch(texts, TEXT_CONTEXT_LENGTH)
        val longBuffer: LongBuffer = ByteBuffer
            .allocateDirect(batchSize * TEXT_CONTEXT_LENGTH * Long.SIZE_BYTES)
            .order(ByteOrder.nativeOrder())
            .asLongBuffer()

        longBuffer.put(tokenBatches)
        longBuffer.rewind()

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
        runCatching { sessionOptions.close() }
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
        var sumSq = 0f
        for (v in vec) {
            sumSq += v * v
        }
        val norm = sqrt(sumSq)
        if (norm > 1e-12f) {
            val invNorm = 1f / norm
            for (i in vec.indices) {
                vec[i] *= invNorm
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
    }
}
