package org.audreyt.v2s.android.core

/**
 * Converts Chinese ASR output into Traditional Chinese with Taiwan
 * terminology. Port of Swift `TaiwanChineseNormalizer`: the injected
 * [scriptConverter] does the character-level Hans→Hant transform (ICU on
 * device), then the OpenCC `TWPhrases` pass fixes Taiwan lexical choices
 * longest-match-first, so a specific term wins over its prefix and never
 * cascades through its own replacement.
 */
class TaiwanChineseNormalizer(
    phrasesTxt: String,
    private val scriptConverter: (String) -> String,
) {
    private data class Entry(val source: String, val target: String, val sourceLength: Int)

    private val entriesByFirstCharacter: Map<String, List<Entry>> = loadEntries(phrasesTxt)

    fun normalize(text: String): String {
        val traditional = scriptConverter(text)
        if (traditional.isEmpty() || entriesByFirstCharacter.isEmpty()) return traditional
        val chars = GraphemeString.of(traditional).chars
        val output = StringBuilder(traditional.length)
        var index = 0
        while (index < chars.size) {
            val candidates = entriesByFirstCharacter[chars[index]]
            var matched: Entry? = null
            if (candidates != null) {
                val suffix = chars.subList(index, chars.size).joinToString("")
                for (entry in candidates) {
                    if (suffix.startsWith(entry.source)) {
                        matched = entry
                        break
                    }
                }
            }
            if (matched != null) {
                output.append(matched.target)
                index += matched.sourceLength
            } else {
                output.append(chars[index])
                index += 1
            }
        }
        return output.toString()
    }

    companion object {
        private fun loadEntries(phrasesTxt: String): Map<String, List<Entry>> {
            val result = mutableMapOf<String, MutableList<Entry>>()
            for (rawLine in phrasesTxt.lines()) {
                val line = rawLine.trimWhitespaceAndNewlines()
                if (line.isEmpty() || line.startsWith("#")) continue
                val tab = line.indexOf('\t')
                if (tab < 0) continue
                val source = line.substring(0, tab)
                // OpenCC separates alternative targets with spaces; the first
                // is the preferred Taiwan form used by s2twp.
                val target = line.substring(tab + 1).splitOnWhitespace().firstOrNull() ?: continue
                if (source.isEmpty()) continue
                val first = GraphemeString.of(source).chars.firstOrNull() ?: continue
                result.getOrPut(first) { mutableListOf() }.add(
                    Entry(source, target, source.graphemeCount())
                )
            }
            for ((key, entries) in result) {
                result[key] = entries.sortedWith(
                    compareByDescending<Entry> { it.sourceLength }.thenBy { it.source }
                ).toMutableList()
            }
            return result
        }
    }
}
