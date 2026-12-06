package com.galleryorg.app.data

import kotlinx.serialization.Serializable

enum class CategorizationMode {
    AUTO,
    CUSTOM
}

enum class AiEngineMode {
    LOCAL_FAST,
    CLOUD_GEMINI
}

object GeminiModels {
    const val DEFAULT_MODEL = "gemini-3.5-flash-lite"
    val FALLBACK_CHAIN = listOf(
        "gemini-3.5-flash-lite",
        "gemini-3.1-flash-lite",
        "gemini-2.5-flash-lite",
        "gemini-3.8-flash"
    )
}

data class EncodedImage(
    val index: Int,
    val sourceUri: String,
    val displayName: String,
    val base64Jpeg: String
)

@Serializable
data class CategorizationItem(
    val index: Int,
    val category: String,
    val summary: String = ""
)

@Serializable
data class CategorizationBatchResponse(
    val results: List<CategorizationItem> = emptyList()
)

@Serializable
data class CategoryConsolidationRule(
    val from: String,
    val to: String
)

@Serializable
data class CategoryConsolidationResponse(
    val mappings: List<CategoryConsolidationRule> = emptyList()
)

data class OrganizedFileRecord(
    val sourceUri: String,
    val targetUri: String,
    val fileName: String,
    val category: String
)

data class RunSummary(
    val totalProcessed: Int,
    val succeeded: Int,
    val failed: Int,
    val categoryCounts: Map<String, Int>,
    val records: List<OrganizedFileRecord>,
    val outputTreeUri: String,
    val createdFolderNames: List<String>,
    val activeModelUsed: String,
    val failureSamples: List<String> = emptyList(),
    val logs: List<String> = emptyList()
)

sealed class OrganizerProgress {
    data object Idle : OrganizerProgress()

    data class Scanning(val foundCount: Int) : OrganizerProgress()

    data class Processing(
        val processedCount: Int,
        val totalCount: Int,
        val currentBatch: Int,
        val totalBatches: Int,
        val activeModel: String,
        val statusMessage: String,
        val categoryCounts: Map<String, Int>,
        val logs: List<String> = emptyList(),
        val percentOverride: Int? = null
    ) : OrganizerProgress() {
        val percent: Int
            get() = percentOverride?.coerceIn(0, 100)
                ?: if (totalCount <= 0) 0 else ((processedCount * 100) / totalCount).coerceIn(0, 100)
    }

    data class ReadyForReview(val summary: RunSummary) : OrganizerProgress()

    data class Finalizing(val message: String) : OrganizerProgress()

    data class Completed(val message: String, val deletedCount: Int) : OrganizerProgress()

    data class Error(val message: String, val logs: List<String> = emptyList()) : OrganizerProgress()
}

object CategorySanitizer {
    const val OTHER_CATEGORY = "Other"
    const val UNCATEGORIZED_CATEGORY = "Uncategorized"

    private val ILLEGAL_CHARS_REGEX = Regex("[<>:\"|?*\\u0000-\\u001F\\u007F]")
    private val WHITESPACE_REGEX = Regex("\\s+")

    fun sanitizeFolderName(raw: String, fallback: String = OTHER_CATEGORY): String {
        var cleaned = raw
            .replace("/", "")
            .replace("\\", "")
            .replace("..", "")
            .replace(ILLEGAL_CHARS_REGEX, "")
            .replace(WHITESPACE_REGEX, " ")
            .trim { it == '.' || it.isWhitespace() }

        if (cleaned.length > 40) {
            cleaned = cleaned.substring(0, 40).trim { it == '.' || it.isWhitespace() }
        }

        return cleaned.ifBlank { fallback }
    }
}
