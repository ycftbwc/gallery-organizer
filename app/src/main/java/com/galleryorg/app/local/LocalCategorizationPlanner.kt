package com.galleryorg.app.local

import com.galleryorg.app.data.CategorySanitizer
import kotlin.math.sqrt

data class CategoryConcept(
    val folderName: String,
    val queryText: String
)

object LocalCategorizationPlanner {

    val DEFAULT_GALLERY_CONCEPTS: List<CategoryConcept> = listOf(
        CategoryConcept("Nature", "lush green forest trees and natural landscape"),
        CategoryConcept("Sky", "blue sky with clouds outdoors"),
        CategoryConcept("Beach", "ocean beach sand waves and coastline"),
        CategoryConcept("Mountains", "mountain peaks hills and scenic valley"),
        CategoryConcept("Sunsets", "colorful sunset or sunrise sky over horizon"),
        CategoryConcept("Flowers", "blooming flowers plants and garden"),
        CategoryConcept("Waterfalls", "waterfall river stream or lake"),
        CategoryConcept("City", "city skyline buildings streets and urban architecture"),
        CategoryConcept("NightLights", "city lights neon signs or night street scene"),
        CategoryConcept("Portraits", "close-up portrait of a person"),
        CategoryConcept("Selfies", "selfie photo of a person looking at camera"),
        CategoryConcept("GroupPhotos", "group of friends or family smiling together"),
        CategoryConcept("Kids", "children or baby playing and smiling"),
        CategoryConcept("Dogs", "dog or puppy"),
        CategoryConcept("Cats", "cat or kitten"),
        CategoryConcept("Wildlife", "wild animal bird or creature in nature"),
        CategoryConcept("Food", "plated meal dish or restaurant food"),
        CategoryConcept("Drinks", "coffee cup cocktail or beverage"),
        CategoryConcept("Desserts", "cake pastry ice cream or sweet dessert"),
        CategoryConcept("Documents", "printed paper document form or official letter"),
        CategoryConcept("Receipts", "paper shopping receipt or invoice"),
        CategoryConcept("Notes", "handwritten notes notebook or whiteboard"),
        CategoryConcept("Screenshots", "mobile phone or computer screen screenshot"),
        CategoryConcept("Memes", "funny internet meme image with caption text"),
        CategoryConcept("Cars", "car automobile or vehicle"),
        CategoryConcept("Motorcycles", "motorcycle motorbike or scooter"),
        CategoryConcept("Travel", "tourist landmark airport suitcase or vacation"),
        CategoryConcept("Concerts", "live music concert stage crowd and lights"),
        CategoryConcept("Sports", "sports game athlete fitness or workout"),
        CategoryConcept("Art", "painting drawing sculpture or museum artwork"),
        CategoryConcept("Home", "cozy home interior living room or bedroom"),
        CategoryConcept("Tech", "laptop computer smartphone or electronic gadget"),
        CategoryConcept("Fashion", "outfit clothing shoes or fashion accessories"),
        CategoryConcept("Books", "bookshelf book pages or reading"),
        CategoryConcept("Fitness", "gym weights running or yoga exercise"),
        CategoryConcept("Weddings", "wedding ceremony bride groom or celebration"),
        CategoryConcept("Parties", "birthday party celebration balloons or gathering"),
        CategoryConcept("Snow", "snowy winter landscape snow-covered trees"),
        CategoryConcept("Rain", "rainy day wet street or umbrella"),
        CategoryConcept("Architecture", "historic building bridge monument or interior"),
        CategoryConcept("Boats", "boat ship yacht or sailboat on water"),
        CategoryConcept("Trains", "train railway station or subway"),
        CategoryConcept("Airplanes", "airplane aircraft or view from plane window"),
        CategoryConcept("Gardening", "potted plants backyard garden or soil"),
        CategoryConcept("NightSky", "stars milky way moon or night sky")
    )

    val NEGATIVE_ANCHOR_PROMPTS: List<String> = listOf(
        "a blurry blank wall or random texture",
        "an unrelated miscellaneous object",
        "a dark indistinct out of focus photo"
    )

    private val SENTENCE_PUT_REGEX = Regex(
        """(?i)(?:put|move|place|sort|organize|group|save)\s+(.+?)\s+(?:photos?|images?|pictures?)?\s*(?:in|into|inside|to)\s+(?:the\s+)?["']?([A-Za-z0-9_\- ]+?)["']?(?:\s+(?:folder|directory|album))?$"""
    )

