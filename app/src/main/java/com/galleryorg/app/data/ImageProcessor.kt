package com.galleryorg.app.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

class ImageProcessor(private val contentResolver: ContentResolver) {

    private val tempStorageThreadLocal = object : ThreadLocal<ByteArray>() {
        override fun initialValue(): ByteArray = ByteArray(64 * 1024)
    }

    private val outputStreamThreadLocal = object : ThreadLocal<ByteArrayOutputStream>() {
        override fun initialValue(): ByteArrayOutputStream = ByteArrayOutputStream(32 * 1024)
    }

    fun encodeImageForGemini(
        uri: Uri,
        maxDimension: Int = 360,
        jpegQuality: Int = 65
    ): Result<String> {
        var decodedBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null

        return try {
            val tempStorage = tempStorageThreadLocal.get()!!
            val filePath = if (uri.scheme == "file") uri.path else null

            val boundsOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
                inTempStorage = tempStorage
            }

            if (filePath != null) {
                BitmapFactory.decodeFile(filePath, boundsOptions)
            } else {
                val boundsStreamOpened = openStream(uri)?.use { stream ->
                    BitmapFactory.decodeStream(stream, null, boundsOptions)
                    true
                } ?: false

                if (!boundsStreamOpened) {
                    return Result.failure(IllegalStateException("Unable to open input stream for image"))
                }
            }

            val srcWidth = boundsOptions.outWidth
            val srcHeight = boundsOptions.outHeight
            if (srcWidth <= 0 || srcHeight <= 0) {
                return Result.failure(IllegalStateException("Unable to decode image bounds (${srcWidth}x$srcHeight)"))
            }

            val sampleSize = calculateInSampleSize(srcWidth, srcHeight, maxDimension)
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.RGB_565
                inScaled = false
                inTempStorage = tempStorage
            }

            decodedBitmap = decodeBitmap(uri, filePath, decodeOptions)
                ?: run {
                    decodeOptions.inPreferredConfig = Bitmap.Config.ARGB_8888
                    decodeBitmap(uri, filePath, decodeOptions)
                }
                ?: return Result.failure(IllegalStateException("BitmapFactory decode returned null"))

            val targetBitmap = if (decodedBitmap.width > maxDimension || decodedBitmap.height > maxDimension) {
                val scale = maxDimension.toFloat() / max(decodedBitmap.width, decodedBitmap.height).toFloat()
                val targetWidth = (decodedBitmap.width * scale).roundToInt().coerceAtLeast(1)
                val targetHeight = (decodedBitmap.height * scale).roundToInt().coerceAtLeast(1)
                val bitmap = Bitmap.createBitmap(targetWidth, targetHeight, Bitmap.Config.RGB_565)
                val canvas = Canvas(bitmap)
                val paint = Paint(Paint.FILTER_BITMAP_FLAG)
                canvas.drawBitmap(decodedBitmap, null, Rect(0, 0, targetWidth, targetHeight), paint)
                scaledBitmap = bitmap
                bitmap
            } else {
                decodedBitmap
            }

            val outputStream = outputStreamThreadLocal.get()!!.apply { reset() }
            val compressed = targetBitmap.compress(
                Bitmap.CompressFormat.JPEG,
                jpegQuality.coerceIn(10, 100),
                outputStream
            )
            if (!compressed) {
                return Result.failure(IllegalStateException("JPEG compression failed"))
            }

            Result.success(Base64.encodeToString(outputStream.toByteArray(), Base64.NO_WRAP))
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            if (scaledBitmap != null && scaledBitmap !== decodedBitmap && !scaledBitmap.isRecycled) {
                scaledBitmap.recycle()
            }
            if (decodedBitmap != null && !decodedBitmap.isRecycled) {
                decodedBitmap.recycle()
            }
        }
    }

    private fun decodeBitmap(
        uri: Uri,
        filePath: String?,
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

    private fun openStream(uri: Uri): InputStream? {
        return contentResolver.openInputStream(uri)
    }

    private fun calculateInSampleSize(width: Int, height: Int, maxDimension: Int): Int {
        var inSampleSize = 1
        val maxSide = max(width, height)
        if (maxSide > maxDimension) {
            var halfSide = maxSide / 2
            while (halfSide >= maxDimension) {
                inSampleSize *= 2
                halfSide /= 2
            }
        }
        return inSampleSize
    }
}
