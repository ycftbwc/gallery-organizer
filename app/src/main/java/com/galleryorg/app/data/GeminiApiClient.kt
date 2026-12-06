package com.galleryorg.app.data

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class RateLimiter(
    private val minIntervalMs: Long = 2200L,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) }
) {
    private val mutex = Mutex()
    private var lastRequestTimeMs: Long = 0L

    suspend fun acquire() {
        mutex.withLock {
            val now = clock()
            val elapsed = now - lastRequestTimeMs
            if (lastRequestTimeMs > 0L && elapsed < minIntervalMs) {
                val waitMs = minIntervalMs - elapsed
                sleeper(waitMs)
            }
            lastRequestTimeMs = clock()
        }
    }

    fun computeBackoffMs(attempt: Int, retryAfterSeconds: Long? = null): Long {
        if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            return (retryAfterSeconds * 1000L).coerceAtMost(60_000L)
        }
        val clampedAttempt = attempt.coerceIn(0, 4)
        return (2000L * (1L shl clampedAttempt)).coerceAtMost(32_000L)
    }
}

object GeminiPromptBuilder {

    private val lenientJson = Json {
        ignoreUnknownKeys = true
        isLenient = true
    }

    fun buildPrompt(
        mode: CategorizationMode,
        userCriteria: String,
        existingCategories: Set<String>,
        batchCount: Int
    ): String {
        val existingList = existingCategories
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .sorted()

        return when (mode) {
            CategorizationMode.AUTO -> buildString {
                appendLine("You are an image organizer. Classify each of the $batchCount images into a clean, consistent short folder name (1-2 words, e.g., Sky, Food, Pets, Documents, Portraits, Nature, Screenshots).")
                if (existingList.isNotEmpty()) {
                    appendLine("Reuse existing category names when appropriate: ${existingList.joinToString(", ")}.")
                }
                appendLine("Return JSON matching the schema with an entry for every image index.")
            }

            CategorizationMode.CUSTOM -> buildString {
                appendLine("You are an image organizer. Strictly follow the user's categorization criteria below for all $batchCount images:")
                appendLine("User criteria: ${userCriteria.trim()}")
                appendLine("Assign the exact folder names requested by the user.")
                appendLine("You MUST assign \"${CategorySanitizer.OTHER_CATEGORY}\" for any photo that does not match the user's criteria.")
                if (existingList.isNotEmpty()) {
                    appendLine("Existing categories so far: ${existingList.joinToString(", ")}.")
                }
                appendLine("Return JSON matching the schema with an entry for every image index.")
            }
        }
    }

    fun buildRequestJson(prompt: String, images: List<EncodedImage>): String {
        val partsArray = buildJsonArray {
            add(buildJsonObject {
                put("text", prompt)
            })
            for (img in images) {
                add(buildJsonObject {
                    put("text", "Image index: ${img.index}")
                })
                add(buildJsonObject {
                    put("inlineData", buildJsonObject {
                        put("mimeType", "image/jpeg")
                        put("data", img.base64Jpeg)
                    })
                })
            }
        }

        val responseSchema = buildJsonObject {
            put("type", "OBJECT")
            put("properties", buildJsonObject {
                put("results", buildJsonObject {
                    put("type", "ARRAY")
                    put("items", buildJsonObject {
                        put("type", "OBJECT")
                        put("properties", buildJsonObject {
                            put("index", buildJsonObject {
                                put("type", "INTEGER")
                            })
                            put("category", buildJsonObject {
                                put("type", "STRING")
                            })
                        })
                        put("required", JsonArray(listOf(JsonPrimitive("index"), JsonPrimitive("category"))))
                    })
                })
            })
            put("required", JsonArray(listOf(JsonPrimitive("results"))))
        }

        val root = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", partsArray)
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.1)
                put("responseMimeType", "application/json")
                put("responseSchema", responseSchema)
            })
        }

        return root.toString()
    }

    fun parseCategorizationResponse(
        rawResponseBody: String,
        expectedIndices: List<Int>,
        mode: CategorizationMode
    ): Map<Int, String> {
        val fallbackCategory = if (mode == CategorizationMode.CUSTOM) {
            CategorySanitizer.OTHER_CATEGORY
        } else {
            CategorySanitizer.UNCATEGORIZED_CATEGORY
        }

        val result = linkedMapOf<Int, String>()

        try {
            val root = lenientJson.parseToJsonElement(rawResponseBody).jsonObject
            val candidates = root["candidates"]?.jsonArray
            val firstCandidate = candidates?.firstOrNull()?.jsonObject
            val content = firstCandidate?.get("content")?.jsonObject
            val parts = content?.get("parts")?.jsonArray
            val rawText = parts?.firstOrNull()?.jsonObject?.get("text")?.jsonPrimitive?.contentOrNull

            if (!rawText.isNullOrBlank()) {
                val cleanedJson = stripMarkdownFences(rawText)
                val decoded = lenientJson.decodeFromString<CategorizationBatchResponse>(cleanedJson)
                for (item in decoded.results) {
                    result[item.index] = CategorySanitizer.sanitizeFolderName(
                        raw = item.category,
                        fallback = fallbackCategory
                    )
                }
            }
        } catch (_: Exception) {
            // Fall through to fill missing indices with fallback
        }

        for (index in expectedIndices) {
            if (!result.containsKey(index)) {
                result[index] = fallbackCategory
            }
        }

        return result
    }

    private fun stripMarkdownFences(text: String): String {
        var trimmed = text.trim()
        if (trimmed.startsWith("```")) {
            val firstNewline = trimmed.indexOf('\n')
            if (firstNewline != -1) {
                trimmed = trimmed.substring(firstNewline + 1)
            }
            if (trimmed.endsWith("```")) {
                trimmed = trimmed.substring(0, trimmed.length - 3)
            }
        }
        return trimmed.trim()
    }
}

