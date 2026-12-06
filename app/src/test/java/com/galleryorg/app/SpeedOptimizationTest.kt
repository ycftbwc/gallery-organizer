package com.galleryorg.app

import com.galleryorg.app.data.CategorySanitizer
import com.galleryorg.app.data.RateLimiter
import com.galleryorg.app.local.ClipBpeTokenizer
import com.galleryorg.app.local.LocalCategorizationPlanner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.sqrt

class SpeedOptimizationTest {

    private fun normalize(v: FloatArray): FloatArray {
        if (v.isEmpty()) return FloatArray(0)
        var sumSq = 0f
        for (x in v) sumSq += x * x
        val norm = sqrt(sumSq)
        if (norm == 0f) return FloatArray(v.size)
        return FloatArray(v.size) { i -> v[i] / norm }
    }

    private fun minimalClipTokenizerJson(): String = """
        {
          "model": {
            "type": "BPE",
            "vocab": {
              "s": 1,
              "k": 2,
              "y": 3,
              "y</w>": 4,
              "sk": 5,
              "sky</w>": 6,
              "<|startoftext|>": 49406,
              "<|endoftext|>": 49407
            },
            "merges": [
              "s k",
              "sk y</w>"
            ]
          }
        }
    """.trimIndent()

    @Test
    fun dotProduct_matchesCosineSimilarityAcrossLengthsOnNormalizedVectors() {
        val lengths = listOf(0, 1, 3, 4, 7, 16, 512)
        for (len in lengths) {
            val rawA = FloatArray(len) { i -> ((i * 7 + 3) % 19 - 9).toFloat() }
            val rawB = FloatArray(len) { i -> ((i * 11 + 5) % 23 - 11).toFloat() }
            val a = normalize(rawA)
            val b = normalize(rawB)

            val expected = LocalCategorizationPlanner.cosineSimilarity(a, b)
            val actual = LocalCategorizationPlanner.dotProduct(a, b)
            assertEquals("Mismatch for length $len", expected, actual, 1e-4f)
        }
    }

    @Test
    fun assignCustomCategoryFast_matchesAssignCustomCategoryOnNormalizedEmbeddings() {
        val concepts = listOf(
            "SkyPhotos" to normalize(floatArrayOf(1f, 0f, 0f)),
            "Food" to normalize(floatArrayOf(0f, 1f, 0f))
        )
        val negatives = listOf(
            normalize(floatArrayOf(0f, 0f, 1f))
        )

        val positiveImg = normalize(floatArrayOf(0.95f, 0.05f, 0.05f))
        assertEquals(
            LocalCategorizationPlanner.assignCustomCategory(positiveImg, concepts, negatives, minSimilarity = 0.20f),
            LocalCategorizationPlanner.assignCustomCategoryFast(positiveImg, concepts, negatives, minSimilarity = 0.20f)
        )
        assertEquals(
            "SkyPhotos",
            LocalCategorizationPlanner.assignCustomCategoryFast(positiveImg, concepts, negatives, minSimilarity = 0.20f)
        )

        val belowThresholdImg = normalize(floatArrayOf(0.1f, 0.1f, 0.0f))
        assertEquals(
            LocalCategorizationPlanner.assignCustomCategory(belowThresholdImg, concepts, emptyList(), minSimilarity = 0.9f),
            LocalCategorizationPlanner.assignCustomCategoryFast(belowThresholdImg, concepts, emptyList(), minSimilarity = 0.9f)
        )
        assertEquals(
            CategorySanitizer.OTHER_CATEGORY,
            LocalCategorizationPlanner.assignCustomCategoryFast(belowThresholdImg, concepts, emptyList(), minSimilarity = 0.9f)
        )

        val negativeRejectedImg = normalize(floatArrayOf(0.5f, 0.1f, 0.85f))
        assertEquals(
            LocalCategorizationPlanner.assignCustomCategory(negativeRejectedImg, concepts, negatives, minSimilarity = 0.20f),
            LocalCategorizationPlanner.assignCustomCategoryFast(negativeRejectedImg, concepts, negatives, minSimilarity = 0.20f)
        )
        assertEquals(
            CategorySanitizer.OTHER_CATEGORY,
            LocalCategorizationPlanner.assignCustomCategoryFast(negativeRejectedImg, concepts, negatives, minSimilarity = 0.20f)
        )
    }

