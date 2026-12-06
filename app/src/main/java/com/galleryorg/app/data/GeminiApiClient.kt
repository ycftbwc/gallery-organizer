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
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

class RateLimiter(
    private val minIntervalMs: Long = 2200L,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val sleeper: suspend (Long) -> Unit = { kotlinx.coroutines.delay(it) },
    private val adaptive: Boolean = false
) {
    private val mutex = Mutex()
    private var lastRequestTimeMs: Long = 0L
    @Volatile
    private var currentIntervalMs: Long = minIntervalMs
    private var consecutiveSuccesses: Int = 0

    suspend fun acquire() {
        mutex.withLock {
            val intervalMs = if (adaptive) currentIntervalMs else minIntervalMs
            val now = clock()
            val elapsed = now - lastRequestTimeMs
            if (lastRequestTimeMs > 0L && elapsed < intervalMs) {
                val waitMs = intervalMs - elapsed
                sleeper(waitMs)
            }
            lastRequestTimeMs = clock()
        }
    }

    fun currentIntervalMs(): Long = currentIntervalMs

    fun recordRateLimit(retryAfterSeconds: Long? = null) {
        if (!adaptive) return
        consecutiveSuccesses = 0
        val retryMs = if (retryAfterSeconds != null && retryAfterSeconds > 0L) {
            (retryAfterSeconds * 1000L).coerceAtMost(8000L)
        } else {
            0L
        }
        currentIntervalMs = maxOf(currentIntervalMs * 2L, 2200L, retryMs).coerceAtMost(8000L)
    }

    fun recordSuccess() {
        if (!adaptive) return
        consecutiveSuccesses++
        if (consecutiveSuccesses >= 3 && currentIntervalMs > minIntervalMs) {
            currentIntervalMs = (currentIntervalMs * 3L / 4L).coerceAtLeast(minIntervalMs)
            consecutiveSuccesses = 0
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

    private val RESPONSE_SCHEMA_JSON: JsonObject = buildJsonObject {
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
                        put("summary", buildJsonObject {
                            put("type", "STRING")
                        })
                    })
                    put("required", JsonArray(listOf(JsonPrimitive("index"), JsonPrimitive("category"))))
                })
            })
        })
        put("required", JsonArray(listOf(JsonPrimitive("results"))))
    }

    private val CONSOLIDATION_SCHEMA_JSON: JsonObject = buildJsonObject {
        put("type", "OBJECT")
        put("properties", buildJsonObject {
            put("mappings", buildJsonObject {
                put("type", "ARRAY")
                put("items", buildJsonObject {
                    put("type", "OBJECT")
                    put("properties", buildJsonObject {
                        put("from", buildJsonObject { put("type", "STRING") })
                        put("to", buildJsonObject { put("type", "STRING") })
                    })
                    put("required", JsonArray(listOf(JsonPrimitive("from"), JsonPrimitive("to"))))
                })
            })
        })
        put("required", JsonArray(listOf(JsonPrimitive("mappings"))))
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
                appendLine("You are an intelligent photo gallery organizer. Analyze the actual visual content, subjects, and themes of these $batchCount pictures.")
                appendLine("Choose natural, descriptive 1-3 word folder names derived directly from what is in THESE pictures (do not force photos into generic preset buckets).")
                appendLine("Group visually or thematically related photos under the same clean folder name so the user gets well-organized, meaningful folders.")
                if (existingList.isNotEmpty()) {
                    appendLine("Folders discovered in earlier batches: ${existingList.joinToString(", ")}. Reuse an existing folder when a photo genuinely fits that theme; otherwise create a better fitting folder name.")
                }
                appendLine("For each image, also include a concise 2-5 word 'summary' describing what is in the picture.")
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
                put("responseSchema", RESPONSE_SCHEMA_JSON)
            })
        }

        return root.toString()
    }

    fun parseCategorizationResponse(
        rawResponseBody: String,
        expectedIndices: List<Int>,
        mode: CategorizationMode
    ): Map<Int, String> {
        return parseCategorizationDetails(rawResponseBody, expectedIndices, mode)
            .mapValues { it.value.category }
    }

    fun parseCategorizationDetails(
        rawResponseBody: String,
        expectedIndices: List<Int>,
        mode: CategorizationMode
    ): Map<Int, CategorizationItem> {
        val fallbackCategory = if (mode == CategorizationMode.CUSTOM) {
            CategorySanitizer.OTHER_CATEGORY
        } else {
            CategorySanitizer.UNCATEGORIZED_CATEGORY
        }

        val result = linkedMapOf<Int, CategorizationItem>()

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
                    val sanitized = CategorySanitizer.sanitizeFolderName(
                        raw = item.category,
                        fallback = fallbackCategory
                    )
                    result[item.index] = CategorizationItem(
                        index = item.index,
                        category = sanitized,
                        summary = item.summary.trim().take(80)
                    )
                }
            }
        } catch (_: Exception) {
            // Fall through to fill missing indices with fallback
        }

        for (index in expectedIndices) {
            if (!result.containsKey(index)) {
                result[index] = CategorizationItem(
                    index = index,
                    category = fallbackCategory,
                    summary = ""
                )
            }
        }

        return result
    }

    fun buildConsolidationRequestJson(categorySamples: Map<String, List<String>>): String {
        val prompt = buildString {
            appendLine("You just classified a user's photo gallery in batches. Below are the initial folder names, photo counts, and sample image descriptions:")
            for ((cat, samples) in categorySamples) {
                val preview = samples.filter { it.isNotBlank() }.take(5).joinToString("; ")
                appendLine("- \"$cat\" (${samples.size} photos)${if (preview.isNotEmpty()) ": $preview" else ""}")
            }
            appendLine()
            appendLine("Unify and refine these folder names based on the user's actual photo collection:")
            appendLine("1. Merge plural/singular variants or near-synonyms (e.g., 'Cat' and 'Kittens' -> 'Cats').")
            appendLine("2. Fold tiny 1-photo outlier folders into a better matching broader theme from the collection if appropriate, while keeping genuinely distinct topics separate.")
            appendLine("3. Keep folder names concise (1-3 words, filesystem-safe).")
            appendLine("Return JSON mapping EVERY initial folder name ('from') to its final folder name ('to').")
        }

        val root = buildJsonObject {
            put("contents", buildJsonArray {
                add(buildJsonObject {
                    put("role", "user")
                    put("parts", buildJsonArray {
                        add(buildJsonObject { put("text", prompt) })
                    })
                })
            })
            put("generationConfig", buildJsonObject {
                put("temperature", 0.1)
                put("responseMimeType", "application/json")
                put("responseSchema", CONSOLIDATION_SCHEMA_JSON)
            })
        }
        return root.toString()
    }

    fun parseConsolidationResponse(
        rawResponseBody: String,
        originalCategories: Set<String>
    ): Map<String, String> {
        val mapping = linkedMapOf<String, String>()
        originalCategories.forEach { mapping[it] = it }

        try {
            val root = lenientJson.parseToJsonElement(rawResponseBody).jsonObject
            val rawText = root["candidates"]?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("content")?.jsonObject
                ?.get("parts")?.jsonArray
                ?.firstOrNull()?.jsonObject
                ?.get("text")?.jsonPrimitive?.contentOrNull

            if (!rawText.isNullOrBlank()) {
                val cleanedJson = stripMarkdownFences(rawText)
                val decoded = lenientJson.decodeFromString<CategoryConsolidationResponse>(cleanedJson)
                for (rule in decoded.mappings) {
                    if (rule.from in originalCategories) {
                        mapping[rule.from] = CategorySanitizer.sanitizeFolderName(
                            raw = rule.to,
                            fallback = rule.from
                        )
                    }
                }
            }
        } catch (_: Exception) {
            // Keep identity mapping on malformed response
        }

        return mapping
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
    val modelUsed: String,
    val summariesByIndex: Map<Int, String> = emptyMap()
)

