package org.audreyt.v2s.android.core

import java.util.regex.Pattern

/**
 * Whisper byte-level BPE tokenizer (GPT-2 scheme, no text normalization),
 * loaded from the provisioned `vocab.json` / `merges.txt` /
 * `added_tokens.json`. Validated against reference goldens in
 * `WhisperTokenizerTest`.
 *
 * At inference the engine only *decodes* (greedy token IDs → text);
 * [encode] exists for validation and prefix-prompt construction.
 */
class WhisperTokenizer private constructor(
    private val encoder: Map<String, Int>,
    private val decoder: Map<Int, String>,
    private val bpeRanks: Map<Pair<String, String>, Int>,
    private val specialIds: Set<Int>,
) {
    companion object {
        const val EOT_ID = 50257
        const val SOT_ID = 50258
        const val EN_ID = 50259
        const val ZH_ID = 50260
        const val TRANSCRIBE_ID = 50359
        const val NO_TIMESTAMPS_ID = 50363
        const val TIMESTAMP_BEGIN_ID = 50364

        /** [SOT, zh, transcribe, no-timestamps]: the Taigi prompt. */
        fun taigiSotSequence(): List<Int> = listOf(SOT_ID, ZH_ID, TRANSCRIBE_ID, NO_TIMESTAMPS_ID)

        fun load(vocabJson: String, mergesTxt: String, addedTokensJson: String): WhisperTokenizer {
            val base = parseFlatStringIntObject(vocabJson)
            val added = parseFlatStringIntObject(addedTokensJson)
            // The two files must agree wherever they overlap; the merged map
            // is the vocabulary (specials live only in added_tokens.json).
            val encoder = base.toMutableMap()
            for ((token, id) in added) {
                val existing = base.entries.firstOrNull { it.value == id }?.key
                require(existing == null || existing == token) {
                    "added_tokens.json disagrees with vocab.json at id $id"
                }
                encoder[token] = id
            }
            val decoder = encoder.entries.associate { (token, id) -> id to token }
            val specialIds = added.values.toSet() + EOT_ID
            // Pin the prompt contract: fail loudly if the vocabulary drifts.
            require(encoder["<|startoftranscript|>"] == SOT_ID)
            require(encoder["<|zh|>"] == ZH_ID)
            require(encoder["<|transcribe|>"] == TRANSCRIBE_ID)
            require(encoder["<|notimestamps|>"] == NO_TIMESTAMPS_ID)
            require(encoder["<|endoftext|>"] == EOT_ID)

            val lines = mergesTxt.lines()
                .map { it.trimEnd() }
                .dropLastWhile { it.isEmpty() }
            require(lines.firstOrNull()?.startsWith("#version:") == true) {
                "merges.txt is missing its #version header"
            }
            val ranks = mutableMapOf<Pair<String, String>, Int>()
            for (line in lines.drop(1)) {
                val parts = line.split(Regex("\\s+"))
                require(parts.size == 2) { "malformed merges.txt line: $line" }
                ranks[parts[0] to parts[1]] = ranks.size
            }
            return WhisperTokenizer(encoder, decoder, ranks, specialIds)
        }

        /** Strict parser for flat `{"string": int}` JSON objects. */
        private fun parseFlatStringIntObject(json: String): Map<String, Int> {
            val result = LinkedHashMap<String, Int>()
            var i = 0
            fun skipWs() {
                while (i < json.length && json[i].isWhitespace()) i++
            }
            fun parseString(): String {
                require(i < json.length && json[i] == '"') { "expected string at offset $i" }
                i++
                val out = StringBuilder()
                while (true) {
                    require(i < json.length) { "unterminated string" }
                    val c = json[i++]
                    if (c == '"') break
                    if (c != '\\') {
                        out.append(c)
                        continue
                    }
                    require(i < json.length) { "unterminated escape" }
                    when (val e = json[i++]) {
                        '"' -> out.append('"')
                        '\\' -> out.append('\\')
                        '/' -> out.append('/')
                        'b' -> out.append('\b')
                        'f' -> out.append('\u000C')
                        'n' -> out.append('\n')
                        'r' -> out.append('\r')
                        't' -> out.append('\t')
                        'u' -> {
                            require(i + 4 <= json.length) { "bad unicode escape" }
                            out.append(json.substring(i, i + 4).toInt(16).toChar())
                            i += 4
                        }
                        else -> throw IllegalArgumentException("bad escape \\$e at offset $i")
                    }
                }
                return out.toString()
            }
            fun parseInt(): Int {
                val start = i
                if (i < json.length && json[i] == '-') i++
                require(i < json.length && json[i].isDigit()) { "expected int at offset $start" }
                while (i < json.length && json[i].isDigit()) i++
                return json.substring(start, i).toInt()
            }
            skipWs()
            require(i < json.length && json[i] == '{') { "expected object" }
            i++
            skipWs()
            if (i < json.length && json[i] == '}') return result
            while (true) {
                skipWs()
                val key = parseString()
                skipWs()
                require(i < json.length && json[i] == ':') { "expected colon at offset $i" }
                i++
                skipWs()
                result[key] = parseInt()
                skipWs()
                require(i < json.length) { "unterminated object" }
                if (json[i] == '}') {
                    i++
                    break
                }
                require(json[i] == ',') { "expected comma at offset $i" }
                i++
            }
            skipWs()
            require(i == json.length) { "trailing content at offset $i" }
            return result
        }
    }

    // GPT-2 byte encoder: printable bytes map to themselves, the rest to U+0100+.
    private val byteEncoder: IntArray = IntArray(256).also { table ->
        val bs = ((33..126) + (161..172) + (174..255)).toMutableList()
        val cs = bs.toMutableList()
        var n = 0
        for (b in 0..255) {
            if (b !in bs) {
                bs.add(b)
                cs.add(256 + n)
                n++
            }
        }
        for (index in bs.indices) table[bs[index]] = cs[index]
    }
    private val byteDecoder: Map<Char, Int> =
        (0..255).associate { byteEncoder[it].toChar() to it }

    private val tokenPattern: Pattern = Pattern.compile(
        "'s|'t|'re|'ve|'m|'ll|'d| ?\\p{L}+| ?\\p{N}+| ?[^\\s\\p{L}\\p{N}]+|\\s+(?!\\S)|\\s+"
    )
    private val bpeCache = mutableMapOf<String, String>()

    fun encode(text: String): List<Int> {
        val ids = ArrayList<Int>()
        val matcher = tokenPattern.matcher(text)
        while (matcher.find()) {
            val token = matcher.group()
            val encoded = token.toByteArray(Charsets.UTF_8)
                .map { byteEncoder[it.toInt() and 0xFF].toChar() }
                .joinToString("")
            for (piece in bpe(encoded).split(" ")) {
                ids.add(encoder[piece] ?: error("BPE piece missing from vocab: $piece"))
            }
        }
        return ids
    }

    fun decode(ids: List<Int>, skipSpecialTokens: Boolean = true): String {
        val tokens = ids.map { id ->
            if (skipSpecialTokens && id in specialIds) return@map null
            decoder[id] ?: throw IllegalArgumentException("unknown token id: $id")
        }.filterNotNull()
        val bytes = tokens.joinToString("").map { char ->
            byteDecoder[char] ?: error("token char has no byte mapping: $char")
        }.map(Int::toByte).toByteArray()
        return bytes.toString(Charsets.UTF_8)
    }

    fun isSpecial(id: Int): Boolean = id in specialIds

    private fun bpe(token: String): String {
        bpeCache[token]?.let { return it }
        var word = token.map { it.toString() }
        var pairs = adjacentPairs(word)
        if (pairs.isEmpty()) return token
        while (true) {
            val bigram = pairs.minByOrNull { bpeRanks[it] ?: Int.MAX_VALUE }!!
            if (bigram !in bpeRanks) break
            val (first, second) = bigram
            val merged = ArrayList<String>()
            var i = 0
            while (i < word.size) {
                var j = i
                while (j < word.size && word[j] != first) j++
                if (j >= word.size) {
                    merged.addAll(word.subList(i, word.size))
                    break
                }
                merged.addAll(word.subList(i, j))
                if (j < word.size - 1 && word[j + 1] == second) {
                    merged.add(first + second)
                    i = j + 2
                } else {
                    merged.add(word[j])
                    i = j + 1
                }
            }
            word = merged
            if (word.size == 1) break
            pairs = adjacentPairs(word)
        }
        return word.joinToString(" ").also { bpeCache[token] = it }
    }

    private fun adjacentPairs(word: List<String>): Set<Pair<String, String>> {
        val pairs = LinkedHashSet<Pair<String, String>>()
        var previous = word[0]
        for (i in 1 until word.size) {
            pairs.add(previous to word[i])
            previous = word[i]
        }
        return pairs
    }
}
