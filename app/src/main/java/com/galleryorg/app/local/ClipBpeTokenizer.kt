package com.galleryorg.app.local

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.io.File
import java.text.Normalizer
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

class ClipBpeTokenizer private constructor(
    private val vocab: Map<String, Int>,
    private val mergeRanks: Map<Pair<String, String>, Int>,
    private val startTokenId: Long,
    private val endTokenId: Long,
) {
    private val bpeCache = ConcurrentHashMap<String, List<String>>()
    private val wordTokenIdsCache = ConcurrentHashMap<String, IntArray>()
    private val promptCache = ConcurrentHashMap<String, LongArray>()

    fun encode(text: String, contextLength: Int = 77): LongArray {
        require(contextLength >= 2) { "contextLength must be at least 2, got $contextLength" }

        if (contextLength == 77) {
            promptCache[text]?.let { return it.clone() }
        }

        val result = LongArray(contextLength)
        result[0] = startTokenId

        val normalized = normalizeText(text)
        val maxContentTokens = contextLength - 2
        var writeIndex = 1

        if (normalized.isNotEmpty()) {
            for (match in TOKEN_PATTERN.findAll(normalized)) {
                if (writeIndex > maxContentTokens) break
                val rawToken = match.value

                val cachedIds = wordTokenIdsCache[rawToken]
                val ids = if (cachedIds != null) {
                    cachedIds
                } else {
                    val computed = computeWordTokenIds(rawToken)
                    wordTokenIdsCache.putIfAbsent(rawToken, computed)
                    computed
                }

                for (id in ids) {
                    if (writeIndex > maxContentTokens) break
                    result[writeIndex++] = id.toLong()
                }
            }
        }

        result[writeIndex] = endTokenId
        if (contextLength == 77) {
            promptCache.putIfAbsent(text, result.clone())
        }
        return result
    }

    private fun computeWordTokenIds(rawToken: String): IntArray {
        if (rawToken == START_OF_TEXT || rawToken == END_OF_TEXT) {
            val specialId = vocab[rawToken]
            if (specialId != null) {
                return intArrayOf(specialId)
            }
        }

        val byteEncoded = encodeBytesToUnicode(rawToken)
        val bpeTokens = bpe(byteEncoded)
        val ids = IntArray(bpeTokens.size)
        var count = 0
        for (bpeToken in bpeTokens) {
            val tokenId = vocab[bpeToken] ?: continue
            ids[count++] = tokenId
        }
        return if (count == ids.size) ids else ids.copyOf(count)
    }

    fun encodeBatch(texts: List<String>, contextLength: Int = 77): LongArray {
        val batchResult = LongArray(texts.size * contextLength)
        for (i in texts.indices) {
            val encoded = encode(texts[i], contextLength)
            encoded.copyInto(
                destination = batchResult,
                destinationOffset = i * contextLength,
            )
        }
        return batchResult
    }

    private fun normalizeText(text: String): String {
        val nfc = Normalizer.normalize(text, Normalizer.Form.NFC)
        val collapsed = WHITESPACE_PATTERN.replace(nfc, " ").trim()
        return collapsed.lowercase(Locale.ROOT)
    }

    private fun encodeBytesToUnicode(token: String): String {
        val bytes = token.toByteArray(Charsets.UTF_8)
        val sb = StringBuilder(bytes.size)
        for (b in bytes) {
            sb.append(BYTE_TO_UNICODE[b.toInt() and 0xFF])
        }
        return sb.toString()
    }

    private fun bpe(token: String): List<String> {
        if (token.isEmpty()) return emptyList()
        bpeCache[token]?.let { return it }

        var word = MutableList(token.length) { index ->
            if (index == token.length - 1) {
                "${token[index]}</w>"
            } else {
                token[index].toString()
            }
        }

        if (word.size == 1) {
            val single = word.toList()
            bpeCache.putIfAbsent(token, single)
            return single
        }

        while (word.size > 1) {
            var bestPair: Pair<String, String>? = null
            var bestRank = Int.MAX_VALUE

            for (i in 0 until word.size - 1) {
                val pair = word[i] to word[i + 1]
                val rank = mergeRanks[pair]
                if (rank != null && rank < bestRank) {
                    bestRank = rank
                    bestPair = pair
                }
            }

            if (bestPair == null) break

            val (first, second) = bestPair
            val merged = first + second
            val nextWord = ArrayList<String>(word.size)
            var i = 0
            while (i < word.size) {
                if (i < word.size - 1 && word[i] == first && word[i + 1] == second) {
                    nextWord.add(merged)
                    i += 2
                } else {
                    nextWord.add(word[i])
                    i += 1
                }
            }
            word = nextWord
        }

        val result = word.toList()
        bpeCache.putIfAbsent(token, result)
        return result
    }

    companion object {
        private const val START_OF_TEXT = "<|startoftext|>"
        private const val END_OF_TEXT = "<|endoftext|>"
        private const val DEFAULT_START_TOKEN_ID = 49406L
        private const val DEFAULT_END_TOKEN_ID = 49407L

        private val WHITESPACE_PATTERN = Regex("\\s+")
        private val TOKEN_PATTERN = Regex(
            """<\|startoftext\|>|<\|endoftext\|>|'s|'t|'re|'ve|'m|'ll|'d|[\p{L}]+|[\p{N}]|[^\s\p{L}\p{N}]+""",
            RegexOption.IGNORE_CASE,
        )

        private val json = Json {
            ignoreUnknownKeys = true
        }

        private val BYTE_TO_UNICODE: CharArray = buildBytesToUnicode()

        private fun buildBytesToUnicode(): CharArray {
            val bs = ArrayList<Int>(256)
            for (b in 33..126) bs.add(b)
            for (b in 161..172) bs.add(b)
            for (b in 174..255) bs.add(b)

            val cs = ArrayList<Int>(256)
            cs.addAll(bs)

            var n = 0
            for (b in 0..255) {
                if (!bs.contains(b)) {
                    bs.add(b)
                    cs.add(256 + n)
                    n += 1
                }
            }

            val table = CharArray(256)
            for (i in bs.indices) {
                table[bs[i]] = cs[i].toChar()
            }
            return table
        }

        fun fromFile(file: File): ClipBpeTokenizer {
            return fromJsonString(file.readText(Charsets.UTF_8))
        }

        fun fromJsonString(jsonText: String): ClipBpeTokenizer {
            val root = json.parseToJsonElement(jsonText).jsonObject
            val model = root["model"]?.jsonObject
                ?: throw IllegalArgumentException("Missing 'model' object in tokenizer.json")

            val vocabObj: JsonObject = model["vocab"]?.jsonObject
                ?: throw IllegalArgumentException("Missing 'model.vocab' object in tokenizer.json")

            val vocab = HashMap<String, Int>(vocabObj.size)
            for ((token, idElement) in vocabObj) {
                vocab[token] = idElement.jsonPrimitive.int
            }

            val mergesArray: JsonArray = model["merges"]?.jsonArray
                ?: throw IllegalArgumentException("Missing 'model.merges' array in tokenizer.json")

            val mergeRanks = HashMap<Pair<String, String>, Int>(mergesArray.size)
            for ((rank, element) in mergesArray.withIndex()) {
                val pair = parseMergeEntry(element, rank)
                mergeRanks[pair] = rank
            }

            val startId = vocab[START_OF_TEXT]?.toLong() ?: DEFAULT_START_TOKEN_ID
            val endId = vocab[END_OF_TEXT]?.toLong() ?: DEFAULT_END_TOKEN_ID

            return ClipBpeTokenizer(
                vocab = vocab,
                mergeRanks = mergeRanks,
                startTokenId = startId,
                endTokenId = endId,
            )
        }

        private fun parseMergeEntry(element: JsonElement, rank: Int): Pair<String, String> {
            return when (element) {
                is JsonArray -> {
                    if (element.size != 2) {
                        throw IllegalArgumentException("Invalid merge array at rank $rank: expected 2 elements, got ${element.size}")
                    }
                    element[0].jsonPrimitive.content to element[1].jsonPrimitive.content
                }
                else -> {
                    val raw = element.jsonPrimitive.content
                    val spaceIdx = raw.indexOf(' ')
                    if (spaceIdx <= 0 || spaceIdx >= raw.length - 1) {
                        throw IllegalArgumentException("Invalid merge string at rank $rank: '$raw'")
                    }
                    raw.substring(0, spaceIdx) to raw.substring(spaceIdx + 1)
                }
            }
        }
    }
}
