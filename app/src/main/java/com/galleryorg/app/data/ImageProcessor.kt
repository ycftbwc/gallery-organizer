package com.galleryorg.app.data

import android.content.ContentResolver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import kotlin.math.max
import kotlin.math.roundToInt

class ImageProcessor(private val contentResolver: ContentResolver) {

    fun encodeImageForGemini(
        uri: Uri,
        maxDimension: Int = 448,
        jpegQuality: Int = 70
    ): Result<String> {
        var decodedBitmap: Bitmap? = null
        var scaledBitmap: Bitmap? = null

        return try {
            val boundsOptions = BitmapFactory.Options().apply {
                inJustDecodeBounds = true
            }

            val boundsStreamOpened = openStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, boundsOptions)
                true
            } ?: false

            if (!boundsStreamOpened) {
                return Result.failure(IllegalStateException("Unable to open input stream for image"))
            }

            val srcWidth = boundsOptions.outWidth
            val srcHeight = boundsOptions.outHeight
            if (srcWidth <= 0 || srcHeight <= 0) {
                return Result.failure(IllegalStateException("Unable to decode image bounds (${srcWidth}x$srcHeight)"))
            }

            val sampleSize = calculateInSampleSize(srcWidth, srcHeight, maxDimension)
            val decodeOptions = BitmapFactory.Options().apply {
                inSampleSize = sampleSize
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }

            decodedBitmap = openStream(uri)?.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOptions)
            } ?: return Result.failure(IllegalStateException("BitmapFactory.decodeStream returned null"))

            val targetBitmap = if (decodedBitmap.width > maxDimension || decodedBitmap.height > maxDimension) {
                val scale = maxDimension.toFloat() / max(decodedBitmap.width, decodedBitmap.height).toFloat()
                val targetWidth = (decodedBitmap.width * scale).roundToInt().coerceAtLeast(1)
                val targetHeight = (decodedBitmap.height * scale).roundToInt().coerceAtLeast(1)
                scaledBitmap = Bitmap.createScaledBitmap(decodedBitmap, targetWidth, targetHeight, true)
                scaledBitmap
            } else {
                decodedBitmap
            }

            val outputStream = ByteArrayOutputStream()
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

    private fun openStream(uri: Uri): InputStream? {
        return if (uri.scheme == "file") {
            uri.path?.let { FileInputStream(File(it)) }
        } else {
            contentResolver.openInputStream(uri)
        }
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