class GeminiApiClient(
    private val rateLimiter: RateLimiter = RateLimiter(minIntervalMs = 600L, adaptive = true)
) {
    private val httpClient: OkHttpClient = OkHttpClient.Builder()
        .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
        .dispatcher(Dispatcher().apply {
            maxRequests = 8
            maxRequestsPerHost = 4
        })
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
                    rateLimiter.recordSuccess()
                    val parsedDetails = GeminiPromptBuilder.parseCategorizationDetails(
                        rawResponseBody = responseBody,
                        expectedIndices = expectedIndices,
                        mode = mode
                    )
                    return BatchClassificationResult(
                        categoriesByIndex = parsedDetails.mapValues { it.value.category },
                        modelUsed = model,
                        summariesByIndex = parsedDetails.mapValues { it.value.summary }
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
                            rateLimiter.recordRateLimit(e.retryAfterSeconds)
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

    suspend fun consolidateAutoCategories(
        apiKey: String,
        preferredModel: String,
        categorySamples: Map<String, List<String>>,
        onStatusUpdate: suspend (String) -> Unit = {}
    ): Map<String, String> {
        if (categorySamples.size <= 1) {
            return categorySamples.keys.associateWith { it }
        }
        val requestJson = GeminiPromptBuilder.buildConsolidationRequestJson(categorySamples)
        val modelsToTry = listOf(preferredModel) + GeminiModels.FALLBACK_CHAIN.filter { it != preferredModel }

        for (model in modelsToTry) {
            onStatusUpdate("Refining auto-categories across gallery with $model...")
            try {
                rateLimiter.acquire()
                val responseBody = executeRequest(apiKey, model, requestJson)
                rateLimiter.recordSuccess()
                return GeminiPromptBuilder.parseConsolidationResponse(responseBody, categorySamples.keys)
            } catch (e: GeminiApiException) {
                if (e.statusCode == 401 || e.statusCode == 403) throw e
                if (e.statusCode == 429 || e.statusCode == 503) {
                    rateLimiter.recordRateLimit(e.retryAfterSeconds)
                    val backoffMs = rateLimiter.computeBackoffMs(0, e.retryAfterSeconds)
                    kotlinx.coroutines.delay(backoffMs)
                }
            }
        }
        return categorySamples.keys.associateWith { it }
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