class GeminiApiException(
    val statusCode: Int,
    override val message: String,
    val retryAfterSeconds: Long? = null
) : Exception(message)

data class BatchClassificationResult(
    val categoriesByIndex: Map<Int, String>,
    val modelUsed: String
)

class GeminiApiClient(
    private val rateLimiter: RateLimiter = RateLimiter()
) {
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(90, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .build()

    suspend fun classifyBatch(
        apiKey: String,
        preferredModel: String,
        mode: CategorizationMode,
        userCriteria: String,
        existingCategories: Set<String>,
        images: List<EncodedImage>,
        onStatusUpdate: suspend (String) -> Unit = {}
    ): BatchClassificationResult {
        if (images.isEmpty()) {
            return BatchClassificationResult(emptyMap(), preferredModel)
        }

        val modelsToTry = listOf(preferredModel) + GeminiModels.FALLBACK_CHAIN.filter { it != preferredModel }
        val prompt = GeminiPromptBuilder.buildPrompt(mode, userCriteria, existingCategories, images.size)
        val requestJson = GeminiPromptBuilder.buildRequestJson(prompt, images)
        val expectedIndices = images.map { it.index }

        var lastException: GeminiApiException? = null

        for (model in modelsToTry) {
            onStatusUpdate("Calling $model...")
            var attempt = 0
            while (attempt <= 2) {
                rateLimiter.acquire()
                try {
                    val responseBody = executeRequest(apiKey, model, requestJson)
                    val parsed = GeminiPromptBuilder.parseCategorizationResponse(
                        rawResponseBody = responseBody,
                        expectedIndices = expectedIndices,
                        mode = mode
                    )
                    return BatchClassificationResult(
                        categoriesByIndex = parsed,
                        modelUsed = model
                    )
                } catch (e: GeminiApiException) {
                    lastException = e
                    when (e.statusCode) {
                        401, 403 -> throw e
                        400, 404 -> {
                            onStatusUpdate("Model $model unavailable (${e.statusCode}), trying fallback...")
                            break
                        }
                        429, 503 -> {
                            if (attempt < 2) {
                                val backoffMs = rateLimiter.computeBackoffMs(attempt, e.retryAfterSeconds)
                                onStatusUpdate("Rate limited on $model (${e.statusCode}), retrying in ${backoffMs / 1000}s...")
                                kotlinx.coroutines.delay(backoffMs)
                                attempt++
                            } else {
                                onStatusUpdate("Model $model still rate limited, trying fallback...")
                                break
                            }
                        }
                        else -> {
                            if (attempt < 2) {
                                val backoffMs = rateLimiter.computeBackoffMs(attempt, e.retryAfterSeconds)
                                kotlinx.coroutines.delay(backoffMs)
                                attempt++
                            } else {
                                break
                            }
                        }
                    }
                }
            }
        }

        throw lastException ?: GeminiApiException(500, "All Gemini models failed for batch")
    }

    private suspend fun executeRequest(
        apiKey: String,
        model: String,
        requestJson: String
    ): String = withContext(Dispatchers.IO) {
        val url = "https://generativelanguage.googleapis.com/v1beta/models/$model:generateContent"
        val mediaType = "application/json; charset=utf-8".toMediaType()
        val request = Request.Builder()
            .url(url)
            .addHeader("x-goog-api-key", apiKey)
            .post(requestJson.toRequestBody(mediaType))
            .build()

        try {
            httpClient.newCall(request).execute().use { response ->
                val bodyString = response.body?.string().orEmpty()
                if (!response.isSuccessful) {
                    val retryAfter = response.header("Retry-After")?.toLongOrNull()
                    throw GeminiApiException(
                        statusCode = response.code,
                        message = "Gemini API error ${response.code}: ${bodyString.take(300)}",
                        retryAfterSeconds = retryAfter
                    )
                }
                bodyString
            }
        } catch (e: GeminiApiException) {
            throw e
        } catch (e: IOException) {
            throw GeminiApiException(
                statusCode = 503,
                message = "Network error calling Gemini API: ${e.message ?: "IOException"}"
            )
        }
    }
}
