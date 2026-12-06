package com.galleryorg.app

import com.galleryorg.app.data.CategorizationMode
import com.galleryorg.app.data.CategorySanitizer
import com.galleryorg.app.data.EncodedImage
import com.galleryorg.app.data.GeminiPromptBuilder
import com.galleryorg.app.data.RateLimiter
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class GeminiParserAndPlannerTest {

    @Test
    fun buildPrompt_autoModeIncludesExistingCategories() {
        val prompt = GeminiPromptBuilder.buildPrompt(
            mode = CategorizationMode.AUTO,
            userCriteria = "",
            existingCategories = setOf("Nature", "Receipts"),
            batchCount = 5
        )
        assertTrue(prompt.contains("Nature"))
        assertTrue(prompt.contains("Receipts"))
        assertTrue(prompt.contains("THESE pictures"))
    }

    @Test
    fun parseConsolidationResponse_mergesAndSanitizesCategories() {
        val responseBody = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "{\"mappings\":[{\"from\":\"Cat\",\"to\":\"Cats\"},{\"from\":\"Kittens\",\"to\":\"Cats\"},{\"from\":\"ConcertNight\",\"to\":\"../Live/Music\"}]}"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val mapping = GeminiPromptBuilder.parseConsolidationResponse(
            rawResponseBody = responseBody,
            originalCategories = setOf("Cat", "Kittens", "ConcertNight", "Receipts")
        )

        assertEquals("Cats", mapping["Cat"])
        assertEquals("Cats", mapping["Kittens"])
        assertEquals("LiveMusic", mapping["ConcertNight"])
        assertEquals("Receipts", mapping["Receipts"])
    }

    @Test
    fun buildPrompt_customModeIncludesUserCriteriaAndOtherFallbackRule() {
        val prompt = GeminiPromptBuilder.buildPrompt(
            mode = CategorizationMode.CUSTOM,
            userCriteria = "Group by pets and landscapes",
            existingCategories = emptySet(),
            batchCount = 3
        )
        assertTrue(prompt.contains("Group by pets and landscapes"))
        assertTrue(prompt.contains(CategorySanitizer.OTHER_CATEGORY))
    }

    @Test
    fun buildRequestJson_containsRequiredSchemaAndInlineData() {
        val images = listOf(
            EncodedImage(
                index = 0,
                sourceUri = "content://media/external/images/media/1",
                displayName = "img1.jpg",
                base64Jpeg = "BASE64_PAYLOAD_ONE"
            ),
            EncodedImage(
                index = 1,
                sourceUri = "content://media/external/images/media/2",
                displayName = "img2.jpg",
                base64Jpeg = "BASE64_PAYLOAD_TWO"
            )
        )

        val json = GeminiPromptBuilder.buildRequestJson("Categorize these", images)

        assertTrue(json.contains("responseMimeType"))
        assertTrue(json.contains("application/json"))
        assertTrue(json.contains("responseSchema"))
        assertTrue(json.contains("inlineData"))
        assertTrue(json.contains("BASE64_PAYLOAD_ONE"))
        assertTrue(json.contains("BASE64_PAYLOAD_TWO"))
    }

    @Test
    fun parseCategorizationResponse_standardGeminiEnvelope() {
        val responseBody = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "{\"results\":[{\"index\":0,\"category\":\"Pets\"},{\"index\":1,\"category\":\"Food\"}]}"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val result = GeminiPromptBuilder.parseCategorizationResponse(
            rawResponseBody = responseBody,
            expectedIndices = listOf(0, 1),
            mode = CategorizationMode.AUTO
        )

        assertEquals("Pets", result[0])
        assertEquals("Food", result[1])
    }

    @Test
    fun parseCategorizationResponse_markdownFencedJson() {
        val responseBody = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "```json\n{\"results\":[{\"index\":0,\"category\":\"Travel\"}]}\n```"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val result = GeminiPromptBuilder.parseCategorizationResponse(
            rawResponseBody = responseBody,
            expectedIndices = listOf(0),
            mode = CategorizationMode.CUSTOM
        )

        assertEquals("Travel", result[0])
    }

    @Test
    fun parseCategorizationResponse_missingIndicesFallBackByMode() {
        val responseBody = """
            {
              "candidates": [
                {
                  "content": {
                    "parts": [
                      {
                        "text": "{\"results\":[{\"index\":0,\"category\":\"Documents\"}]}"
                      }
                    ]
                  }
                }
              ]
            }
        """.trimIndent()

        val customResult = GeminiPromptBuilder.parseCategorizationResponse(
            rawResponseBody = responseBody,
            expectedIndices = listOf(0, 1),
            mode = CategorizationMode.CUSTOM
        )
        assertEquals("Documents", customResult[0])
        assertEquals(CategorySanitizer.OTHER_CATEGORY, customResult[1])

        val autoResult = GeminiPromptBuilder.parseCategorizationResponse(
            rawResponseBody = responseBody,
            expectedIndices = listOf(0, 1),
            mode = CategorizationMode.AUTO
        )
        assertEquals("Documents", autoResult[0])
        assertEquals(CategorySanitizer.UNCATEGORIZED_CATEGORY, autoResult[1])
    }

    @Test
    fun parseCategorizationResponse_malformedJsonFallsBackGracefully() {
        val malformed = "{not valid json"

        val customResult = GeminiPromptBuilder.parseCategorizationResponse(
            rawResponseBody = malformed,
            expectedIndices = listOf(0, 1),
            mode = CategorizationMode.CUSTOM
        )
        assertEquals(CategorySanitizer.OTHER_CATEGORY, customResult[0])
        assertEquals(CategorySanitizer.OTHER_CATEGORY, customResult[1])

        val autoResult = GeminiPromptBuilder.parseCategorizationResponse(
            rawResponseBody = malformed,
            expectedIndices = listOf(0),
            mode = CategorizationMode.AUTO
        )
        assertEquals(CategorySanitizer.UNCATEGORIZED_CATEGORY, autoResult[0])
    }

    @Test
    fun rateLimiter_acquireRequestsDelayWhenCalledTooSoonAndNoDelayAfterInterval() = runTest {
        var nowMs = 1000L
        val recordedDelays = mutableListOf<Long>()
        val limiter = RateLimiter(
            minIntervalMs = 2200L,
            clock = { nowMs },
            sleeper = { delayMs ->
                recordedDelays.add(delayMs)
                nowMs += delayMs
            }
        )

        // First call: no prior request, should not sleep
        limiter.acquire()
        assertTrue(recordedDelays.isEmpty())

        // Second call 500ms later: should sleep for 1700ms
        nowMs += 500L
        limiter.acquire()
        assertEquals(listOf(1700L), recordedDelays)

        // Third call after >= 2200ms elapsed: should not sleep
        nowMs += 2500L
        limiter.acquire()
        assertEquals(listOf(1700L), recordedDelays)
    }

    @Test
    fun rateLimiter_computeBackoffMsHonorsRetryAfterAndGrowsExponentially() {
        val limiter = RateLimiter()

        assertEquals(5000L, limiter.computeBackoffMs(attempt = 0, retryAfterSeconds = 5L))
        assertEquals(12000L, limiter.computeBackoffMs(attempt = 3, retryAfterSeconds = 12L))

        val b0 = limiter.computeBackoffMs(attempt = 0, retryAfterSeconds = null)
        val b1 = limiter.computeBackoffMs(attempt = 1, retryAfterSeconds = null)
        val b2 = limiter.computeBackoffMs(attempt = 2, retryAfterSeconds = null)

        assertTrue("Expected b0 > 0, got $b0", b0 > 0)
        assertTrue("Expected b1 > b0 ($b1 <= $b0)", b1 > b0)
        assertTrue("Expected b2 > b1 ($b2 <= $b1)", b2 > b1)
    }
}