    @Test
    fun assignAutoCategoriesFast_matchesAssignAutoCategoriesIncludingNullAndBelowThreshold() {
        val concepts = listOf(
            "Nature" to normalize(floatArrayOf(1f, 0f, 0f)),
            "Food" to normalize(floatArrayOf(0f, 1f, 0f))
        )
        val embeddings = listOf(
            normalize(floatArrayOf(0.95f, 0.05f, 0f)),
            null,
            normalize(floatArrayOf(0.05f, 0.95f, 0f)),
            normalize(floatArrayOf(0.1f, 0.1f, 0.98f))
        )

        val expected = LocalCategorizationPlanner.assignAutoCategories(
            imageEmbeddings = embeddings,
            conceptEmbeddings = concepts,
            minSimilarity = 0.25f
        )
        val actual = LocalCategorizationPlanner.assignAutoCategoriesFast(
            imageEmbeddings = embeddings,
            conceptEmbeddings = concepts,
            minSimilarity = 0.25f
        )

        assertEquals(expected, actual)
        assertEquals(
            listOf(
                "Nature",
                CategorySanitizer.UNCATEGORIZED_CATEGORY,
                "Food",
                CategorySanitizer.UNCATEGORIZED_CATEGORY
            ),
            actual
        )
    }

    @Test
    fun clipBpeTokenizer_cachingProducesIdenticalTokensAcrossRepeatedAndMixedCaseCalls() {
        val tokenizer = ClipBpeTokenizer.fromJsonString(minimalClipTokenizerJson())

        val first = tokenizer.encode("sky")
        val second = tokenizer.encode("SKY")
        val third = tokenizer.encode("Sky")
        val fourth = tokenizer.encode("sky")

        assertArrayEquals(first, second)
        assertArrayEquals(first, third)
        assertArrayEquals(first, fourth)

        val batch = tokenizer.encodeBatch(listOf("sky", "SKY", "Sky", "sky"))
        assertEquals(4 * 77, batch.size)
        for (i in 0 until 4) {
            val slice = batch.copyOfRange(i * 77, (i + 1) * 77)
            assertArrayEquals("Batch slice $i mismatch", first, slice)
        }
    }

    @Test
    fun rateLimiter_adaptiveModeIncreasesOnRateLimitAndRecoversOnSuccess() {
        val adaptiveLimiter = RateLimiter(minIntervalMs = 600L, adaptive = true)
        assertEquals(600L, adaptiveLimiter.currentIntervalMs())

        adaptiveLimiter.recordRateLimit()
        val increased = adaptiveLimiter.currentIntervalMs()
        assertTrue("Expected interval > 600ms after rate limit, got $increased", increased > 600L)

        repeat(20) {
            adaptiveLimiter.recordSuccess()
        }
        val recovered = adaptiveLimiter.currentIntervalMs()
        assertTrue("Expected interval to decrease toward 600ms, got $recovered (was $increased)", recovered < increased)
        assertTrue("Expected interval >= 600ms, got $recovered", recovered >= 600L)

        val fixedLimiter = RateLimiter(minIntervalMs = 600L, adaptive = false)
        assertEquals(600L, fixedLimiter.currentIntervalMs())
        fixedLimiter.recordRateLimit()
        assertEquals(600L, fixedLimiter.currentIntervalMs())
        fixedLimiter.recordSuccess()
        assertEquals(600L, fixedLimiter.currentIntervalMs())
    }
}