    fun parseCustomCriteria(criteria: String): List<CategoryConcept> {
        val trimmed = criteria.trim()
        if (trimmed.isEmpty()) return emptyList()

        val rawSegments = trimmed
            .split(Regex("[,;.\n]+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val concepts = mutableListOf<CategoryConcept>()
        val seenFolders = mutableSetOf<String>()

        for (segment in rawSegments) {
            val sentenceMatch = SENTENCE_PUT_REGEX.find(segment)
            val (rawFolder, rawQuery) = if (sentenceMatch != null) {
                val query = sentenceMatch.groupValues[1].trim()
                val folder = sentenceMatch.groupValues[2].trim()
                folder to query
            } else if (segment.contains(":")) {
                val parts = segment.split(":", limit = 2)
                parts[0].trim() to parts[1].trim().ifEmpty { parts[0].trim() }
            } else if (segment.contains("->")) {
                val parts = segment.split("->", limit = 2)
                parts[1].trim() to parts[0].trim()
            } else {
                segment to segment
            }

            val sanitizedFolder = CategorySanitizer.sanitizeFolderName(
                raw = rawFolder,
                fallback = CategorySanitizer.OTHER_CATEGORY
            )
            if (sanitizedFolder != CategorySanitizer.OTHER_CATEGORY && seenFolders.add(sanitizedFolder)) {
                val cleanQuery = rawQuery.ifBlank { sanitizedFolder }
                concepts.add(CategoryConcept(folderName = sanitizedFolder, queryText = cleanQuery))
            }
        }

        return concepts
    }

    fun buildEnsemblePrompts(concept: CategoryConcept): List<String> {
        val q = concept.queryText.trim()
        return listOf(
            "a photo of $q",
            "a picture of $q",
            q
        )
    }

    fun averageAndNormalize(vectors: List<FloatArray>): FloatArray {
        if (vectors.isEmpty()) return FloatArray(0)
        val dim = vectors[0].size
        val sum = FloatArray(dim)
        for (vec in vectors) {
            for (i in 0 until dim) {
                sum[i] += vec[i]
            }
        }
        val count = vectors.size.toFloat()
        var normSq = 0f
        for (i in 0 until dim) {
            sum[i] /= count
            normSq += sum[i] * sum[i]
        }
        val norm = sqrt(normSq)
        if (norm > 1e-12f) {
            val invNorm = 1f / norm
            for (i in 0 until dim) {
                sum[i] *= invNorm
            }
        }
        return sum
    }

    fun dotProduct(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        val n = a.size
        var s0 = 0f
        var s1 = 0f
        var s2 = 0f
        var s3 = 0f
        var i = 0
        val limit = n - 3
        while (i < limit) {
            s0 += a[i] * b[i]
            s1 += a[i + 1] * b[i + 1]
            s2 += a[i + 2] * b[i + 2]
            s3 += a[i + 3] * b[i + 3]
            i += 4
        }
        var sum = (s0 + s1) + (s2 + s3)
        while (i < n) {
            sum += a[i] * b[i]
            i++
        }
        return sum
    }

    fun cosineSimilarity(a: FloatArray, b: FloatArray): Float {
        if (a.isEmpty() || a.size != b.size) return 0f
        val n = a.size
        var d0 = 0f
        var d1 = 0f
        var d2 = 0f
        var d3 = 0f
        var na0 = 0f
        var na1 = 0f
        var na2 = 0f
        var na3 = 0f
        var nb0 = 0f
        var nb1 = 0f
        var nb2 = 0f
        var nb3 = 0f
        var i = 0
        val limit = n - 3
        while (i < limit) {
            val a0 = a[i]; val b0 = b[i]
            val a1 = a[i + 1]; val b1 = b[i + 1]
            val a2 = a[i + 2]; val b2 = b[i + 2]
            val a3 = a[i + 3]; val b3 = b[i + 3]
            d0 += a0 * b0; d1 += a1 * b1; d2 += a2 * b2; d3 += a3 * b3
            na0 += a0 * a0; na1 += a1 * a1; na2 += a2 * a2; na3 += a3 * a3
            nb0 += b0 * b0; nb1 += b1 * b1; nb2 += b2 * b2; nb3 += b3 * b3
            i += 4
        }
        var dot = (d0 + d1) + (d2 + d3)
        var normA = (na0 + na1) + (na2 + na3)
        var normB = (nb0 + nb1) + (nb2 + nb3)
        while (i < n) {
            val va = a[i]
            val vb = b[i]
            dot += va * vb
            normA += va * va
            normB += vb * vb
            i++
        }
        val denom = sqrt(normA) * sqrt(normB)
        return if (denom > 1e-12f) dot / denom else 0f
    }

    fun assignCustomCategory(
        imageEmbedding: FloatArray,
        conceptEmbeddings: List<Pair<String, FloatArray>>,
        negativeEmbeddings: List<FloatArray>,
        minSimilarity: Float = 0.19f
    ): String {
        if (conceptEmbeddings.isEmpty() || imageEmbedding.isEmpty()) {
            return CategorySanitizer.OTHER_CATEGORY
        }

        var bestFolder = CategorySanitizer.OTHER_CATEGORY
        var bestScore = Float.NEGATIVE_INFINITY
        for ((folder, emb) in conceptEmbeddings) {
            val score = cosineSimilarity(imageEmbedding, emb)
            if (score > bestScore) {
                bestScore = score
                bestFolder = folder
            }
        }

        var bestNegativeScore = Float.NEGATIVE_INFINITY
        for (negEmb in negativeEmbeddings) {
            val score = cosineSimilarity(imageEmbedding, negEmb)
            if (score > bestNegativeScore) {
                bestNegativeScore = score
            }
        }

        val passesThreshold = bestScore >= minSimilarity
        val beatsNegative = negativeEmbeddings.isEmpty() || bestScore >= bestNegativeScore - 0.01f

        return if (passesThreshold && beatsNegative) {
            bestFolder
        } else {
            CategorySanitizer.OTHER_CATEGORY
        }
    }

    fun assignAutoCategories(
        imageEmbeddings: List<FloatArray?>,
        conceptEmbeddings: List<Pair<String, FloatArray>>,
        minSimilarity: Float = 0.17f
    ): List<String> {
        return imageEmbeddings.map { emb ->
            if (emb == null || emb.isEmpty() || conceptEmbeddings.isEmpty()) {
                CategorySanitizer.UNCATEGORIZED_CATEGORY
            } else {
                var bestFolder = CategorySanitizer.UNCATEGORIZED_CATEGORY
                var bestScore = Float.NEGATIVE_INFINITY
                for ((folder, conceptEmb) in conceptEmbeddings) {
                    val score = cosineSimilarity(emb, conceptEmb)
                    if (score > bestScore) {
                        bestScore = score
                        bestFolder = folder
                    }
                }
                if (bestScore >= minSimilarity) {
                    bestFolder
                } else {
                    CategorySanitizer.UNCATEGORIZED_CATEGORY
                }
            }
        }
    }

    fun assignCustomCategoryFast(
        imageEmbedding: FloatArray,
        conceptEmbeddings: List<Pair<String, FloatArray>>,
        negativeEmbeddings: List<FloatArray>,
        minSimilarity: Float = 0.19f
    ): String {
        if (conceptEmbeddings.isEmpty() || imageEmbedding.isEmpty()) {
            return CategorySanitizer.OTHER_CATEGORY
        }

        var bestFolder = CategorySanitizer.OTHER_CATEGORY
        var bestScore = Float.NEGATIVE_INFINITY
        for ((folder, emb) in conceptEmbeddings) {
            val score = dotProduct(imageEmbedding, emb)
            if (score > bestScore) {
                bestScore = score
                bestFolder = folder
            }
        }

        var bestNegativeScore = Float.NEGATIVE_INFINITY
        for (negEmb in negativeEmbeddings) {
            val score = dotProduct(imageEmbedding, negEmb)
            if (score > bestNegativeScore) {
                bestNegativeScore = score
            }
        }

        val passesThreshold = bestScore >= minSimilarity
        val beatsNegative = negativeEmbeddings.isEmpty() || bestScore >= bestNegativeScore - 0.01f

        return if (passesThreshold && beatsNegative) {
            bestFolder
        } else {
            CategorySanitizer.OTHER_CATEGORY
        }
    }

    fun assignAutoCategoryFast(
        imageEmbedding: FloatArray?,
        conceptEmbeddings: List<Pair<String, FloatArray>>,
        minSimilarity: Float = 0.17f
    ): String {
        if (imageEmbedding == null || imageEmbedding.isEmpty() || conceptEmbeddings.isEmpty()) {
            return CategorySanitizer.UNCATEGORIZED_CATEGORY
        }
        var bestFolder = CategorySanitizer.UNCATEGORIZED_CATEGORY
        var bestScore = Float.NEGATIVE_INFINITY
        for ((folder, conceptEmb) in conceptEmbeddings) {
            val score = dotProduct(imageEmbedding, conceptEmb)
            if (score > bestScore) {
                bestScore = score
                bestFolder = folder
            }
        }
        return if (bestScore >= minSimilarity) {
            bestFolder
        } else {
            CategorySanitizer.UNCATEGORIZED_CATEGORY
        }
    }

    fun assignAutoCategoriesFast(
        imageEmbeddings: List<FloatArray?>,
        conceptEmbeddings: List<Pair<String, FloatArray>>,
        minSimilarity: Float = 0.17f
    ): List<String> {
        return imageEmbeddings.map { emb ->
            assignAutoCategoryFast(emb, conceptEmbeddings, minSimilarity)
        }
    }
}
