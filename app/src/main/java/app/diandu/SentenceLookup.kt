package app.diandu

import java.util.Locale

internal data class SearchResult(val isSentence: Boolean, val words: List<SentenceWord>)

internal data class SentenceWord(val text: String, val entries: List<DictEntry>)

/** Longest dictionary match at each position, without crossing punctuation or spaces. */
internal fun sentenceWords(
    text: String,
    maxWordLength: Int,
    lookup: (String) -> List<DictEntry>,
): List<SentenceWord> {
    val chars = wordCharacters(text)
    val cached = mutableMapOf<String, List<DictEntry>>()
    val words = mutableListOf<SentenceWord>()
    var start = 0
    while (start < chars.size) {
        val codePoint = chars[start].codePointAt(0)
        if (Character.UnicodeScript.of(codePoint) != Character.UnicodeScript.HAN) {
            start++
            continue
        }

        var end = start + 1
        while (end < minOf(start + maxWordLength, chars.size) &&
            Character.UnicodeScript.of(chars[end].codePointAt(0)) == Character.UnicodeScript.HAN
        ) {
            end++
        }

        var match: SentenceWord? = null
        while (end > start) {
            val word = chars.subList(start, end).joinToString("")
            val entries = cached.getOrPut(word) { lookup(word) }
            if (entries.isNotEmpty()) {
                match = SentenceWord(word, entries)
                break
            }
            end--
        }
        words.add(match ?: SentenceWord(chars[start], emptyList()))
        start = if (match == null) start + 1 else end
    }
    return words
}

internal data class ReadingPreview(val pinyin: String, val glosses: List<String>)

private val secondaryGloss = Regex(
    """^(surname|family name|familienname)\b|^(?:(?:old|archaic|rare) )?variant of\b|^variante von\b""",
    RegexOption.IGNORE_CASE
)

private fun isSecondaryGloss(gloss: String) = secondaryGloss.containsMatchIn(gloss.trimStart())

/** Stable ordering puts lexical meanings ahead of entries that are only names or variants. */
internal fun preferredReadings(entries: List<DictEntry>): List<DictEntry> = entries.sortedBy { entry ->
    entry.defs.isNotEmpty() && entry.defs.all(::isSecondaryGloss)
}

internal fun readingPreviews(entries: List<DictEntry>): List<ReadingPreview> =
    preferredReadings(entries)
        // Capitalization distinguishes a surname in CEDICT, not its pronunciation.
        .groupBy { it.pinyin.lowercase(Locale.ROOT) }
        .values.map { alternatives ->
            ReadingPreview(alternatives.first().pinyin, alternatives.flatMap { it.defs }
                .filter(String::isNotBlank).distinct().sortedBy(::isSecondaryGloss).take(3))
        }

private val SENTENCE_DELIMITERS = setOf('。', '！', '？', '!', '?', '\n', '\r', '；', ';')

/**
 * Extracts a phrase/sentence span around [anchorIndex] for full-sentence
 * translation. Short UI runs (<= [maxLen] chars) are returned in full (trimmed);
 * longer paragraphs are clipped to the containing sentence around the tap.
 */
internal fun extractSentenceSpan(text: String, anchorIndex: Int, maxLen: Int = 120): IntRange {
    if (text.isEmpty()) return 0 until 0
    val anchor = anchorIndex.coerceIn(0, text.lastIndex)

    fun trimBounds(s0: Int, e0: Int): IntRange {
        var s = s0.coerceIn(0, text.length)
        var e = e0.coerceIn(s, text.length)
        while (s < e && text[s].isWhitespace()) s++
        while (e > s && text[e - 1].isWhitespace()) e--
        return s until e
    }

    if (text.length <= maxLen) return trimBounds(0, text.length)

    var start = anchor
    while (start > 0 && text[start - 1] !in SENTENCE_DELIMITERS) start--
    var end = anchor + 1
    while (end < text.length && text[end - 1] !in SENTENCE_DELIMITERS) end++

    val trimmed = trimBounds(start, end)
    if (trimmed.last - trimmed.first + 1 <= maxLen) return trimmed

    val half = maxLen / 2
    val winStart = (anchor - half).coerceAtLeast(trimmed.first)
    val winEnd = (winStart + maxLen).coerceAtMost(trimmed.last + 1)
    return trimBounds(winStart, winEnd)
}
