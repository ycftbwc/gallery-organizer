package com.galleryorg.app

import com.galleryorg.app.data.CategorySanitizer
import com.galleryorg.app.local.ClipBpeTokenizer
import com.galleryorg.app.local.LocalCategorizationPlanner
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalVlmPlannerAndTokenizerTest {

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
    fun clipBpeTokenizer_encodesLowercaseBpeWithSpecialTokensAndPadding() {
        val tokenizer = ClipBpeTokenizer.fromJsonString(minimalClipTokenizerJson())

        val tokens = tokenizer.encode("SKY")
        assertEquals(77, tokens.size)
        assertEquals(49406L, tokens[0])
        assertEquals(6L, tokens[1])
        assertEquals(49407L, tokens[2])
        for (i in 3 until 77) {
            assertEquals(0L, tokens[i])
        }
    }

    @Test
    fun clipBpeTokenizer_encodeBatchReturnsConcatenatedPaddedSequences() {
        val tokenizer = ClipBpeTokenizer.fromJsonString(minimalClipTokenizerJson())

        val batch = tokenizer.encodeBatch(listOf("sky", "SKY"))
        assertEquals(2 * 77, batch.size)

        val first = batch.copyOfRange(0, 77)
        val second = batch.copyOfRange(77, 154)
        assertArrayEquals(first, second)
        assertEquals(49406L, first[0])
        assertEquals(6L, first[1])
        assertEquals(49407L, first[2])
    }

    @Test
    fun parseCustomCriteria_extractsFolderNameAndQueryFromSentence() {
        val concepts = LocalCategorizationPlanner.parseCustomCriteria(
            "Put sky photos inside SkyPhotos directory"
        )

        assertEquals(1, concepts.size)
        assertEquals("SkyPhotos", concepts[0].folderName)
        assertTrue(concepts[0].queryText.lowercase().contains("sky"))
    }

    @Test
    fun parseCustomCriteria_parsesCommaSeparatedList() {
        val concepts = LocalCategorizationPlanner.parseCustomCriteria(
            "Receipts, Family, Travel"
        )

        assertEquals(
            listOf("Receipts", "Family", "Travel"),
            concepts.map { it.folderName }
        )
    }

    @Test
    fun assignCustomCategory_returnsMatchingFolderWhenAboveThresholdAndNegatives() {
        val result = LocalCategorizationPlanner.assignCustomCategory(
            imageEmbedding = floatArrayOf(1f, 0f),
            conceptEmbeddings = listOf("SkyPhotos" to floatArrayOf(1f, 0f)),
            negativeEmbeddings = listOf(floatArrayOf(0f, 1f)),
            minSimilarity = 0.19f
        )

        assertEquals("SkyPhotos", result)
    }

    @Test
    fun assignCustomCategory_returnsOtherWhenBelowThreshold() {
        val result = LocalCategorizationPlanner.assignCustomCategory(
            imageEmbedding = floatArrayOf(0.1f, 0.99f),
            conceptEmbeddings = listOf("SkyPhotos" to floatArrayOf(1f, 0f)),
            negativeEmbeddings = emptyList(),
            minSimilarity = 0.5f
        )

        assertEquals(CategorySanitizer.OTHER_CATEGORY, result)
    }

    @Test
    fun assignCustomCategory_returnsOtherWhenBeatenByNegativeAnchor() {
        val result = LocalCategorizationPlanner.assignCustomCategory(
            imageEmbedding = floatArrayOf(0.6f, 0.8f),
            conceptEmbeddings = listOf("SkyPhotos" to floatArrayOf(1f, 0f)),
            negativeEmbeddings = listOf(floatArrayOf(0f, 1f)),
            minSimilarity = 0.19f
        )

        assertEquals(CategorySanitizer.OTHER_CATEGORY, result)
    }

    @Test
    fun assignAutoCategories_mapsNullToUncategorizedAndValidToBestCategory() {
        val concepts = listOf(
            "Nature" to floatArrayOf(1f, 0f),
            "Food" to floatArrayOf(0f, 1f)
        )
        val embeddings = listOf(
            floatArrayOf(0.95f, 0.05f),
            null,
            floatArrayOf(0.1f, 0.99f)
        )

        val assigned = LocalCategorizationPlanner.assignAutoCategories(
            imageEmbeddings = embeddings,
            conceptEmbeddings = concepts,
            minSimilarity = 0.17f
        )

        assertEquals(
            listOf("Nature", CategorySanitizer.UNCATEGORIZED_CATEGORY, "Food"),
            assigned
        )
    }
}
